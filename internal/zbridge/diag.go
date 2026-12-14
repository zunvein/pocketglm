// Structured diagnostics for the bridge.
//
// The bridge already logs to stderr (bridge.log on Android), but the useful
// mint/captcha/account lines were behind --verbose, which the Android service
// never passes. This file adds an always-on, bounded event log plus a state
// snapshot. Every string is redacted before it is stored, and tokens are
// represented by an 8-hex fingerprint, never by their value.
package zbridge

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"net/http"
	"os"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"time"
)

const (
	diagRingMax        = 500
	diagExportTailByte = 64 * 1024
)

// diagFileMaxBytes is a var only so tests can force a rotation with a small
// file. Production uses 512 KiB.
var diagFileMaxBytes int64 = 512 * 1024

// DiagEvent is one line in events.jsonl and one entry in the in-memory ring.
type DiagEvent struct {
	TS    string                 `json:"ts"`
	Kind  string                 `json:"kind"`
	Level string                 `json:"level"`
	Msg   string                 `json:"msg"`
	Data  map[string]interface{} `json:"data,omitempty"`
}

type diag401Record struct {
	TS      string `json:"ts"`
	Detail  string `json:"detail"`
	Attempt int    `json:"attempt"`
}

type diagStore struct {
	mu          sync.Mutex
	events      []DiagEvent
	counts      map[string]int
	levels      map[string]int
	path        string
	started     time.Time
	lastMint    *DiagEvent
	lastCompute *DiagEvent
	last401     map[string]diag401Record
}

var diagLog = &diagStore{
	counts:  map[string]int{},
	levels:  map[string]int{},
	last401: map[string]diag401Record{},
}

// diagInit points the event file at dir/events.jsonl. It is idempotent: a
// second call does not reset the ring or the start time.
func diagInit(dir string) {
	diagLog.mu.Lock()
	defer diagLog.mu.Unlock()
	if diagLog.started.IsZero() {
		diagLog.started = time.Now()
	}
	if dir == "" {
		dir = "."
	}
	diagLog.path = filepath.Join(dir, "events.jsonl")
}

// diagResetForTest clears every piece of process state. Tests call it between
// cases; production never does.
func diagResetForTest() {
	diagLog.mu.Lock()
	defer diagLog.mu.Unlock()
	diagLog.events = nil
	diagLog.counts = map[string]int{}
	diagLog.levels = map[string]int{}
	diagLog.path = ""
	diagLog.started = time.Time{}
	diagLog.lastMint = nil
	diagLog.lastCompute = nil
	diagLog.last401 = map[string]diag401Record{}
}

// diagAdd records one event. It never returns an error: diagnostics must not
// be able to take the bridge down.
func diagAdd(kind, level, msg string, data map[string]interface{}) {
	if kind == "" {
		kind = "event"
	}
	if level == "" {
		level = "info"
	}
	ev := DiagEvent{
		TS:    time.Now().UTC().Format("2006-01-02T15:04:05.000Z"),
		Kind:  kind,
		Level: level,
		Msg:   redactDiagText(msg),
		Data:  cleanDiagData(data),
	}
	line, err := json.Marshal(ev)
	if err != nil {
		return
	}

	diagLog.mu.Lock()
	defer diagLog.mu.Unlock()
	diagLog.events = append(diagLog.events, ev)
	if len(diagLog.events) > diagRingMax {
		diagLog.events = diagLog.events[len(diagLog.events)-diagRingMax:]
	}
	diagLog.counts[kind]++
	diagLog.levels[level]++
	switch kind {
	case "mint":
		copy := ev
		diagLog.lastMint = &copy
	case "compute":
		copy := ev
		diagLog.lastCompute = &copy
	}
	diagWriteLocked(line)
}

