package main

import (
	"context"
	"errors"
	"flag"
	"fmt"
	"log/slog"
	"net"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"time"

	"agy-bridge/internal/acp"
	"agy-bridge/internal/config"
	"agy-bridge/internal/fsgit"
	"agy-bridge/internal/pairing"
	"agy-bridge/internal/server"
	"agy-bridge/internal/store"
	"agy-bridge/internal/sysproxy"
)

func main() {
	if len(os.Args) < 2 {
		printUsage()
		os.Exit(2)
	}

	sub := os.Args[1]
	args := os.Args[2:]

	var err error
	switch sub {
	case "serve":
		err = runServe(args)
	case "pair":
		err = runPair(args)
	case "doctor":
		err = runDoctor(args)
	case "token":
		err = runToken(args)
	case "detect-listen":
		err = runDetectListen(args)
	case "version", "--version", "-v":
		fmt.Printf("agy-bridge %s (%s/%s)\n", server.BridgeVersion, runtime.GOOS, runtime.GOARCH)
		return
	case "help", "--help", "-h":
		printUsage()
		return
	default:
		fmt.Fprintf(os.Stderr, "Unknown subcommand: %q\n\n", sub)
		printUsage()
		os.Exit(2)
	}

	if err != nil {
		fmt.Fprintf(os.Stderr, "Error: %v\n", err)
		os.Exit(1)
	}
}

func printUsage() {
	fmt.Fprintf(os.Stderr, `agy-bridge %s — Official agy acp remote bridge for Antigravity Desktop & AgyMobile

Usage:
  agy-bridge serve         [--config PATH | --config-path PATH] [--detect-listen] [--allow-all-interfaces]
  agy-bridge pair          [--config PATH] [--token RAW_TOKEN] [--rotate] [--url OVERRIDE_URL]
  agy-bridge doctor        [--config PATH] [--probe] [--probe-sandbox]
  agy-bridge token         [--config PATH] [--write] [--plain]
  agy-bridge detect-listen [--port 8787]
  agy-bridge version
`, server.BridgeVersion)
}

func resolveConfigFlag(cfgFlag, cfgPathFlag string) string {
	if strings.TrimSpace(cfgPathFlag) != "" {
		return strings.TrimSpace(cfgPathFlag)
	}
	return strings.TrimSpace(cfgFlag)
}

func runDetectListen(args []string) error {
	fs := flag.NewFlagSet("detect-listen", flag.ContinueOnError)
	port := fs.Int("port", config.DefaultListenPort, "Port to append to detected private IPv4 address")
	if err := fs.Parse(args); err != nil {
		return err
	}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	addr, src := pairing.DetectListenAddress(ctx, *port)
	fmt.Printf("%s (%s)\n", addr, src)
	return nil
}

