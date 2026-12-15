// Entry point of the Z.AI bridge (package zbridge).
//
// Run() is what the thin root main.go calls: it parses the CLI flags, opens
// the token database, starts the captcha cache (agent mode), attaches the
// session pool, serves NewHandler() and blocks until CTRL+C / SIGTERM —
// then drains in-flight requests and clears every still-pooled chat session
// on Z.AI before exiting (ported from the DeepseekFreeAPI reference).
//
// NewHandler() is exported on its own so integration tests can drive the
// full HTTP surface (all routes + auth + CORS) without starting a listener.

package zbridge

import (
    "context"
    "errors"
    "flag"
    "fmt"
    "log"
    "net/http"
    "os"
    "os/signal"
    "path/filepath"
    "syscall"
    "time"
)

// ============================================================================
// ENTRY POINT
// ============================================================================

// NewHandler assembles the bridge's complete HTTP surface: every route with
// the auth and CORS middleware applied. Used by Run and by the blackbox
// integration tests in tests/.
func NewHandler() http.Handler {
    mux := http.NewServeMux()

    mux.HandleFunc("/", dashboardHandler)
    mux.HandleFunc("/health", healthHandler)
    mux.HandleFunc("/status", statusHandler)
    mux.HandleFunc("/v1/models", authMiddleware(modelsHandler))
    mux.HandleFunc("/models", authMiddleware(modelsHandler2))
    mux.HandleFunc("/v1/chat/completions", authMiddleware(chatCompletionsHandler))
    mux.HandleFunc("/v1/messages", authMiddleware(anthropicMessagesHandler))
    mux.HandleFunc("/features", authMiddleware(featuresHandler))
    mux.HandleFunc("/admin/stats", statsHandler)
    mux.HandleFunc("/admin/health", healthHandler)
    mux.HandleFunc("/admin/clients", clientsHandler)
    mux.HandleFunc("/inject.js", injectHandler)
    mux.HandleFunc("/stop", authMiddleware(stopHandler))
    // Hot-swap the active tokens.sqlite without restarting the server.
    // Auth-protected like every other mutating endpoint.
    mux.HandleFunc("/sqlite", authMiddleware(sqliteSwapHandler))
    mux.HandleFunc("/captcha", authMiddleware(captchaHandler))
    // Batch-mint device tokens from one browser harvest (Android app).
    mux.HandleFunc("/admin/mint", authMiddleware(mintHandler))
    // Diagnostics: always-on, bounded, redacted. Owner-only via /admin/.
    mux.HandleFunc("/admin/debug/state", authMiddleware(diagStateHandler))
    mux.HandleFunc("/admin/debug/events", authMiddleware(diagEventsHandler))
    mux.HandleFunc("/admin/debug/doctor", authMiddleware(diagDoctorHandler))
    mux.HandleFunc("/admin/debug/export", authMiddleware(diagExportHandler))
    // Public-link tunnel (ngrok agent embedded). Start/stop/report the
    // endpoint without restarting the bridge; inert without NGROK_AUTHTOKEN.
    mux.HandleFunc("/admin/tunnel/status", authMiddleware(tunnelStatusHandler))
    mux.HandleFunc("/admin/tunnel/start", authMiddleware(tunnelStartHandler))
    mux.HandleFunc("/admin/tunnel/stop", authMiddleware(tunnelStopHandler))
    // MCP over HTTP for an AI agent (owner key only; see ownerOnlyPath).
    mux.HandleFunc("/mcp", authMiddleware(mcpHandler))

    return corsMiddleware(mux)
}