// diagRemember401 keeps the newest upstream 401 per account fingerprint so the
// Debug screen can show "this account was rejected at 03:12 with this body".
func diagRemember401(fp, detail string, attempt int) {
	if fp == "" {
		return
	}
	diagLog.mu.Lock()
	diagLog.last401[fp] = diag401Record{
		TS:      time.Now().UTC().Format(time.RFC3339),
		Detail:  truncateDiag(redactDiagText(detail), 600),
		Attempt: attempt,
	}
	diagLog.mu.Unlock()
}

// diagWriteLocked appends one JSON line. The caller holds diagLog.mu, which
// also serialises the size check and the rotation.
func diagWriteLocked(line []byte) {
	if diagLog.path == "" {
		return
	}
	if fi, err := os.Stat(diagLog.path); err == nil && fi.Size() > diagFileMaxBytes {
		old := strings.TrimSuffix(diagLog.path, ".jsonl") + ".old.jsonl"
		_ = os.Rename(diagLog.path, old)
	}
	f, err := os.OpenFile(diagLog.path, os.O_CREATE|os.O_WRONLY|os.O_APPEND, 0600)
	if err != nil {
		return
	}
	_, _ = f.Write(append(line, '\n'))
	_ = f.Close()
}

// ── redaction ────────────────────────────────────────────────────────────

var (
	diagJWTRe   = regexp.MustCompile(`eyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+`)
	diagKeyRe   = regexp.MustCompile(`(?:sk-pgl|pgl-friend)-[A-Za-z0-9]{8,}`)
	diagBlobRe  = regexp.MustCompile(`[A-Za-z0-9_+/=-]{64,}`)
	diagEmailRe = regexp.MustCompile(`[A-Za-z0-9._%+\-]+@[A-Za-z0-9.\-]+\.[A-Za-z]{2,}`)
)

// fpToken is the only token representation allowed in diagnostics: 8 hex
// characters derived from SHA-256. It cannot be reversed into the token.
func fpToken(token string) string {
	if token == "" {
		return ""
	}
	sum := sha256.Sum256([]byte(token))
	return hex.EncodeToString(sum[:4])
}

// redactDiagText removes credential-shaped strings. It is applied to every
// message and every string value before storage, so a future caller that
// forgets to mask a token still cannot leak it through this file.
func redactDiagText(s string) string {
	s = diagJWTRe.ReplaceAllStringFunc(s, func(m string) string { return "jwt:" + fpToken(m) })
	s = diagKeyRe.ReplaceAllStringFunc(s, func(m string) string { return "key:" + fpToken(m) })
	s = diagBlobRe.ReplaceAllStringFunc(s, func(m string) string { return "blob:" + fpToken(m) })
	s = diagEmailRe.ReplaceAllStringFunc(s, maskDiagEmail)
	return s
}

// maskDiagEmail keeps the shape of an address without storing the account.
func maskDiagEmail(email string) string {
	at := strings.IndexByte(email, '@')
	if at <= 1 {
		return "***" + email[max(0, at):]
	}
	return email[:2] + "***" + email[at:]
}

func truncateDiag(s string, n int) string {
	if len(s) <= n {
		return s
	}
	return s[:n] + "…"
}

func cleanDiagData(in map[string]interface{}) map[string]interface{} {
	if len(in) == 0 {
		return nil
	}
	out := make(map[string]interface{}, len(in))
	for k, v := range in {
		out[k] = cleanDiagValue(v)
	}
	return out
}

func cleanDiagValue(v interface{}) interface{} {
	switch t := v.(type) {
	case nil:
		return nil
	case string:
		return truncateDiag(redactDiagText(t), 2000)
	case bool, int, int64, float64:
		return t
	case []string:
		out := make([]string, 0, len(t))
		for _, s := range t {
			out = append(out, truncateDiag(redactDiagText(s), 500))
		}
		return out
	case []interface{}:
		out := make([]interface{}, 0, len(t))
		for _, e := range t {
			out = append(out, cleanDiagValue(e))
		}
		return out
	case map[string]interface{}:
		return cleanDiagData(t)
	default:
		return truncateDiag(redactDiagText(fmt.Sprint(t)), 500)
	}
}

