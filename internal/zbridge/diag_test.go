package zbridge

import (
	"encoding/base64"
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func fakeJWT(exp int64) string {
	header := base64.RawURLEncoding.EncodeToString([]byte(`{"alg":"none","typ":"JWT"}`))
	payload, _ := json.Marshal(map[string]interface{}{
		"id":    "user-1234567890",
		"email": "tester@example.com",
		"exp":   exp,
	})
	body := base64.RawURLEncoding.EncodeToString(payload)
	return header + "." + body + ".signature"
}

func TestDiagRedactsCredentials(t *testing.T) {
	jwt := fakeJWT(time.Now().Add(time.Hour).Unix())
	key := "sk-pgl-abcdefgh12345678"
	blob := strings.Repeat("A", 80)
	email := "tester@example.com"
	in := "jwt=" + jwt + " key=" + key + " blob=" + blob + " email=" + email
	out := redactDiagText(in)

	for _, secret := range []string{jwt, key, blob, email} {
		if strings.Contains(out, secret) {
			t.Fatalf("redaction leaked %q in %q", secret, out)
		}
	}
	for _, marker := range []string{"jwt:", "key:", "blob:", "te***@example.com"} {
		if !strings.Contains(out, marker) {
			t.Fatalf("redaction did not emit %q in %q", marker, out)
		}
	}
}

func TestDiagRingCapDropsOldest(t *testing.T) {
	diagResetForTest()
	defer diagResetForTest()
	for i := 0; i < diagRingMax+100; i++ {
		diagAdd("test", "info", "evt", map[string]interface{}{"i": i})
	}
	events := diagEvents(diagRingMax, "", "")
	if len(events) != diagRingMax {
		t.Fatalf("ring length = %d, want %d", len(events), diagRingMax)
	}
	if got := events[0].Data["i"]; got != 100 {
		t.Fatalf("oldest kept event = %v, want 100", got)
	}
}

func TestDiagEventsFilter(t *testing.T) {
	diagResetForTest()
	defer diagResetForTest()
	diagAdd("mint", "info", "one", nil)
	diagAdd("compute", "error", "two", nil)
	diagAdd("mint", "error", "three", nil)

	if got := diagEvents(10, "mint", ""); len(got) != 2 {
		t.Fatalf("mint filter = %d, want 2", len(got))
	}
	if got := diagEvents(10, "mint", "error"); len(got) != 1 || got[0].Msg != "three" {
		t.Fatalf("mint/error filter = %#v", got)
	}
	if got := diagEvents(2, "", ""); len(got) != 2 || got[1].Msg != "three" {
		t.Fatalf("limit filter = %#v", got)
	}
}

func TestDiagJWTExp(t *testing.T) {
	exp := time.Now().Add(2 * time.Hour).Unix()
	token := fakeJWT(exp)
	if got := jwtExp(token); got != exp {
		t.Fatalf("jwtExp = %d, want %d", got, exp)
	}
	if got := jwtExp("not-a-jwt"); got != 0 {
		t.Fatalf("jwtExp(bad) = %d, want 0", got)
	}
}

func TestDiagAccountStates(t *testing.T) {
	diagResetForTest()
	defer diagResetForTest()

	oldTokens := config.ZaiTokens
	oldIndex := session.tokenIndex
	defer func() {
		config.ZaiTokens = oldTokens
		session.tokenIndex = oldIndex
	}()

	future := time.Now().Add(48 * time.Hour).Unix()
	past := time.Now().Add(-time.Hour).Unix()
	config.ZaiTokens = []string{fakeJWT(future), fakeJWT(past), "opaque-token"}
	session.tokenIndex = 1

	states := diagAccountStates()
	if len(states) != 3 {
		t.Fatalf("states = %d, want 3", len(states))
	}
	if states[0].State != "ok" || states[0].ExpiresInSec <= 0 {
		t.Fatalf("future account = %#v", states[0])
	}
	if states[1].State != "expired" || !states[1].Active {
		t.Fatalf("past account = %#v", states[1])
	}
	if states[2].State != "unknown" || states[2].ExpiresAt != 0 {
		t.Fatalf("opaque account = %#v", states[2])
	}
	if states[0].FP == "" || states[0].FP == config.ZaiTokens[0] {
		t.Fatalf("fingerprint missing or equal to token: %q", states[0].FP)
	}
}

func TestDiagRemember401(t *testing.T) {
	diagResetForTest()
	defer diagResetForTest()

	token := fakeJWT(time.Now().Add(time.Hour).Unix())
	fp := fpToken(token)
	diagRemember401(fp, "Z.AI error 401: token expired", 2)

	oldTokens := config.ZaiTokens
	defer func() { config.ZaiTokens = oldTokens }()
	config.ZaiTokens = []string{token}

	states := diagAccountStates()
	if len(states) != 1 || states[0].Last401 == nil {
		t.Fatalf("last401 missing: %#v", states)
	}
	if states[0].Last401.Attempt != 2 || !strings.Contains(states[0].Last401.Detail, "token expired") {
		t.Fatalf("last401 = %#v", states[0].Last401)
	}
}

func TestDiagFileRotation(t *testing.T) {
	diagResetForTest()
	defer diagResetForTest()

	dir := t.TempDir()
	diagInit(dir)
	oldMax := diagFileMaxBytes
	diagFileMaxBytes = 200
	defer func() { diagFileMaxBytes = oldMax }()

	for i := 0; i < 10; i++ {
		diagAdd("test", "info", "an event long enough to force a rotation", map[string]interface{}{"i": i})
	}
	if _, err := os.Stat(filepath.Join(dir, "events.old.jsonl")); err != nil {
		t.Fatalf("events.old.jsonl not created: %v", err)
	}
	if _, err := os.Stat(filepath.Join(dir, "events.jsonl")); err != nil {
		t.Fatalf("events.jsonl missing: %v", err)
	}
}

func TestDiagStateDoesNotContainToken(t *testing.T) {
	diagResetForTest()
	defer diagResetForTest()

	oldTokens := config.ZaiTokens
	oldSessionToken := session.Token
	defer func() {
		config.ZaiTokens = oldTokens
		session.Token = oldSessionToken
	}()

	token := fakeJWT(time.Now().Add(time.Hour).Unix())
	config.ZaiTokens = []string{token}
	session.Token = token

	blob, err := json.Marshal(diagStateSnapshot())
	if err != nil {
		t.Fatal(err)
	}
	if strings.Contains(string(blob), token) {
		t.Fatalf("state leaked the token: %s", blob)
	}
	if !strings.Contains(string(blob), fpToken(token)) {
		t.Fatalf("state did not include the fingerprint: %s", blob)
	}
}
