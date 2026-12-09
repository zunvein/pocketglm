package zbridge

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
)

// deadTokenUpstream answers every completions call with 401 — what Z.AI
// returns for an account token that a web re-login rotated or revoked. It
// records the Authorization header of every attempt so a test can see which
// accounts the retry loop actually used.
func deadTokenUpstream(t *testing.T) (srv *httptest.Server, calls func() int, auths func() []string) {
	t.Helper()
	var mu sync.Mutex
	n := 0
	var seen []string
	srv = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		n++
		seen = append(seen, strings.TrimPrefix(r.Header.Get("authorization"), "Bearer "))
		mu.Unlock()
		w.Header().Set("content-type", "application/json")
		w.WriteHeader(http.StatusUnauthorized)
		_, _ = w.Write([]byte(`{"error":{"detail":"token expired"}}`))
	}))
	return srv,
		func() int { mu.Lock(); defer mu.Unlock(); return n },
		func() []string { mu.Lock(); defer mu.Unlock(); return append([]string(nil), seen...) }
}

// A single dead token must fail fast with the 401 and its reason. Before the
// fix the 401 body was dropped, the same session was re-initialised five
// times and the app only ever saw "Max retries exceeded" (HTTP 500), which
// is why a revoked token looked like an upstream outage.
func TestDeadTokenFailsFastWith401(t *testing.T) {
	resetBreaker(t)
	defer resetBreaker(t)

	srv, calls, _ := deadTokenUpstream(t)
	defer srv.Close()

	oldBase := BASE_URL
	BASE_URL = srv.URL
	defer func() { BASE_URL = oldBase }()

	oldTokens, oldToken := config.ZaiTokens, config.ZaiToken
	config.ZaiTokens = nil
	config.ZaiToken = "tok-dead"
	defer func() { config.ZaiTokens, config.ZaiToken = oldTokens, oldToken }()

	defer OverrideSessionState("tok-dead", "user-1", true)()
	defer OverrideCaptchaParam("test-captcha")()

	opts := struct {
		Model, ChatID     string
		FeaturesMap       map[string]interface{}
		Messages          []Message
		ClientMessagesRaw json.RawMessage
		Files             []map[string]interface{}
		RequestID         string
		AdvancedSearch    bool
	}{Model: "glm-5.2", ChatID: "chat-1"}

	err := sendToZAIStream("hello", opts, make(chan ZAIResult, 4))
	if err == nil {
		t.Fatal("dead token produced no error")
	}
	if !strings.Contains(err.Error(), "401") {
		t.Fatalf("error does not name the cause: %v", err)
	}
	if strings.Contains(err.Error(), "Max retries exceeded") {
		t.Fatalf("dead token still burned the whole retry budget: %v", err)
	}
	if got := calls(); got != 2 {
		t.Fatalf("upstream calls = %d, want 2 (one re-init retry, then give up)", got)
	}
}

// With several ZAI_TOKENS accounts a 401 must rotate to the next account
// instead of retrying the same dead token. Before the fix the loop never
// called rotateToken on 401, so a dead first account poisoned the whole
// request even when the other accounts were healthy.
func TestDeadTokenRotatesToNextAccount(t *testing.T) {
	resetBreaker(t)
	defer resetBreaker(t)

	srv, _, auths := deadTokenUpstream(t)
	defer srv.Close()

	oldBase := BASE_URL
	BASE_URL = srv.URL
	defer func() { BASE_URL = oldBase }()

	oldTokens, oldToken := config.ZaiTokens, config.ZaiToken
	config.ZaiTokens = []string{"tok-A", "tok-B"}
	config.ZaiToken = ""
	defer func() { config.ZaiTokens, config.ZaiToken = oldTokens, oldToken }()

	defer OverrideSessionState("tok-A", "user-1", true)()
	defer OverrideCaptchaParam("test-captcha")()

	opts := struct {
		Model, ChatID     string
		FeaturesMap       map[string]interface{}
		Messages          []Message
		ClientMessagesRaw json.RawMessage
		Files             []map[string]interface{}
		RequestID         string
		AdvancedSearch    bool
	}{Model: "glm-5.2", ChatID: "chat-1"}

	err := sendToZAIStream("hello", opts, make(chan ZAIResult, 4))
	if err == nil {
		t.Fatal("dead tokens produced no error")
	}
	used := map[string]bool{}
	for _, a := range auths() {
		used[a] = true
	}
	if !used["tok-A"] || !used["tok-B"] {
		t.Fatalf("only tried %v, want both accounts rotated on 401", used)
	}
	if !strings.Contains(err.Error(), "401") {
		t.Fatalf("final error does not name the cause: %v", err)
	}
}