func runServe(args []string) error {
	fs := flag.NewFlagSet("serve", flag.ContinueOnError)
	cfgFlag := fs.String("config", config.DefaultConfigPath(), "Path to YAML config file (mode 0600 on Unix)")
	cfgPathFlag := fs.String("config-path", "", "Alias for --config with live config reload")
	detectListen := fs.Bool("detect-listen", false, "Auto-detect private/Tailscale listen address (overrides server.listen host)")
	allowAll := fs.Bool("allow-all-interfaces", false, "Explicitly permit binding to 0.0.0.0 or :: (NOT recommended)")
	if err := fs.Parse(args); err != nil {
		return err
	}

	effectiveCfgPath := resolveConfigFlag(*cfgFlag, *cfgPathFlag)
	logger := slog.New(slog.NewTextHandler(os.Stderr, &slog.HandlerOptions{Level: slog.LevelInfo}))

	cfg, err := config.Load(effectiveCfgPath, config.LoadOptions{
		AllowAllInterfaces: *allowAll,
	})
	if err != nil {
		return err
	}

	if *detectListen {
		port := config.DefaultListenPort
		if _, pStr, splitErr := net.SplitHostPort(cfg.Server.Listen); splitErr == nil {
			var parsedPort int
			if _, scanErr := fmt.Sscanf(pStr, "%d", &parsedPort); scanErr == nil && parsedPort > 0 {
				port = parsedPort
			}
		}
		detCtx, detCancel := context.WithTimeout(context.Background(), 5*time.Second)
		detectedAddr, src := pairing.DetectListenAddress(detCtx, port)
		reachable := pairing.DetectReachablePrivateIPs(detCtx)
		detCancel()
		cfg.Server.Listen = detectedAddr
		for _, cand := range reachable {
			candAddr := net.JoinHostPort(cand.IP, fmt.Sprintf("%d", port))
			if candAddr != detectedAddr && candAddr != cfg.Server.LocalListen {
				cfg.Server.ExtraListen = append(cfg.Server.ExtraListen, candAddr)
			}
		}
		logger.Info("auto-detected listen address", "listen", detectedAddr, "extra", cfg.Server.ExtraListen, "source", src)
	}

	if err := os.MkdirAll(cfg.Storage.DataDir, 0700); err != nil {
		return fmt.Errorf("create data_dir: %w", err)
	}
	if err := os.MkdirAll(cfg.Storage.UploadDir, 0700); err != nil {
		return fmt.Errorf("create upload_dir: %w", err)
	}
	if _, err := config.EnsureSafeWorkspaceDir(cfg.DefaultWorkspaceDir()); err != nil {
		return fmt.Errorf("create default workspace dir: %w", err)
	}

	dbPath := filepath.Join(cfg.Storage.DataDir, "bridge.db")
	st, err := store.Open(dbPath)
	if err != nil {
		return fmt.Errorf("open sqlite store: %w", err)
	}
	defer st.Close()

	bootCtx, bootCancel := context.WithTimeout(context.Background(), 10*time.Second)
	_ = st.ResetStaleRunningSessions(bootCtx)
	_ = st.CancelAllPendingPermissions(bootCtx)
	bootCancel()

	rootCtx, rootCancel := context.WithCancel(context.Background())
	defer rootCancel()

	srv := server.New(server.Options{
		Config:     cfg,
		ConfigPath: effectiveCfgPath,
		Store:      st,
		Logger:     logger,
	})

	st.StartRetentionWorker(rootCtx, store.RetentionOptions{
		Interval:            store.DefaultRetentionInterval,
		InitialDelay:        store.DefaultRetentionInitialDelay,
		CompactMinAge:       store.DefaultCompactMinAge,
		AttachmentTTL:       time.Duration(cfg.Storage.AttachmentTTLHours) * time.Hour,
		MaxEventsPerSession: store.DefaultMaxEventsPerSession,
		UploadDir:           cfg.Storage.UploadDir,
		Logger:              logger,
		OnTick: func(context.Context) {
			if pruned := srv.PruneResolvedPermissions(24 * time.Hour); pruned > 0 {
				logger.Debug("retention: pruned resolved permissions", "count", pruned)
			}
		},
	})

	httpSrv := &http.Server{
		Addr:              cfg.Server.Listen,
		Handler:           srv.Handler(),
		ReadHeaderTimeout: 10 * time.Second,
		IdleTimeout:       120 * time.Second,
	}

	rawLn, err := net.Listen("tcp", cfg.Server.Listen)
	if err != nil {
		srv.Shutdown()
		return fmt.Errorf("listen %s: %w", cfg.Server.Listen, err)
	}
	ln := tcpNoDelayListener{Listener: rawLn}

	var (
		localHTTPSrv *http.Server
		localLn      net.Listener
		localBound   string
	)
	if cfg.Server.LocalListen != "" && cfg.Server.LocalListen != cfg.Server.Listen {
		rawLocalLn, lerr := net.Listen("tcp", cfg.Server.LocalListen)
		if lerr != nil {
			_ = ln.Close()
			srv.Shutdown()
			return fmt.Errorf("listen local_listen %s: %w", cfg.Server.LocalListen, lerr)
		}
		localLn = tcpNoDelayListener{Listener: rawLocalLn}
		localBound = localLn.Addr().String()
		localHTTPSrv = &http.Server{
			Addr:              cfg.Server.LocalListen,
			Handler:           srv.Handler(),
			ReadHeaderTimeout: 10 * time.Second,
			IdleTimeout:       120 * time.Second,
		}
	}

	type extraListenerEntry struct {
		addr string
		ln   net.Listener
		srv  *http.Server
	}
	var extraListeners []extraListenerEntry
	var extraBound []string
	for _, extraAddr := range cfg.Server.ExtraListen {
		if extraAddr == "" || extraAddr == cfg.Server.Listen || extraAddr == cfg.Server.LocalListen {
			continue
		}
		rawExtra, eerr := net.Listen("tcp", extraAddr)
		if eerr != nil {
			logger.Warn("optional extra_listen bind failed (continuing with primary listener)", "addr", extraAddr, "err", eerr)
			continue
		}
		wrapped := tcpNoDelayListener{Listener: rawExtra}
		bound := wrapped.Addr().String()
		extraBound = append(extraBound, bound)
		extraListeners = append(extraListeners, extraListenerEntry{
			addr: bound,
			ln:   wrapped,
			srv: &http.Server{
				Addr:              bound,
				Handler:           srv.Handler(),
				ReadHeaderTimeout: 10 * time.Second,
				IdleTimeout:       120 * time.Second,
			},
		})
	}

	srv.SetBoundAddresses(ln.Addr().String(), localBound)
	srv.SetExtraBoundAddresses(extraBound)

	// Start cross-platform live config watcher (reloads token/projects/proxy on external config edits).
	go watchConfigFile(rootCtx, effectiveCfgPath, *allowAll, srv, logger)

	logger.Info("agy-bridge listening",
		"name", cfg.Server.Name,
		"platform", runtime.GOOS,
		"addr", ln.Addr().String(),
		"extra_addrs", extraBound,
		"local_addr", localBound,
		"projects", len(cfg.Projects),
		"db", dbPath,
	)

	sigCh := make(chan os.Signal, 2)
	notifyBridgeSignals(sigCh)

	errCh := make(chan error, 2+len(extraListeners))
	go func() {
		if err := httpSrv.Serve(ln); err != nil && !errors.Is(err, http.ErrServerClosed) {
			errCh <- fmt.Errorf("remote listener: %w", err)
		}
	}()
	if localHTTPSrv != nil && localLn != nil {
		go func() {
			if err := localHTTPSrv.Serve(localLn); err != nil && !errors.Is(err, http.ErrServerClosed) {
				errCh <- fmt.Errorf("local listener: %w", err)
			}
		}()
	}
	for _, extra := range extraListeners {
		entry := extra
		go func() {
			if err := entry.srv.Serve(entry.ln); err != nil && !errors.Is(err, http.ErrServerClosed) {
				logger.Warn("extra private listener exited", "addr", entry.addr, "err", err)
			}
		}()
	}

	// Start system proxy watcher and async ACP warm-up only after listeners are bound and serving
	// so health, info, SQLite reads, and WebSocket snapshot connections respond immediately on cold boot.
	srv.StartProxyWatcher(sysproxy.DefaultWatchInterval)
	srv.StartACPAsync(rootCtx)

	shutdownHTTP := func() {
		shutCtx, shutCancel := context.WithTimeout(context.Background(), 15*time.Second)
		defer shutCancel()
		_ = httpSrv.Shutdown(shutCtx)
		if localHTTPSrv != nil {
			_ = localHTTPSrv.Shutdown(shutCtx)
		}
		for _, extra := range extraListeners {
			_ = extra.srv.Shutdown(shutCtx)
		}
	}

	for {
		select {
		case err := <-errCh:
			rootCancel()
			shutdownHTTP()
			srv.Shutdown()
			return err
		case sig := <-sigCh:
			if isReloadSignal(sig) {
				reloaded, rerr := config.Load(effectiveCfgPath, config.LoadOptions{AllowAllInterfaces: *allowAll})
				if rerr != nil {
					logger.Warn("SIGHUP config reload failed", "err", rerr)
				} else {
					srv.ReloadFromConfig(reloaded)
					logger.Info("SIGHUP reloaded configuration (token, projects, proxy)")
				}
				continue
			}

			logger.Info("shutdown signal received", "signal", sig.String())
			rootCancel()
			shutdownHTTP()
			srv.Shutdown()
			return nil
		}
	}
}

