// Doctor: active checks the Debug screen can run on demand.
//
// The state snapshot is passive. The doctor is the "is it actually broken?"
// button: it reads and writes the token DB, asks Z.AI whether each account
// token is still accepted, probes the upstream host, and (only when asked)
// spends one device token on a real captcha compute.
package zbridge

import (
	"context"
	"database/sql"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"strconv"
	"strings"
	"time"
)

type diagCheck struct {
	ID     string `json:"id"`
	OK     bool   `json:"ok"`
	Detail string `json:"detail"`
	Ms     int64  `json:"ms"`
}

// diagComputeProbe is a test seam. Production uses the real captcha compute.
var diagComputeProbe = tryCompute

// diagHTTPClient is a test seam. Production uses the same uTLS client as the
// bridge, so the account check sees the same network fingerprint.
var diagHTTPClient = zaiHTTPClient

func diagDoctorHandler(w http.ResponseWriter, r *http.Request) {
	deep := false
	switch r.Method {
	case http.MethodGet:
		deep = r.URL.Query().Get("deep") == "1" || strings.EqualFold(r.URL.Query().Get("deep"), "true")
	case http.MethodPost:
		var body struct {
			Deep bool `json:"deep"`
		}
		if r.Body != nil {
			_ = json.NewDecoder(io.LimitReader(r.Body, 4096)).Decode(&body)
		}
		deep = body.Deep
	default:
		w.Header().Set("Allow", "GET, POST")
		writeJSON(w, http.StatusMethodNotAllowed, map[string]interface{}{"error": "use GET or POST"})
		return
	}

	checks := diagDoctor(deep)
	ok := true
	for _, c := range checks {
		if !c.OK {
			ok = false
			break
		}
	}
	diagAdd("doctor", "info", "doctor run", map[string]interface{}{
		"deep":   deep,
		"ok":     ok,
		"checks": len(checks),
	})
	writeJSON(w, http.StatusOK, map[string]interface{}{
		"ok":          ok,
		"deep":        deep,
		"generatedAt": time.Now().UTC().Format(time.RFC3339),
		"checks":      checks,
	})
}