// ── JWT / accounts ───────────────────────────────────────────────────────

// jwtExp reads the exp claim without validating the signature. The bridge
// only needs to display it; Z.AI is the authority on whether the token works.
func jwtExp(token string) int64 {
	parts := strings.Split(token, ".")
	if len(parts) < 2 {
		return 0
	}
	decoded, err := base64Decode(parts[1])
	if err != nil {
		return 0
	}
	var claims struct {
		Exp int64 `json:"exp"`
	}
	if err := json.Unmarshal(decoded, &claims); err != nil {
		return 0
	}
	return claims.Exp
}

type diagAccountState struct {
	Index        int            `json:"index"`
	FP           string         `json:"fp"`
	ExpiresAt    int64          `json:"exp,omitempty"`
	ExpiresInSec int64          `json:"expiresInSec,omitempty"`
	State        string         `json:"state"`
	Active       bool           `json:"active"`
	Last401      *diag401Record `json:"last401,omitempty"`
}

func diagAccountStates() []diagAccountState {
	session.mu.Lock()
	activeIdx := session.tokenIndex
	session.mu.Unlock()

	now := time.Now().Unix()
	out := make([]diagAccountState, 0, len(config.ZaiTokens))
	for i, token := range config.ZaiTokens {
		exp := jwtExp(token)
		st := diagAccountState{
			Index:     i,
			FP:        fpToken(token),
			ExpiresAt: exp,
			State:     "unknown",
			Active:    len(config.ZaiTokens) > 0 && i == activeIdx%len(config.ZaiTokens),
		}
		if exp > 0 {
			st.ExpiresInSec = exp - now
			if st.ExpiresInSec <= 0 {
				st.State = "expired"
			} else {
				st.State = "ok"
			}
		}
		diagLog.mu.Lock()
		if rec, ok := diagLog.last401[st.FP]; ok {
			r := rec
			st.Last401 = &r
		}
		diagLog.mu.Unlock()
		out = append(out, st)
	}
	return out
}

// ── state / events / export ──────────────────────────────────────────────

func diagVersion() string {
	if v := os.Getenv("POCKETGLM_VERSION"); v != "" {
		return v
	}
	return "dev"
}

func diagStateSnapshot() map[string]interface{} {
	session.mu.Lock()
	initialized := session.Initialized
	feVersion := session.FeVersion
	activeToken := session.Token
	tokenIndex := session.tokenIndex
	session.mu.Unlock()

	diagLog.mu.Lock()
	started := diagLog.started
	counts := make(map[string]int, len(diagLog.counts))
	for k, v := range diagLog.counts {
		counts[k] = v
	}
	levels := make(map[string]int, len(diagLog.levels))
	for k, v := range diagLog.levels {
		levels[k] = v
	}
	lastMint := diagLog.lastMint
	lastCompute := diagLog.lastCompute
	total := len(diagLog.events)
	diagLog.mu.Unlock()

	uptime := int64(0)
	if !started.IsZero() {
		uptime = int64(time.Since(started).Seconds())
	}

	poolPath, poolAt := globalDBState.poolInfo()
	poolAge := int64(0)
	if !poolAt.IsZero() {
		poolAge = int64(time.Since(poolAt).Seconds())
	}

	activeAccount := -1
	if n := len(config.ZaiTokens); n > 0 {
		activeAccount = tokenIndex % n
	}

	return map[string]interface{}{
		"version":   diagVersion(),
		"now":       time.Now().UTC().Format(time.RFC3339),
		"uptimeSec": uptime,
		"bridge": map[string]interface{}{
			"port":               config.Server.Port,
			"dbPath":             dbPath,
			"verbose":            verbose,
			"agentMode":          config.AgentMode,
			"feVersion":          feVersion,
			"sessionInitialized": initialized,
			"sessionPoolSize":    config.SessionPoolSize,
			"sessionReuseCount":  config.SessionReuseCount,
			"accountCount":       len(config.ZaiTokens),
			"activeAccount":      activeAccount,
			"activeTokenFp":      fpToken(activeToken),
		},
		"pool": map[string]interface{}{
			"tokenCount": globalDBState.tokenCount(),
			"poolPath":   poolPath,
			"poolAgeSec": poolAge,
		},
		"accounts":    diagAccountStates(),
		"captcha":     captchaStats(),
		"waf":         WAFStatus(),
		"sessionPool": sessionPoolStatus(),
		"events": map[string]interface{}{
			"count":   total,
			"byKind":  counts,
			"byLevel": levels,
		},
		"lastMint":    lastMint,
		"lastCompute": lastCompute,
	}
}