// tcpNoDelayListener wraps a net.Listener to disable Nagle's algorithm (TCP_NODELAY)
// and enable TCP keepalives on every accepted LAN/Tailscale HTTP & WebSocket connection.
type tcpNoDelayListener struct {
	net.Listener
}

func (l tcpNoDelayListener) Accept() (net.Conn, error) {
	conn, err := l.Listener.Accept()
	if err != nil {
		return nil, err
	}
	if tc, ok := conn.(*net.TCPConn); ok {
		_ = tc.SetNoDelay(true)
		_ = tc.SetKeepAlive(true)
		_ = tc.SetKeepAlivePeriod(30 * time.Second)
	}
	return conn, nil
}

func watchConfigFile(ctx context.Context, cfgPath string, allowAll bool, srv *server.Server, logger *slog.Logger) {
	if strings.TrimSpace(cfgPath) == "" || srv == nil {
		return
	}
	var lastSeen time.Time
	if info, err := os.Stat(cfgPath); err == nil {
		lastSeen = info.ModTime()
	}
	ticker := time.NewTicker(3 * time.Second)
	defer ticker.Stop()

	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			info, err := os.Stat(cfgPath)
			if err != nil {
				continue
			}
			modTime := info.ModTime()
			if !modTime.After(lastSeen) {
				continue
			}
			lastSeen = modTime

			// Skip reload if this exact mtime came from Server's own atomic config.Save.
			if saved := srv.LastSavedConfigModTime(); !saved.IsZero() && modTime.Equal(saved) {
				continue
			}

			reloaded, rerr := config.Load(cfgPath, config.LoadOptions{AllowAllInterfaces: allowAll})
			if rerr != nil {
				logger.Warn("live config reload failed", "path", cfgPath, "err", rerr)
				continue
			}
			srv.ReloadFromConfig(reloaded)
			logger.Info("live reloaded config file", "path", cfgPath)
		}
	}
}