func diagDoctor(deep bool) []diagCheck {
	checks := make([]diagCheck, 0, 10)
	run := func(id string, fn func() (bool, string)) {
		started := time.Now()
		ok, detail := fn()
		checks = append(checks, diagCheck{
			ID:     id,
			OK:     ok,
			Detail: truncateDiag(redactDiagText(detail), 1200),
			Ms:     time.Since(started).Milliseconds(),
		})
	}

	run("db.read", func() (bool, string) {
		var n int64
		err := withTokenDB(func(h dbHandle) error {
			return h.db.QueryRow("SELECT COUNT(*) FROM tokens").Scan(&n)
		})
		if err != nil {
			return false, "read failed: " + err.Error()
		}
		return true, fmt.Sprintf("%d token(s) readable", n)
	})

	run("db.schema", func() (bool, string) {
		var cols []string
		err := withTokenDB(func(h dbHandle) error {
			rows, err := h.db.Query("SELECT name FROM pragma_table_info('tokens')")
			if err != nil {
				return err
			}
			defer rows.Close()
			for rows.Next() {
				var name string
				if err := rows.Scan(&name); err != nil {
					return err
				}
				cols = append(cols, name)
			}
			return rows.Err()
		})
		if err != nil {
			return false, "schema read failed: " + err.Error()
		}
		if len(cols) == 0 {
			return false, "table 'tokens' has no columns"
		}
		return true, "columns: " + strings.Join(cols, ", ")
	})

	run("db.write", func() (bool, string) {
		sentinel := fmt.Sprintf("__pgl_doctor_%d", time.Now().UnixNano())
		err := withTokenDB(func(h dbHandle) error {
			tx, err := h.db.Begin()
			if err != nil {
				return err
			}
			defer func() { _ = tx.Rollback() }()
			if _, err := tx.Exec("INSERT INTO tokens (token) VALUES (?)", sentinel); err != nil {
				return fmt.Errorf("insert: %w", err)
			}
			var n int
			if err := tx.QueryRow("SELECT COUNT(*) FROM tokens WHERE token = ?", sentinel).Scan(&n); err != nil {
				return fmt.Errorf("read back: %w", err)
			}
			if n != 1 {
				return fmt.Errorf("sentinel count = %d, want 1", n)
			}
			if _, err := tx.Exec("DELETE FROM tokens WHERE token = ?", sentinel); err != nil {
				return fmt.Errorf("delete: %w", err)
			}
			return tx.Commit()
		})
		if err != nil {
			return false, "write failed: " + err.Error()
		}
		return true, "insert + delete committed"
	})

	run("db.integrity", func() (bool, string) {
		var result string
		err := withTokenDB(func(h dbHandle) error {
			return h.db.QueryRow("PRAGMA quick_check(1)").Scan(&result)
		})
		if err != nil {
			return false, "quick_check failed: " + err.Error()
		}
		if !strings.EqualFold(result, "ok") {
			return false, "quick_check: " + result
		}
		return true, "quick_check: ok"
	})

	run("pool", func() (bool, string) {
		var count int64
		var minID, maxID sql.NullInt64
		err := withTokenDB(func(h dbHandle) error {
			return h.db.QueryRow("SELECT COUNT(*), MIN(id), MAX(id) FROM tokens").Scan(&count, &minID, &maxID)
		})
		if err != nil {
			return false, "pool query failed: " + err.Error()
		}
		path, at := globalDBState.poolInfo()
		age := int64(0)
		if !at.IsZero() {
			age = int64(time.Since(at).Seconds())
		}
		detail := fmt.Sprintf("%d token(s), id %d..%d, pool age %ds", count, minID.Int64, maxID.Int64, age)
		if path != "" {
			detail += ", path " + path
		}
		return count > 0, detail
	})

	run("upstream", func() (bool, string) {
		ctx, cancel := context.WithTimeout(context.Background(), 12*time.Second)
		defer cancel()
		req, err := http.NewRequestWithContext(ctx, http.MethodGet, BASE_URL, nil)
		if err != nil {
			return false, "request build failed: " + err.Error()
		}
		req.Header.Set("User-Agent", zaiUserAgent)
		resp, err := diagHTTPClient.Do(req)
		if err != nil {
			return false, "unreachable: " + safeNetErr(err)
		}
		defer resp.Body.Close()
		_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 4096))
		ok := resp.StatusCode >= 200 && resp.StatusCode < 400
		return ok, fmt.Sprintf("HTTP %d", resp.StatusCode)
	})

	run("config", func() (bool, string) {
		if !config.Auth.Enabled {
			return false, "auth is disabled"
		}
		if config.Auth.Token == "" {
			return false, "owner key is empty"
		}
		return true, fmt.Sprintf("auth on, %d account(s), version %s", len(config.ZaiTokens), diagVersion())
	})

	if len(config.ZaiTokens) == 0 {
		checks = append(checks, diagCheck{
			ID:     "accounts",
			OK:     true,
			Detail: "no configured accounts (guest mode)",
			Ms:     0,
		})
	} else {
		for i, token := range config.ZaiTokens {
			i, token := i, token
			run(fmt.Sprintf("account[%d]", i), func() (bool, string) {
				exp := jwtExp(token)
				expNote := "exp unknown"
				if exp > 0 {
					left := exp - time.Now().Unix()
					expNote = fmt.Sprintf("exp in %s", time.Duration(left)*time.Second)
					if left <= 0 {
						expNote = "expired " + (time.Duration(-left) * time.Second).String() + " ago"
					}
				}
				status, detail, _ := diagCheckAccount(token)
				if status == 0 {
					return false, fmt.Sprintf("fp %s, %s: %s", fpToken(token), expNote, detail)
				}
				ok := status == 200
				return ok, fmt.Sprintf("fp %s, %s: %s", fpToken(token), expNote, detail)
			})
		}
	}

	if deep {
		run("captcha.deep", func() (bool, string) {
			token, ok := getNextToken()
			if !ok {
				return false, "pool is empty"
			}
			payload, err := diagComputeProbe(token)
			if err != nil {
				return false, "compute failed for " + fpToken(token) + ": " + err.Error()
			}
			if payload == "" {
				return false, "Aliyun returned an empty payload for " + fpToken(token)
			}
			return true, fmt.Sprintf("Aliyun accepted %s, payload %d bytes (one device token spent)", fpToken(token), len(payload))
		})
	}

	return checks
}

// diagCheckAccount asks Z.AI whether one account token is still accepted.
// GET /api/v1/auths/ is the same endpoint the guest handshake uses; a valid
// account answers 200, a revoked/expired one answers 401 (with a body worth
// keeping). It never returns the token.
func diagCheckAccount(token string) (status int, detail string, ms int64) {
	started := time.Now()
	ctx, cancel := context.WithTimeout(context.Background(), 12*time.Second)
	defer cancel()

	req, err := http.NewRequestWithContext(ctx, http.MethodGet, BASE_URL+"/api/v1/auths/", nil)
	if err != nil {
		return 0, "request build failed: " + err.Error(), time.Since(started).Milliseconds()
	}
	req.Header.Set("authorization", "Bearer "+token)
	req.Header.Set("User-Agent", zaiUserAgent)
	req.Header.Set("Origin", BASE_URL)
	req.Header.Set("Referer", BASE_URL+"/")

	resp, err := diagHTTPClient.Do(req)
	if err != nil {
		return 0, "unreachable: " + safeNetErr(err), time.Since(started).Milliseconds()
	}
	defer resp.Body.Close()
	body, _ := io.ReadAll(io.LimitReader(resp.Body, 2048))
	ms = time.Since(started).Milliseconds()

	if resp.StatusCode == http.StatusOK {
		return resp.StatusCode, "HTTP 200 accepted", ms
	}
	text := strings.TrimSpace(redactDiagText(string(body)))
	if text == "" {
		text = "(empty body)"
	}
	return resp.StatusCode, "HTTP " + strconv.Itoa(resp.StatusCode) + ": " + truncateDiag(text, 500), ms
}
