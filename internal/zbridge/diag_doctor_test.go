package zbridge

import (
	"bytes"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"zai-api/internal/devmint"
)

func checkByID(checks []diagCheck, id string) (diagCheck, bool) {
	for _, c := range checks {
		if c.ID == id {
			return c, true
		}
	}
	return diagCheck{}, false
}

func TestDiagDoctorAccountChecks(t *testing.T) {
	diagResetForTest()
	defer diagResetForTest()

	oldBase := BASE_URL
	oldTokens := config.ZaiTokens
	oldClient := diagHTTPClient
	defer func() {
		BASE_URL = oldBase
		config.ZaiTokens = oldTokens
		diagHTTPClient = oldClient
	}()
	diagHTTPClient = &http.Client{Timeout: 5 * time.Second}

	valid := fakeJWT(time.Now().Add(24 * time.Hour).Unix())
	dead := fakeJWT(time.Now().Add(-time.Hour).Unix())
	config.ZaiTokens = []string{valid, dead}

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/" {
			w.WriteHeader(http.StatusOK)
			return
		}
		if r.URL.Path == "/api/v1/auths/" {
			switch r.Header.Get("Authorization") {
			case "Bearer " + valid:
				w.WriteHeader(http.StatusOK)
				_, _ = w.Write([]byte(`{"token":"redacted"}`))
			case "Bearer " + dead:
				w.WriteHeader(http.StatusUnauthorized)
				_, _ = w.Write([]byte(`{"detail":"token expired"}`))
			default:
				w.WriteHeader(http.StatusUnauthorized)
			}
			return
		}
		http.NotFound(w, r)
	}))
	defer srv.Close()
	BASE_URL = srv.URL

	checks := diagDoctor(false)
	good, ok := checkByID(checks, "account[0]")
	if !ok || !good.OK || !strings.Contains(good.Detail, "HTTP 200 accepted") {
		t.Fatalf("valid account check = %#v", good)
	}
	bad, ok := checkByID(checks, "account[1]")
	if !ok || bad.OK || !strings.Contains(bad.Detail, "HTTP 401") || !strings.Contains(bad.Detail, "token expired") {
		t.Fatalf("dead account check = %#v", bad)
	}
	if strings.Contains(good.Detail, valid) || strings.Contains(bad.Detail, dead) {
		t.Fatalf("account check leaked a token: %#v", checks)
	}
	up, ok := checkByID(checks, "upstream")
	if !ok || !up.OK {
		t.Fatalf("upstream check = %#v", up)
	}
}

func TestDiagDoctorDBWriteAndDeep(t *testing.T) {
	diagResetForTest()
	defer diagResetForTest()

	oldBase := BASE_URL
	oldTokens := config.ZaiTokens
	oldProbe := diagComputeProbe
	oldClient := diagHTTPClient
	defer func() {
		BASE_URL = oldBase
		config.ZaiTokens = oldTokens
		diagComputeProbe = oldProbe
		diagHTTPClient = oldClient
		DetachDatabase()
	}()
	diagHTTPClient = &http.Client{Timeout: 5 * time.Second}
	config.ZaiTokens = nil

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusOK)
	}))
	defer srv.Close()
	BASE_URL = srv.URL

	dir := t.TempDir()
	path := dir + "/tokens.sqlite"
	db, err := openTokenDB(path)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := db.Exec("CREATE TABLE tokens (id INTEGER PRIMARY KEY AUTOINCREMENT, token TEXT NOT NULL)"); err != nil {
		t.Fatal(err)
	}
	if _, err := db.Exec("INSERT INTO tokens (token) VALUES ('device-token-1')"); err != nil {
		t.Fatal(err)
	}
	attachDB(db, path)

	probed := ""
	diagComputeProbe = func(token string) (string, error) {
		probed = token
		return "captcha-payload", nil
	}

	checks := diagDoctor(true)
	for _, id := range []string{"db.read", "db.write", "db.integrity", "pool", "captcha.deep"} {
		c, ok := checkByID(checks, id)
		if !ok || !c.OK {
			t.Fatalf("%s = %#v (all: %#v)", id, c, checks)
		}
	}
	if probed != "device-token-1" {
		t.Fatalf("deep check probed %q", probed)
	}
	if !strings.Contains(mustCheck(t, checks, "captcha.deep").Detail, "one device token spent") {
		t.Fatalf("deep detail = %q", mustCheck(t, checks, "captcha.deep").Detail)
	}
}

func mustCheck(t *testing.T, checks []diagCheck, id string) diagCheck {
	t.Helper()
	c, ok := checkByID(checks, id)
	if !ok {
		t.Fatalf("check %s missing", id)
	}
	return c
}

func TestDiagMintEventHasFingerprintOnly(t *testing.T) {
	diagResetForTest()
	defer diagResetForTest()

	oldHarvest := mintFromHarvest
	oldVerify := mintVerify
	defer func() {
		mintFromHarvest = oldHarvest
		mintVerify = oldVerify
		DetachDatabase()
	}()

	dir := t.TempDir()
	path := dir + "/tokens.sqlite"
	db, err := openTokenDB(path)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := db.Exec("CREATE TABLE tokens (id INTEGER PRIMARY KEY AUTOINCREMENT, token TEXT NOT NULL)"); err != nil {
		t.Fatal(err)
	}
	attachDB(db, path)

	token := fakeJWT(time.Now().Add(time.Hour).Unix())
	mintFromHarvest = func(log1s []string, tok string, n int) (*devmint.Minted, error) {
		return &devmint.Minted{
			Genuine: tok,
			Tokens:  []string{"minted-1", "minted-2"},
			Layout:  "fields=155",
			SkewMs:  12,
			Session: 1,
			Tried:   2,
		}, nil
	}
	mintVerify = func(token string) (string, error) { return "captcha-payload", nil }

	body, _ := json.Marshal(map[string]interface{}{
		"log1s":  []string{"log1-a", "log1-b"},
		"token":  token,
		"n":      2,
		"verify": true,
	})
	req := httptest.NewRequest(http.MethodPost, "/admin/mint", bytes.NewReader(body))
	rec := httptest.NewRecorder()
	mintHandler(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("mint status = %d, body = %s", rec.Code, rec.Body.String())
	}

	events := diagEvents(10, "mint", "")
	if len(events) == 0 {
		t.Fatal("no mint event")
	}
	last := events[len(events)-1]
	if last.Msg != "mint result" {
		t.Fatalf("last mint event = %#v", last)
	}
	if last.Data["fp"] != fpToken(token) {
		t.Fatalf("fp = %v, want %s", last.Data["fp"], fpToken(token))
	}
	blob, _ := json.Marshal(events)
	if strings.Contains(string(blob), token) {
		t.Fatalf("mint event leaked the token: %s", blob)
	}
	if last.Data["session"] != 2 || last.Data["sessions"] != 2 {
		t.Fatalf("session fields = %#v", last.Data)
	}
}

func TestDiagExportRedacts(t *testing.T) {
	diagResetForTest()
	defer diagResetForTest()

	dir := t.TempDir()
	diagInit(dir)
	token := fakeJWT(time.Now().Add(time.Hour).Unix())
	diagAdd("test", "info", "token "+token, map[string]interface{}{"jwt": token})

	blob, err := json.Marshal(diagExportBundle())
	if err != nil {
		t.Fatal(err)
	}
	if strings.Contains(string(blob), token) {
		t.Fatalf("export leaked the token: %s", blob)
	}
}