func runPair(args []string) error {
	fs := flag.NewFlagSet("pair", flag.ContinueOnError)
	cfgFlag := fs.String("config", config.DefaultConfigPath(), "Path to YAML config file")
	cfgPathFlag := fs.String("config-path", "", "Alias for --config")
	rawTokenFlag := fs.String("token", "", "Existing raw bearer token matching config.yaml (read-only)")
	rotate := fs.Bool("rotate", false, "Generate and save a fresh bearer token to config.yaml before printing QR")
	noReload := fs.Bool("no-reload", false, "Do not automatically send SIGHUP to running systemd user agy-bridge.service after rotating token")
	urlOverride := fs.String("url", "", "Override server URL embedded in QR code (e.g. http://100.64.0.10:8787)")
	scheme := fs.String("scheme", "http", "URL scheme when deriving URL from server.listen (http or https)")
	allowAll := fs.Bool("allow-all-interfaces", false, "Allow config with 0.0.0.0 listen address")
	if err := fs.Parse(args); err != nil {
		return err
	}

	effectiveCfgPath := resolveConfigFlag(*cfgFlag, *cfgPathFlag)
	cfg, err := config.Load(effectiveCfgPath, config.LoadOptions{AllowAllInterfaces: *allowAll})
	if err != nil {
		return err
	}

	rawToken := strings.TrimSpace(*rawTokenFlag)
	if rawToken == "" {
		rawToken = strings.TrimSpace(os.Getenv("AGY_BRIDGE_TOKEN"))
	}

	rotated := false
	if *rotate || rawToken == "" {
		newTok, newHash, err := config.GenerateToken()
		if err != nil {
			return err
		}
		cfg.Server.TokenSHA256 = newHash
		if err := config.Save(effectiveCfgPath, cfg); err != nil {
			return fmt.Errorf("save rotated token to config: %w", err)
		}
		rawToken = newTok
		rotated = true
	} else if !config.VerifyToken(rawToken, cfg.Server.TokenSHA256) {
		return errors.New("provided --token does not match server.token_sha256 in config.yaml (pass --rotate to issue a new token)")
	}

	serverURL := strings.TrimSpace(*urlOverride)
	if serverURL == "" {
		host, port, err := net.SplitHostPort(cfg.Server.Listen)
		if err != nil {
			return fmt.Errorf("parse server.listen: %w", err)
		}
		// If listening on wildcard or loopback, try auto-detecting Tailscale/private IP for mobile reachability.
		ip := net.ParseIP(host)
		if host == "" || (ip != nil && (ip.IsUnspecified() || ip.IsLoopback())) {
			ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
			bestIP, src, derr := pairing.DetectBestIP(ctx)
			cancel()
			if derr == nil && bestIP != "" {
				host = bestIP
				fmt.Fprintf(os.Stderr, "Note: Derived pairing host %s (%s) because server.listen is %s.\n", host, src, cfg.Server.Listen)
			}
		}
		serverURL = fmt.Sprintf("%s://%s", *scheme, net.JoinHostPort(host, port))
	}

	payload := pairing.Payload{
		Name:  cfg.Server.Name,
		URL:   serverURL,
		Token: rawToken,
	}

	fmt.Printf("AgyMobile Pairing — %s (%s)\n\n", payload.Name, payload.URL)
	uri, err := pairing.RenderPairingQR(os.Stdout, payload)
	if err != nil {
		return err
	}
	fmt.Printf("\nPairing URI:\n  %s\n", uri)
	if rotated {
		if runtime.GOOS == "windows" {
			fmt.Printf("\nNote: A new bearer token was generated and saved (SHA-256) to %s.\n", effectiveCfgPath)
			fmt.Printf("      Running agy-bridge instances reload updated config files automatically within 3s.\n")
		} else {
			fmt.Printf("\nNote: A new bearer token was generated and saved (SHA-256) to %s (mode 0600).\n", effectiveCfgPath)
			if !*noReload && tryReloadSystemdUserService(effectiveCfgPath) {
				fmt.Printf("      Reloaded active systemd user service agy-bridge.service via SIGHUP (new token is live).\n")
			} else {
				fmt.Printf("      If agy-bridge is already running, reload or restart it: systemctl --user reload-or-restart agy-bridge\n")
			}
		}
	}
	return nil
}