func diagEvents(limit int, kind, level string) []DiagEvent {
	if limit <= 0 {
		limit = 200
	}
	if limit > diagRingMax {
		limit = diagRingMax
	}
	diagLog.mu.Lock()
	defer diagLog.mu.Unlock()
	out := make([]DiagEvent, 0, limit)
	for _, ev := range diagLog.events {
		if kind != "" && ev.Kind != kind {
			continue
		}
		if level != "" && ev.Level != level {
			continue
		}
		out = append(out, ev)
	}
	if len(out) > limit {
		out = out[len(out)-limit:]
	}
	return out
}

func readTail(path string, max int64) string {
	f, err := os.Open(path)
	if err != nil {
		return ""
	}
	defer f.Close()
	fi, err := f.Stat()
	if err != nil || fi.Size() == 0 {
		return ""
	}
	start := fi.Size() - max
	if start < 0 {
		start = 0
	}
	if _, err := f.Seek(start, 0); err != nil {
		return ""
	}
	buf := make([]byte, fi.Size()-start)
	n, _ := f.Read(buf)
	s := string(buf[:n])
	if start > 0 {
		if i := strings.IndexByte(s, '\n'); i >= 0 {
			s = s[i+1:]
		}
	}
	return s
}

func diagExportBundle() map[string]interface{} {
	dir := filepath.Dir(dbPath)
	return map[string]interface{}{
		"generatedAt": time.Now().UTC().Format(time.RFC3339),
		"state":       diagStateSnapshot(),
		"events":      diagEvents(diagRingMax, "", ""),
		"bridgeLog":   redactDiagText(readTail(filepath.Join(dir, "bridge.log"), diagExportTailByte)),
		"appEvents":   redactDiagText(readTail(filepath.Join(dir, "app-events.jsonl"), diagExportTailByte)),
	}
}

// ── HTTP handlers (registered under /admin/, owner-only) ─────────────────

func diagStateHandler(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		w.Header().Set("Allow", "GET")
		writeJSON(w, http.StatusMethodNotAllowed, map[string]interface{}{"error": "use GET"})
		return
	}
	writeJSON(w, http.StatusOK, diagStateSnapshot())
}

func diagEventsHandler(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		w.Header().Set("Allow", "GET")
		writeJSON(w, http.StatusMethodNotAllowed, map[string]interface{}{"error": "use GET"})
		return
	}
	limit := 200
	if raw := r.URL.Query().Get("limit"); raw != "" {
		if n, err := strconv.Atoi(raw); err == nil {
			limit = n
		}
	}
	events := diagEvents(limit, r.URL.Query().Get("kind"), r.URL.Query().Get("level"))
	writeJSON(w, http.StatusOK, map[string]interface{}{
		"events": events,
		"count":  len(events),
	})
}

func diagExportHandler(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		w.Header().Set("Allow", "GET")
		writeJSON(w, http.StatusMethodNotAllowed, map[string]interface{}{"error": "use GET"})
		return
	}
	w.Header().Set("Content-Disposition", `attachment; filename="pocketglm-diagnostics.json"`)
	writeJSON(w, http.StatusOK, diagExportBundle())
}
