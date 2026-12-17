package zbridge

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func mcpPost(t *testing.T, body string) *httptest.ResponseRecorder {
	t.Helper()
	req := httptest.NewRequest(http.MethodPost, "/mcp", strings.NewReader(body))
	rec := httptest.NewRecorder()
	mcpHandler(rec, req)
	return rec
}

func TestMCPInitialize(t *testing.T) {
	rec := mcpPost(t, `{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26"}}`)
	if rec.Code != http.StatusOK {
		t.Fatalf("status = %d, want 200", rec.Code)
	}
	var resp struct {
		Result struct {
			ProtocolVersion string                 `json:"protocolVersion"`
			Capabilities    map[string]interface{} `json:"capabilities"`
			ServerInfo      struct {
				Name string `json:"name"`
			} `json:"serverInfo"`
		} `json:"result"`
	}
	if err := json.Unmarshal(rec.Body.Bytes(), &resp); err != nil {
		t.Fatal(err)
	}
	if resp.Result.ProtocolVersion != "2025-03-26" {
		t.Fatalf("protocolVersion = %q", resp.Result.ProtocolVersion)
	}
	if resp.Result.ServerInfo.Name != "pocketglm-bridge" {
		t.Fatalf("serverInfo.name = %q", resp.Result.ServerInfo.Name)
	}
	if _, ok := resp.Result.Capabilities["tools"]; !ok {
		t.Fatal("capabilities.tools missing")
	}
}

func TestMCPToolsList(t *testing.T) {
	rec := mcpPost(t, `{"jsonrpc":"2.0","id":2,"method":"tools/list"}`)
	var resp struct {
		Result struct {
			Tools []struct {
				Name string `json:"name"`
			} `json:"tools"`
		} `json:"result"`
	}
	if err := json.Unmarshal(rec.Body.Bytes(), &resp); err != nil {
		t.Fatal(err)
	}
	got := map[string]bool{}
	for _, tl := range resp.Result.Tools {
		got[tl.Name] = true
	}
	for _, want := range []string{"pocketglm_state", "pocketglm_events", "pocketglm_doctor", "pocketglm_export", "pocketglm_refresh", "pocketglm_eval"} {
		if !got[want] {
			t.Fatalf("tool %q missing from %v", want, got)
		}
	}
}

func TestMCPToolsCallEvents(t *testing.T) {
	diagResetForTest()
	defer diagResetForTest()
	diagAdd("mint", "info", "hello", map[string]interface{}{})

	rec := mcpPost(t, `{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"pocketglm_events","arguments":{"limit":5}}}`)
	if rec.Code != http.StatusOK {
		t.Fatalf("status = %d", rec.Code)
	}
	var resp struct {
		Result struct {
			Content []struct {
				Type string `json:"type"`
				Text string `json:"text"`
			} `json:"content"`
			IsError bool `json:"isError"`
		} `json:"result"`
	}
	if err := json.Unmarshal(rec.Body.Bytes(), &resp); err != nil {
		t.Fatal(err)
	}
	if resp.Result.IsError {
		t.Fatalf("isError true: %+v", resp.Result.Content)
	}
	if len(resp.Result.Content) != 1 || resp.Result.Content[0].Type != "text" {
		t.Fatalf("content = %+v", resp.Result.Content)
	}
	if !strings.Contains(resp.Result.Content[0].Text, "hello") {
		t.Fatalf("text missing event: %q", resp.Result.Content[0].Text)
	}
}

func TestMCPToolsCallUnknown(t *testing.T) {
	rec := mcpPost(t, `{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"nope","arguments":{}}}`)
	var resp struct {
		Result struct {
			Content []struct {
				Text string `json:"text"`
			} `json:"content"`
			IsError bool `json:"isError"`
		} `json:"result"`
	}
	if err := json.Unmarshal(rec.Body.Bytes(), &resp); err != nil {
		t.Fatal(err)
	}
	if !resp.Result.IsError || len(resp.Result.Content) == 0 || !strings.Contains(resp.Result.Content[0].Text, "unknown tool") {
		t.Fatalf("want isError + unknown tool, got %+v", resp.Result)
	}
}

func TestMCPNotificationAccepted(t *testing.T) {
	rec := mcpPost(t, `{"jsonrpc":"2.0","method":"notifications/initialized"}`)
	if rec.Code != http.StatusAccepted {
		t.Fatalf("status = %d, want 202", rec.Code)
	}
	if rec.Body.Len() != 0 {
		t.Fatalf("body = %q, want empty", rec.Body.String())
	}
}

func TestMCPRejectsGet(t *testing.T) {
	req := httptest.NewRequest(http.MethodGet, "/mcp", nil)
	rec := httptest.NewRecorder()
	mcpHandler(rec, req)
	if rec.Code != http.StatusMethodNotAllowed {
		t.Fatalf("status = %d, want 405", rec.Code)
	}
}

func TestMCPIsOwnerOnly(t *testing.T) {
	if !ownerOnlyPath("/mcp") {
		t.Fatal("/mcp must be owner-only: friend keys must not read diagnostics")
	}
	if ownerOnlyPath("/v1/chat/completions") {
		t.Fatal("chat must stay available to friend keys")
	}
}

func TestMCPEvalNeedsJS(t *testing.T) {
	rec := mcpPost(t, `{"jsonrpc":"2.0","id":9,"method":"tools/call","params":{"name":"pocketglm_eval","arguments":{}}}`)
	if !strings.Contains(rec.Body.String(), "js required") {
		t.Fatalf("expected js required, got %s", rec.Body.String())
	}
}

func TestMCPRefreshReportsMissingConsole(t *testing.T) {
	// No app console on 127.0.0.1:3002 in tests: the tool must say so, not hang.
	rec := mcpPost(t, `{"jsonrpc":"2.0","id":10,"method":"tools/call","params":{"name":"pocketglm_refresh","arguments":{}}}`)
	if !strings.Contains(rec.Body.String(), "app console") {
		t.Fatalf("expected app console error, got %s", rec.Body.String())
	}
}