// Run starts the bridge server and blocks until a fatal error or a
// termination signal. Called from the root package's main().
func Run() {
    flag.StringVar(&dbPath, "db-path", "tokens.sqlite", "Path to SQLite database")
    flag.BoolVar(&verbose, "verbose", false, "Enable verbose logging")
    flag.BoolVar(&config.AgentMode, "agent-mode", config.AgentMode, "Enable agent mode: translate tools & roles for Z.AI compatibility (modern shim by default)")
    flag.StringVar(&config.AgentModeVariant, "agent-mode-variant", config.AgentModeVariant, "Agent mode shim variant: modern (default, XML-sectioned prompt) or legacy ([ROLE: ...] rewrite)")
    flag.BoolVar(&config.SyncMode, "sync-mode", config.SyncMode, "Legacy synchronous session flow: reuse one sticky chat up to SESSION_REUSE_COUNT instead of drawing from the pre-warmed session pool")
    flag.IntVar(&config.SessionReuseCount, "session-reuse-count", config.SessionReuseCount, "How many requests one chat session serves before it is deleted on Z.AI and replaced (SESSION_REUSE_COUNT, default 10; 1 = throwaway per request)")
    flag.Parse()

    if _, err := os.Stat(dbPath); err != nil {
        log.Println("Captcha db not found! Please run the token collector first (cmd/token-collector)")
        os.Exit(1)
    }

    logInfo("Starting with db-path='" + dbPath + "' verbose=true")

    if err := initDB(); err != nil {
        fmt.Fprintf(os.Stderr, "Failed to open database: %v\n", err)
        os.Exit(1)
    }
    defer closeDB()

    diagInit(filepath.Dir(dbPath))
    diagAdd("start", "info", "bridge started", map[string]interface{}{
        "version":      diagVersion(),
        "port":         config.Server.Port,
        "dbPath":       dbPath,
        "verbose":      verbose,
        "agentMode":    config.AgentMode,
        "accounts":     len(config.ZaiTokens),
        "sessionPool":  config.SessionPoolSize,
        "sessionReuse": config.SessionReuseCount,
        "authEnabled":  config.Auth.Enabled,
    })
    diagAdd("account", "info", "accounts loaded", map[string]interface{}{
        "accounts": diagAccountStates(),
    })

    gRunning.Store(true)

    // Frontend-version auto-refresh: re-scrape prod-fe-* every 10 min so a
    // Z.AI frontend deploy is picked up without a manual restart.
    go feVersionRefresher()

    if config.AgentMode {
        go captchaCache.Run()
        logInfo("Agent mode: Captcha background cache started")
        if config.agentModern() {
            logInfo("Agent mode variant: MODERN (XML-sectioned prompt shim, tolerant marker/payload parsing)")
        } else {
            logInfo("Agent mode variant: LEGACY ([ROLE: ...] message rewrite shim)")
        }
    }

    handler := NewHandler()

    // Android: the app process has no /etc/resolv.conf (netgo falls back to
    // [::1]:53), so the app passes the device DNS servers via ZAI_DNS and we
    // route all outbound http through a resolver that uses them. No-op
    // elsewhere (env unset → default transport untouched).
    installCustomDNS()

    // "Bypass blocking": a local CONNECT proxy for the app's WebView, so the
    // Token Farm and sign-in page get the same packet splitting as the bridge.
    if fragmentEnabled() {
        addr := os.Getenv("ZAI_FRAG_PROXY_ADDR")
        if addr == "" {
            addr = "127.0.0.1:3002"
        }
        if _, err := startFragProxy(addr); err != nil {
            logError("bypass proxy: " + err.Error())
        } else {
            logInfo("bypass proxy listening on " + addr)
        }
    }

    addr := fmt.Sprintf("%s:%d", config.Server.Host, config.Server.Port)


    // If the operator passed ngrok credentials via env, bring the public
    // link up right away so it recovers automatically on every bridge start.
    if tunnelEnabled() && config.TunnelAutoStart {
        if err := StartTunnel(); err != nil {
            logInfo("tunnel: not started: " + err.Error())
        }
    }
    printBanner(config.Server.Port, maskSecret(config.Auth.Token))

    go func() {
        if err := initializeSession(); err != nil {
            log.Println("[Startup] Session init deferred — will retry on first request.")
        }
        // Warm up model cache
        fetchModelsFromZAI()
    }()

    // ── Session lifecycle ─────────────────────────────────────────────────
    // Every stateless request runs on a REUSED chat session (up to
    // SESSION_REUSE_COUNT requests per chat) instead of one chat per
    // message: one-chat-per-message is flagged by the Aliyun WAF as bot
    // behaviour and gets the egress IP blocked. Reuse is safe — verified
    // e2e that isolated single-turn payloads build no server-side history
    // on a shared chat_id — and each session is still deleted on Z.AI once
    // it hits its reuse limit, so the account never accumulates dead chats.
    // Async keeps a standing batch (SESSION_POOL_SIZE); --sync-mode reuses
    // one sticky session instead of the pool.
    if config.SyncMode {
        log.Printf("[Startup] Session mode: SYNC (--sync-mode: one sticky chat reused up to %dx, deleted on Z.AI + rotated after)", config.SessionReuseCount)
    } else {
        poolWait = time.Duration(config.SessionAcquireTimeout) * time.Second
        if config.SessionAcquireTimeout <= 0 {
            poolWait = 0 // 0 => wait indefinitely for a pooled session
        }
        sessionPool = NewSessionPool(NewZAIChatBackend(), config.SessionPoolSize)
        log.Printf("[Startup] Session mode: ASYNC (pre-made chat batch x%d, each reused up to %dx then deleted on Z.AI + refilled)", sessionPool.Size(), sessionPool.getMaxUses())
        log.Printf("[Startup]               SESSION_POOL_SIZE=%d SESSION_ACQUIRE_TIMEOUT=%ds SESSION_REUSE_COUNT=%d", sessionPool.Size(), config.SessionAcquireTimeout, sessionPool.getMaxUses())
    }

    srv := &http.Server{
        Addr:    addr,
        Handler: handler,
    }

    // Start serving before blocking on signals.
    serveErr := make(chan error, 1)
    go func() {
        serveErr <- srv.ListenAndServe()
    }()

    // Warm the standing session batch in the background; requests are served
    // meanwhile (they simply queue on Acquire until sessions appear).
    if sessionPool != nil {
        sessionPool.Start()
    }

    // ── Graceful shutdown (ported from the DeepseekFreeAPI reference) ─────
    // CTRL+C / SIGTERM stops accepting new connections, lets in-flight
    // responses finish (10s drain deadline), then deletes every still-pooled
    // chat session on Z.AI so nothing is left behind on the account. A
    // second CTRL+C force-exits immediately (default handling is re-armed).
    ctx, stopSignal := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
    defer stopSignal()

    select {
    case err := <-serveErr:
        if err != nil && !errors.Is(err, http.ErrServerClosed) {
            log.Fatal(err)
        }
    case <-ctx.Done():
        stopSignal()
        log.Println("[Shutdown] Graceful shutdown requested — draining connections and clearing all chat sessions...")

        drainCtx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
        if err := srv.Shutdown(drainCtx); err != nil {
            log.Printf("[Shutdown] drain deadline hit (%v); closing remaining connections", err)
            _ = srv.Close()
        }
        cancel()

        // Clear any sessions still pooled (or the sticky sync session) so
        // nothing is left behind on the Z.AI account (checked-out ones are
        // deleted by their own Release).
        if sessionPool != nil {
            sessionPool.Shutdown()
        } else {
            ShutdownSyncSession()
        }
        log.Println("[Shutdown] All chat sessions cleared. Goodbye.")
    }
}
