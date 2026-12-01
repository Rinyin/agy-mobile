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
	"os/signal"
	"path/filepath"
	"strings"
	"syscall"
	"time"

	"agy-bridge/internal/acp"
	"agy-bridge/internal/config"
	"agy-bridge/internal/fsgit"
	"agy-bridge/internal/pairing"
	"agy-bridge/internal/server"
	"agy-bridge/internal/store"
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
	case "version", "--version", "-v":
		fmt.Printf("agy-bridge %s\n", server.BridgeVersion)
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
	fmt.Fprintf(os.Stderr, `agy-bridge %s — Official agy acp remote bridge for AgyMobile

Usage:
  agy-bridge serve   [--config PATH] [--allow-all-interfaces]
  agy-bridge pair    [--config PATH] [--token RAW_TOKEN] [--rotate] [--url OVERRIDE_URL]
  agy-bridge doctor  [--config PATH] [--probe] [--probe-sandbox]
  agy-bridge token   [--config PATH] [--write] [--plain]
  agy-bridge version
`, server.BridgeVersion)
}

func runServe(args []string) error {
	fs := flag.NewFlagSet("serve", flag.ContinueOnError)
	cfgPath := fs.String("config", config.DefaultConfigPath(), "Path to YAML config file (must have mode 0600)")
	allowAll := fs.Bool("allow-all-interfaces", false, "Explicitly permit binding to 0.0.0.0 or :: (NOT recommended)")
	if err := fs.Parse(args); err != nil {
		return err
	}

	logger := slog.New(slog.NewTextHandler(os.Stderr, &slog.HandlerOptions{Level: slog.LevelInfo}))

	cfg, err := config.Load(*cfgPath, config.LoadOptions{
		AllowAllInterfaces: *allowAll,
	})
	if err != nil {
		return err
	}

	if err := os.MkdirAll(cfg.Storage.DataDir, 0700); err != nil {
		return fmt.Errorf("create data_dir: %w", err)
	}
	if err := os.MkdirAll(cfg.Storage.UploadDir, 0700); err != nil {
		return fmt.Errorf("create upload_dir: %w", err)
	}
	if err := os.MkdirAll(cfg.DefaultWorkspaceDir(), 0755); err != nil {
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

	st.StartRetentionWorker(rootCtx, store.RetentionOptions{
		Interval:            store.DefaultRetentionInterval,
		AttachmentTTL:       time.Duration(cfg.Storage.AttachmentTTLHours) * time.Hour,
		MaxEventsPerSession: store.DefaultMaxEventsPerSession,
		UploadDir:           cfg.Storage.UploadDir,
		Logger:              logger,
	})

	srv := server.New(server.Options{
		Config: cfg,
		Store:  st,
		Logger: logger,
	})

	acpBootCtx, acpBootCancel := context.WithTimeout(rootCtx, 30*time.Second)
	if err := srv.StartACP(acpBootCtx); err != nil {
		logger.Warn("initial agy acp startup failed (server will still start and retry on demand)", "err", err)
	}
	acpBootCancel()

	httpSrv := &http.Server{
		Addr:              cfg.Server.Listen,
		Handler:           srv.Handler(),
		ReadHeaderTimeout: 10 * time.Second,
		IdleTimeout:       120 * time.Second,
	}

	ln, err := net.Listen("tcp", cfg.Server.Listen)
	if err != nil {
		srv.Shutdown()
		return fmt.Errorf("listen %s: %w", cfg.Server.Listen, err)
	}

	logger.Info("agy-bridge listening",
		"name", cfg.Server.Name,
		"addr", ln.Addr().String(),
		"projects", len(cfg.Projects),
		"db", dbPath,
	)

	sigCh := make(chan os.Signal, 2)
	signal.Notify(sigCh, syscall.SIGINT, syscall.SIGTERM, syscall.SIGHUP)

	errCh := make(chan error, 1)
	go func() {
		if err := httpSrv.Serve(ln); err != nil && !errors.Is(err, http.ErrServerClosed) {
			errCh <- err
		}
		close(errCh)
	}()

	for {
		select {
		case err := <-errCh:
			rootCancel()
			srv.Shutdown()
			return err
		case sig := <-sigCh:
			if sig == syscall.SIGHUP {
				reloaded, rerr := config.Load(*cfgPath, config.LoadOptions{AllowAllInterfaces: *allowAll})
				if rerr != nil {
					logger.Warn("SIGHUP config reload failed", "err", rerr)
				} else {
					srv.ReloadTokenHash(reloaded.Server.TokenSHA256)
					logger.Info("SIGHUP reloaded bearer token hash")
				}
				continue
			}

			logger.Info("shutdown signal received", "signal", sig.String())
			rootCancel()
			shutCtx, shutCancel := context.WithTimeout(context.Background(), 15*time.Second)
			_ = httpSrv.Shutdown(shutCtx)
			shutCancel()
			srv.Shutdown()
			return nil
		}
	}
}

func runPair(args []string) error {
	fs := flag.NewFlagSet("pair", flag.ContinueOnError)
	cfgPath := fs.String("config", config.DefaultConfigPath(), "Path to YAML config file")
	rawTokenFlag := fs.String("token", "", "Existing raw bearer token matching config.yaml (read-only)")
	rotate := fs.Bool("rotate", false, "Generate and save a fresh bearer token to config.yaml before printing QR")
	noReload := fs.Bool("no-reload", false, "Do not automatically send SIGHUP to running systemd user agy-bridge.service after rotating token")
	urlOverride := fs.String("url", "", "Override server URL embedded in QR code (e.g. http://100.64.0.10:8787)")
	scheme := fs.String("scheme", "http", "URL scheme when deriving URL from server.listen (http or https)")
	allowAll := fs.Bool("allow-all-interfaces", false, "Allow config with 0.0.0.0 listen address")
	if err := fs.Parse(args); err != nil {
		return err
	}

	cfg, err := config.Load(*cfgPath, config.LoadOptions{AllowAllInterfaces: *allowAll})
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
		if err := config.Save(*cfgPath, cfg); err != nil {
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
		fmt.Printf("\nNote: A new bearer token was generated and saved (SHA-256) to %s (mode 0600).\n", *cfgPath)
		if !*noReload && tryReloadSystemdUserService(*cfgPath) {
			fmt.Printf("      Reloaded active systemd user service agy-bridge.service via SIGHUP (new token is live).\n")
		} else {
			fmt.Printf("      If agy-bridge is already running, reload or restart it: systemctl --user reload-or-restart agy-bridge\n")
		}
	}
	return nil
}

// tryReloadSystemdUserService sends SIGHUP to active user-level agy-bridge.service
// ONLY when cfgPath matches the default user config path, so temp/test runs never touch the live daemon.
func tryReloadSystemdUserService(cfgPath string) bool {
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
	cfgPath := fs.String("config", config.DefaultConfigPath(), "Path to YAML config file")
	probeFlag := fs.Bool("probe", true, "Run live `agy acp` initialize & session/list auth probe")
	probeSandbox := fs.Bool("probe-sandbox", false, "Also probe `agy acp --process-per-session --sandbox`")
	allowAll := fs.Bool("allow-all-interfaces", false, "Allow config with 0.0.0.0 listen address")
	if err := fs.Parse(args); err != nil {
		return err
	}

	failures := 0
	ok := func(label, detail string) { fmt.Printf("[OK]   %-24s %s\n", label, detail) }
	warn := func(label, detail string) { fmt.Printf("[WARN] %-24s %s\n", label, detail) }
	fail := func(label, detail string) {
		fmt.Printf("[FAIL] %-24s %s\n", label, detail)
		failures++
	}

	// 1. Config & permissions
	var cfg *config.Config
	if _, statErr := os.Stat(*cfgPath); statErr == nil {
		if err := config.CheckFilePermissions(*cfgPath); err != nil {
			fail("config permissions", err.Error())
		} else {
			ok("config permissions", fmt.Sprintf("%s (0600)", *cfgPath))
		}
		loaded, err := config.Load(*cfgPath, config.LoadOptions{
			AllowAllInterfaces: *allowAll,
			SkipPermCheck:      true,
		})
		if err != nil {
			fail("config validation", err.Error())
		} else {
			cfg = loaded
			ok("config validation", fmt.Sprintf("name=%q listen=%s projects=%d", cfg.Server.Name, cfg.Server.Listen, len(cfg.Projects)))
		}
	} else {
		warn("config file", fmt.Sprintf("%s does not exist yet (will still check host toolchain)", *cfgPath))
	}

	// 2. Tailscale & private network detection (graceful fallback when Tailscale is absent)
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

	// 3. Git availability
	gitCtx, gitCancel := context.WithTimeout(context.Background(), 5*time.Second)
	gitOut, gitErr := exec.CommandContext(gitCtx, "git", "--version").CombinedOutput()
	gitCancel()
	if gitErr != nil {
		fail("git cli", gitErr.Error())
	} else {
		ok("git cli", strings.TrimSpace(string(gitOut)))
	}

	// 4. Official `agy` binary check
	configuredBin := ""
	var extraEnv []string
	disableTelemetry := false
	if cfg != nil {
		configuredBin = cfg.Agy.BinaryPath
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

	// 5. Live `agy acp` probe (zero ~/.gemini/ access; official stdio JSON-RPC only)
	if *probeFlag && binErr == nil {
		probeLogger := slog.New(slog.NewTextHandler(os.Stderr, &slog.HandlerOptions{Level: slog.LevelWarn}))
		pCtx, pCancel := context.WithTimeout(context.Background(), 40*time.Second)
		initRes, authStatus, pErr := acp.Probe(pCtx, agyBin, extraEnv, disableTelemetry, false, probeLogger)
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
			sbxInit, _, sbxErr := acp.Probe(sbxCtx, agyBin, extraEnv, disableTelemetry, true, probeLogger)
			sbxCancel()
			if sbxErr != nil {
				fail("agy acp sandbox", sbxErr.Error())
			} else {
				ok("agy acp sandbox", fmt.Sprintf("verified (%s v%s)", sbxInit.AgentInfo.Name, sbxInit.AgentInfo.Version))
			}
		}
	}

	// 6. Whitelisted project readability & Git inspection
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
	cfgPath := fs.String("config", config.DefaultConfigPath(), "Path to YAML config file (used with --write)")
	write := fs.Bool("write", false, "Update server.token_sha256 in config.yaml (enforcing 0600)")
	plain := fs.Bool("plain", false, "Print machine-readable token=... and sha256=... lines")
	allowAll := fs.Bool("allow-all-interfaces", false, "Allow config with 0.0.0.0 when using --write")
	if err := fs.Parse(args); err != nil {
		return err
	}

	raw, hash, err := config.GenerateToken()
	if err != nil {
		return err
	}

	if *write {
		cfg, err := config.Load(*cfgPath, config.LoadOptions{
			AllowAllInterfaces: *allowAll,
			SkipPermCheck:      true,
		})
		if err != nil {
			return err
		}
		cfg.Server.TokenSHA256 = hash
		if err := config.Save(*cfgPath, cfg); err != nil {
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
		fmt.Printf("\nUpdated %s (mode 0600).\n", *cfgPath)
	}
	return nil
}