// tryReloadSystemdUserService sends SIGHUP to active user-level agy-bridge.service
// ONLY when cfgPath matches the default user config path, so temp/test runs never touch the live daemon.
func tryReloadSystemdUserService(cfgPath string) bool {
	if runtime.GOOS == "windows" {
		return false
	}
	absCfg, err1 := filepath.Abs(cfgPath)
	absDef, err2 := filepath.Abs(config.DefaultConfigPath())
	if err1 != nil || err2 != nil || filepath.Clean(absCfg) != filepath.Clean(absDef) {
		return false
	}
	if _, err := exec.LookPath("systemctl"); err != nil {
		return false
	}
	checkCtx, checkCancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer checkCancel()
	if err := exec.CommandContext(checkCtx, "systemctl", "--user", "is-active", "--quiet", "agy-bridge.service").Run(); err != nil {
		return false
	}
	reloadCtx, reloadCancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer reloadCancel()
	return exec.CommandContext(reloadCtx, "systemctl", "--user", "kill", "--kill-who=main", "-s", "HUP", "agy-bridge.service").Run() == nil
}

func runDoctor(args []string) error {
	fs := flag.NewFlagSet("doctor", flag.ContinueOnError)
	cfgFlag := fs.String("config", config.DefaultConfigPath(), "Path to YAML config file")
	cfgPathFlag := fs.String("config-path", "", "Alias for --config")
	probeFlag := fs.Bool("probe", true, "Run live `agy acp` initialize & session/list auth probe")
	probeSandbox := fs.Bool("probe-sandbox", false, "Also probe `agy acp --process-per-session --sandbox`")
	allowAll := fs.Bool("allow-all-interfaces", false, "Allow config with 0.0.0.0 listen address")
	if err := fs.Parse(args); err != nil {
		return err
	}

	effectiveCfgPath := resolveConfigFlag(*cfgFlag, *cfgPathFlag)

	failures := 0
	ok := func(label, detail string) { fmt.Printf("[OK]   %-24s %s\n", label, detail) }
	warn := func(label, detail string) { fmt.Printf("[WARN] %-24s %s\n", label, detail) }
	fail := func(label, detail string) {
		fmt.Printf("[FAIL] %-24s %s\n", label, detail)
		failures++
	}

	// 1. Config & permissions
	var cfg *config.Config
	if _, statErr := os.Stat(effectiveCfgPath); statErr == nil {
		if err := config.CheckFilePermissions(effectiveCfgPath); err != nil {
			fail("config permissions", err.Error())
		} else if runtime.GOOS == "windows" {
			ok("config permissions", fmt.Sprintf("%s (user-scoped)", effectiveCfgPath))
		} else {
			ok("config permissions", fmt.Sprintf("%s (0600)", effectiveCfgPath))
		}
		loaded, err := config.Load(effectiveCfgPath, config.LoadOptions{
			AllowAllInterfaces: *allowAll,
			SkipPermCheck:      true,
		})
		if err != nil {
			fail("config validation", err.Error())
		} else {
			cfg = loaded
			ok("config validation", fmt.Sprintf("name=%q listen=%s local=%s projects=%d", cfg.Server.Name, cfg.Server.Listen, cfg.Server.LocalListen, len(cfg.Projects)))
		}
	} else {
		warn("config file", fmt.Sprintf("%s does not exist yet (will still check host toolchain)", effectiveCfgPath))
	}

	// 2. System proxy detection
	var proxyCfg sysproxy.Config
	if cfg != nil {
		proxyCfg = sysproxy.Config{
			Mode:          cfg.Proxy.Mode,
			ManualURL:     cfg.Proxy.ManualURL,
			ManualNoProxy: cfg.Proxy.ManualNoProxy,
		}
	}
	proxyMgr, pErr := sysproxy.NewManager(proxyCfg)
	var proxyChildEnv []string
	if pErr != nil {
		warn("system proxy", sysproxy.RedactText(pErr.Error()))
	} else {
		st := proxyMgr.Status(false, 0, time.Time{}).Redacted()
		if st.Enabled {
			ok("system proxy", fmt.Sprintf("mode=%s source=%s url=%s", st.Mode, st.Source, st.EffectiveURL))
		} else {
			ok("system proxy", fmt.Sprintf("mode=%s source=%s (direct/none)", st.Mode, st.Source))
		}
		var extra []string
		if cfg != nil {
			extra = cfg.Agy.ExtraEnv
		}
		proxyChildEnv = proxyMgr.ChildEnv(os.Environ(), extra)
	}

	// 3. Tailscale & private network detection (graceful fallback when Tailscale is absent)
	netCtx, netCancel := context.WithTimeout(context.Background(), 5*time.Second)
	tsIP, tsErr := pairing.DetectTailscaleIP(netCtx)
	netCancel()
	if tsErr == nil {
		ok("tailscale ipv4", tsIP)
	} else {
		privIP, privErr := pairing.DetectLocalPrivateIP()
		if privErr == nil {
			warn("tailscale ipv4", fmt.Sprintf("not active (%v); private IPv4 fallback=%s", tsErr, privIP))
		} else {
			warn("tailscale ipv4", fmt.Sprintf("not active (%v); no non-loopback private IPv4 found", tsErr))
		}
	}

	// 4. Git availability
	gitCtx, gitCancel := context.WithTimeout(context.Background(), 5*time.Second)
	gitOut, gitErr := exec.CommandContext(gitCtx, "git", "--version").CombinedOutput()
	gitCancel()
	if gitErr != nil {
		fail("git cli", gitErr.Error())
	} else {
		ok("git cli", strings.TrimSpace(string(gitOut)))
	}

	// 5. Official `agy` binary check
	configuredBin := ""
	configuredAppDataDir := ""
	var extraEnv []string
	disableTelemetry := false
	if cfg != nil {
		configuredBin = cfg.Agy.BinaryPath
		configuredAppDataDir = cfg.Agy.AppDataDir
		extraEnv = cfg.Agy.ExtraEnv
		disableTelemetry = cfg.Agy.DisableTelemetry
	}
	agyBin, binErr := config.ResolveAgyBinary(configuredBin)
	if binErr != nil {
		fail("agy binary", binErr.Error())
	} else {
		verCtx, verCancel := context.WithTimeout(context.Background(), 10*time.Second)
		verOut, verErr := exec.CommandContext(verCtx, agyBin, "--version").CombinedOutput()
		verCancel()
		if verErr != nil {
			fail("agy binary", fmt.Sprintf("%s (--version failed: %v)", agyBin, verErr))
		} else {
			ok("agy binary", fmt.Sprintf("%s (%s)", agyBin, strings.TrimSpace(string(verOut))))
		}
	}

	// 6. Live `agy acp` probe (zero ~/.gemini/ access; official stdio JSON-RPC only, with system proxy injected)
	if *probeFlag && binErr == nil {
		probeLogger := slog.New(slog.NewTextHandler(os.Stderr, &slog.HandlerOptions{Level: slog.LevelWarn}))
		pCtx, pCancel := context.WithTimeout(context.Background(), 40*time.Second)
		initRes, authStatus, pErr := acp.ProbeWithAppDataDir(pCtx, agyBin, configuredAppDataDir, extraEnv, proxyChildEnv, disableTelemetry, false, probeLogger)
		pCancel()
		if pErr != nil {
			fail("agy acp probe", pErr.Error())
		} else {
			ok("agy acp handshake", fmt.Sprintf("%s v%s (protocol=%d image=%v embeddedContext=%v)",
				initRes.AgentInfo.Name, initRes.AgentInfo.Version, initRes.ProtocolVersion,
				initRes.AgentCapabilities.PromptCapabilities.Image,
				initRes.AgentCapabilities.PromptCapabilities.EmbeddedContext,
			))
			switch authStatus {
			case acp.AuthStatusAuthenticated:
				ok("agy acp auth", "authenticated")
			case acp.AuthStatusUnauthenticated:
				fail("agy acp auth", "unauthenticated (-32000); run `agy acp --login` on this host")
			default:
				warn("agy acp auth", "status unknown")
			}
		}

		if *probeSandbox {
			sbxCtx, sbxCancel := context.WithTimeout(context.Background(), 30*time.Second)
			sbxInit, _, sbxErr := acp.ProbeWithAppDataDir(sbxCtx, agyBin, configuredAppDataDir, extraEnv, proxyChildEnv, disableTelemetry, true, probeLogger)
			sbxCancel()
			if sbxErr != nil {
				fail("agy acp sandbox", sbxErr.Error())
			} else {
				ok("agy acp sandbox", fmt.Sprintf("verified (%s v%s)", sbxInit.AgentInfo.Name, sbxInit.AgentInfo.Version))
			}
		}
	}

	// 7. Whitelisted project readability & Git inspection
	if cfg != nil {
		for _, p := range cfg.Projects {
			info, err := os.Stat(p.Path)
			if err != nil || !info.IsDir() {
				fail("project:"+p.ID, fmt.Sprintf("%s unreadable or not a directory", p.Path))
				continue
			}
			stCtx, stCancel := context.WithTimeout(context.Background(), 5*time.Second)
			st, gErr := fsgit.GitStatus(stCtx, p.Path)
			stCancel()
			if gErr != nil {
				ok("project:"+p.ID, fmt.Sprintf("%s (readable, non-git)", p.Path))
			} else {
				ok("project:"+p.ID, fmt.Sprintf("%s (git branch=%s dirty=%d)", p.Path, st.Branch, st.DirtyCount))
			}
		}
	}

	if failures > 0 {
		return fmt.Errorf("doctor found %d failure(s)", failures)
	}
	return nil
}

