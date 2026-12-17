package zbridge

import (
	"bytes"
	"encoding/json"
	"io"
	"net/http"
	"path/filepath"
	"time"
)

// MCP (Model Context Protocol) over HTTP: stateless JSON-RPC 2.0, one request
// per POST, plain JSON responses (no SSE stream). Registered at /mcp behind
// authMiddleware and ownerOnlyPath, so the owner key is the only way in —
// locally on the LAN, over Tailscale, or through a tunnel.
//
// Tools mirror the /admin/debug endpoints:
//
//	pocketglm_state   -> diagStateSnapshot()
//	pocketglm_events  -> diagEvents(limit, kind, level)
//	pocketglm_doctor  -> diagDoctor(deep)
//	pocketglm_export  -> diagExportBundle()
//
// Read-only except pocketglm_doctor with deep=true, which spends one device
// token on a real Aliyun captcha check, exactly like the Deep check button.

type mcpRequest struct {
	JSONRPC string          `json:"jsonrpc"`
	ID      json.RawMessage `json:"id"`
	Method  string          `json:"method"`
	Params  json.RawMessage `json:"params"`
}

type mcpRPCError struct {
	Code    int    `json:"code"`
	Message string `json:"message"`
}

type mcpResponse struct {
	JSONRPC string          `json:"jsonrpc"`
	ID      json.RawMessage `json:"id"`
	Result  interface{}     `json:"result,omitempty"`
	Error   *mcpRPCError    `json:"error,omitempty"`
}

func mcpHandler(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		w.Header().Set("Allow", "POST")
		writeJSON(w, http.StatusMethodNotAllowed, map[string]interface{}{"error": "use POST with a JSON-RPC body"})
		return
	}
	body, err := io.ReadAll(io.LimitReader(r.Body, 1<<20))
	if err != nil {
		writeJSON(w, http.StatusBadRequest, mcpResponse{
			JSONRPC: "2.0", ID: json.RawMessage("null"),
			Error: &mcpRPCError{Code: -32700, Message: "read failed"},
		})
		return
	}
	var req mcpRequest
	if err := json.Unmarshal(body, &req); err != nil {
		writeJSON(w, http.StatusBadRequest, mcpResponse{
			JSONRPC: "2.0", ID: json.RawMessage("null"),
			Error: &mcpRPCError{Code: -32700, Message: "parse error"},
		})
		return
	}
	// Notifications carry no id; acknowledge and stop.
	if len(req.ID) == 0 || string(req.ID) == "null" {
		w.WriteHeader(http.StatusAccepted)
		return
	}

	switch req.Method {
	case "initialize":
		var p struct {
			ProtocolVersion string `json:"protocolVersion"`
		}
		_ = json.Unmarshal(req.Params, &p)
		ver := p.ProtocolVersion
		if ver == "" {
			ver = "2025-03-26"
		}
		writeJSON(w, http.StatusOK, mcpResponse{JSONRPC: "2.0", ID: req.ID, Result: map[string]interface{}{
			"protocolVersion": ver,
			"capabilities":    map[string]interface{}{"tools": map[string]interface{}{}},
			"serverInfo":      map[string]interface{}{"name": "pocketglm-bridge", "version": diagVersion()},
		}})
	case "ping":
		writeJSON(w, http.StatusOK, mcpResponse{JSONRPC: "2.0", ID: req.ID, Result: map[string]interface{}{}})
	case "tools/list":
		writeJSON(w, http.StatusOK, mcpResponse{JSONRPC: "2.0", ID: req.ID, Result: map[string]interface{}{"tools": mcpTools()}})
	case "tools/call":
		var p struct {
			Name      string                 `json:"name"`
			Arguments map[string]interface{} `json:"arguments"`
		}
		_ = json.Unmarshal(req.Params, &p)
		text, isErr := mcpCallTool(p.Name, p.Arguments)
		writeJSON(w, http.StatusOK, mcpResponse{JSONRPC: "2.0", ID: req.ID, Result: map[string]interface{}{
			"content": []map[string]interface{}{{"type": "text", "text": text}},
			"isError": isErr,
		}})
	default:
		writeJSON(w, http.StatusOK, mcpResponse{
			JSONRPC: "2.0", ID: req.ID,
			Error: &mcpRPCError{Code: -32601, Message: "method not found: " + req.Method},
		})
	}
}