func runToken(args []string) error {
	fs := flag.NewFlagSet("token", flag.ContinueOnError)
	cfgFlag := fs.String("config", config.DefaultConfigPath(), "Path to YAML config file (used with --write)")
	cfgPathFlag := fs.String("config-path", "", "Alias for --config")
	write := fs.Bool("write", false, "Update server.token_sha256 in config.yaml (enforcing 0600 on Unix)")
	plain := fs.Bool("plain", false, "Print machine-readable token=... and sha256=... lines")
	allowAll := fs.Bool("allow-all-interfaces", false, "Allow config with 0.0.0.0 when using --write")
	if err := fs.Parse(args); err != nil {
		return err
	}

	effectiveCfgPath := resolveConfigFlag(*cfgFlag, *cfgPathFlag)
	raw, hash, err := config.GenerateToken()
	if err != nil {
		return err
	}

	if *write {
		cfg, err := config.Load(effectiveCfgPath, config.LoadOptions{
			AllowAllInterfaces: *allowAll,
			SkipPermCheck:      true,
		})
		if err != nil {
			return err
		}
		cfg.Server.TokenSHA256 = hash
		if err := config.Save(effectiveCfgPath, cfg); err != nil {
			return err
		}
	}

	if *plain {
		fmt.Printf("token=%s\nsha256=%s\n", raw, hash)
		return nil
	}

	fmt.Printf("Bearer Token (save this once; NEVER committed to config):\n  %s\n\n", raw)
	fmt.Printf("SHA-256 Digest (server.token_sha256):\n  %s\n", hash)
	if *write {
		if runtime.GOOS == "windows" {
			fmt.Printf("\nUpdated %s.\n", effectiveCfgPath)
		} else {
			fmt.Printf("\nUpdated %s (mode 0600).\n", effectiveCfgPath)
		}
	}
	return nil
}