func mcpTools() []map[string]interface{} {
	return []map[string]interface{}{
		{
			"name":        "pocketglm_state",
			"description": "PocketGLM bridge state: configured accounts and expiry, session pool, captcha breaker, device-token pool, last mint/compute, WAF.",
			"inputSchema": map[string]interface{}{"type": "object", "properties": map[string]interface{}{}},
		},
		{
			"name":        "pocketglm_events",
			"description": "Recent bridge events from the redacted ring buffer (mint, compute, account, doctor, 401).",
			"inputSchema": map[string]interface{}{
				"type": "object",
				"properties": map[string]interface{}{
					"limit": map[string]interface{}{"type": "integer", "description": "max events (default 50, cap 500)"},
					"kind":  map[string]interface{}{"type": "string", "description": "e.g. mint, compute, account, doctor"},
					"level": map[string]interface{}{"type": "string", "description": "info, warn or error"},
				},
			},
		},
		{
			"name":        "pocketglm_doctor",
			"description": "Run the diagnostics doctor (DB read/write/integrity, pool, upstream, accounts). deep=true also spends one device token on a real Aliyun captcha check.",
			"inputSchema": map[string]interface{}{
				"type": "object",
				"properties": map[string]interface{}{
					"deep": map[string]interface{}{"type": "boolean"},
				},
			},
		},
		{
			"name":        "pocketglm_export",
			"description": "Redacted diagnostics bundle: state, events, bridge.log tail and app-events.jsonl tail (includes the app's account probe results).",
			"inputSchema": map[string]interface{}{"type": "object", "properties": map[string]interface{}{}},
		},
		{
			"name":        "pocketglm_probe",
			"description": "Ask Z.AI right now whether each configured account token is accepted (GET /api/v1/auths/). Returns HTTP status, exp and the body detail.",
			"inputSchema": map[string]interface{}{"type": "object", "properties": map[string]interface{}{}},
		},
		{
			"name":        "pocketglm_log",
			"description": "Tail of bridge.log (redacted).",
			"inputSchema": map[string]interface{}{"type": "object", "properties": map[string]interface{}{}},
		},
		{
			"name":        "pocketglm_refresh",
			"description": "Run the account refresh right now (hidden WebView, the same path the 20-minute tick uses) and return the outcome: how (boot/cookie/bearer), code, iat, exp, err. Blocks until it finishes.",
			"inputSchema": map[string]interface{}{"type": "object", "properties": map[string]interface{}{}},
		},
		{
			"name":        "pocketglm_eval",
			"description": "Run a JS snippet in a hidden WebView on chat.z.ai with the account cookies, then return what it returned (or window.__pglResult). Lets refresh hypotheses be tested without rebuilding the APK.",
			"inputSchema": map[string]interface{}{
				"type": "object",
				"properties": map[string]interface{}{
					"js":     map[string]interface{}{"type": "string", "description": "JS to run on page load; return a value or set window.__pglResult"},
					"url":    map[string]interface{}{"type": "string", "description": "page to load first (default https://chat.z.ai/)"},
					"waitMs": map[string]interface{}{"type": "integer", "description": "how long to wait for window.__pglResult (default 15000)"},
					"clear":  map[string]interface{}{"type": "boolean", "description": "clear localStorage token/web_session_mode and reload before running"},
				},
				"required": []interface{}{"js"},
			},
		},
	}
}

func mcpCallTool(name string, args map[string]interface{}) (string, bool) {
	switch name {
	case "pocketglm_state":
		return mcpJSON(diagStateSnapshot()), false
	case "pocketglm_events":
		limit := 50
		if v, ok := args["limit"].(float64); ok && v > 0 {
			limit = int(v)
		}
		if limit > 500 {
			limit = 500
		}
		kind, _ := args["kind"].(string)
		level, _ := args["level"].(string)
		return mcpJSON(map[string]interface{}{"events": diagEvents(limit, kind, level)}), false
	case "pocketglm_doctor":
		deep, _ := args["deep"].(bool)
		checks := diagDoctor(deep)
		ok := true
		for _, c := range checks {
			if !c.OK {
				ok = false
				break
			}
		}
		diagAdd("doctor", "info", "doctor run", map[string]interface{}{
			"deep": deep, "ok": ok, "checks": len(checks),
		})
		return mcpJSON(map[string]interface{}{"ok": ok, "deep": deep, "checks": checks}), false
	case "pocketglm_export":
		return mcpJSON(diagExportBundle()), false
	case "pocketglm_probe":
		type probeResult struct {
			FP     string `json:"fp"`
			Exp    int64  `json:"exp"`
			Status int    `json:"status"`
			Detail string `json:"detail"`
		}
		out := make([]probeResult, 0, len(config.ZaiTokens))
		for _, tok := range config.ZaiTokens {
			status, detail, _ := diagCheckAccount(tok)
			out = append(out, probeResult{FP: fpToken(tok), Exp: jwtExp(tok), Status: status, Detail: detail})
		}
		return mcpJSON(map[string]interface{}{"checked": len(out), "accounts": out}), false
	case "pocketglm_log":
		dir := filepath.Dir(dbPath)
		return redactDiagText(readTail(filepath.Join(dir, "bridge.log"), diagExportTailByte)), false
	case "pocketglm_refresh":
		return appConsoleCall("/refresh", nil, 50*time.Second), false
	case "pocketglm_eval":
		js, _ := args["js"].(string)
		if js == "" {
			return `{"ok":false,"error":"js required"}`, true
		}
		payload := map[string]interface{}{"js": js}
		if v, ok := args["url"].(string); ok && v != "" {
			payload["url"] = v
		}
		if v, ok := args["waitMs"].(float64); ok && v > 0 {
			payload["waitMs"] = int(v)
		}
		if v, ok := args["clear"].(bool); ok {
			payload["clear"] = v
		}
		return appConsoleCall("/eval", payload, 60*time.Second), false
	default:
		return "unknown tool: " + name, true
	}
}

func mcpJSON(v interface{}) string {
	b, err := json.Marshal(v)
	if err != nil {
		return `{"error":"marshal failed"}`
	}
	return string(b)
}

// appConsoleCall forwards to the app's loopback debug console (DebugHttp.kt):
// the bridge has no WebView, so refresh and eval run inside the app process.
func appConsoleCall(path string, payload interface{}, timeout time.Duration) string {
	var body io.Reader
	if payload != nil {
		b, _ := json.Marshal(payload)
		body = bytes.NewReader(b)
	}
	req, err := http.NewRequest(http.MethodPost, "http://127.0.0.1:3002"+path, body)
	if err != nil {
		return mcpJSON(map[string]interface{}{"ok": false, "error": err.Error()})
	}
	req.Header.Set("Content-Type", "application/json")
	client := &http.Client{Timeout: timeout}
	resp, err := client.Do(req)
	if err != nil {
		return mcpJSON(map[string]interface{}{"ok": false, "error": "app console: " + err.Error()})
	}
	defer resp.Body.Close()
	b, _ := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	return string(b)
}
