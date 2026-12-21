package main

import (
	"context"
	"errors"
	"flag"
	"fmt"
	"log"
	"net"
	"net/http"
	"os"
	"os/exec"
	"os/signal"
	"syscall"
	"time"

	"nasexplorer/internal/config"
	"nasexplorer/internal/server"
)

func main() {
	addr := flag.String("addr", "127.0.0.1:8095", "HTTP listen address (keep on 127.0.0.1 for local-only security)")
	cfgDir := flag.String("config-dir", "", "Configuration directory (defaults to ~/.config/nasexplorer)")
	noOpen := flag.Bool("no-open", false, "Do not automatically open the UI window on startup")
	flag.Parse()

	// If an instance of NAS Explorer is already running on addr, simply open the UI window and exit cleanly.
	existingURL := fmt.Sprintf("http://%s", *addr)
	if isAlreadyRunning(existingURL) {
		if !*noOpen {
			openBrowserWindow(existingURL)
		}
		log.Printf("NAS Explorer is already running at %s; opened window.", existingURL)
		return
	}

	dir := *cfgDir
	if dir == "" {
		var err error
		dir, err = config.DefaultDir()
		if err != nil {
			log.Fatalf("Could not determine config directory: %v", err)
		}
	}

	store, err := config.NewStore(dir)
	if err != nil {
		log.Fatalf("Failed to initialize config store in %s: %v", dir, err)
	}

	srv, err := server.New(store, nil)
	if err != nil {
		log.Fatalf("Failed to initialize server: %v", err)
	}
	defer srv.Close()

	ln, err := net.Listen("tcp", *addr)
	if err != nil {
		log.Fatalf("Failed to listen on %s: %v", *addr, err)
	}

	url := fmt.Sprintf("http://%s", ln.Addr().String())
	log.Printf("NAS Explorer running at %s (config stored in %s)", url, dir)

	httpSrv := &http.Server{
		Handler:           srv.Handler(),
		ReadHeaderTimeout: 10 * time.Second,
	}

	if !*noOpen {
		go func() {
			time.Sleep(150 * time.Millisecond)
			openBrowserWindow(url)
		}()
	}

	stop := make(chan os.Signal, 1)
	signal.Notify(stop, syscall.SIGINT, syscall.SIGTERM)

	go func() {
		<-stop
		log.Println("Shutting down NAS Explorer...")
		ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		_ = httpSrv.Shutdown(ctx)
	}()

	if err := httpSrv.Serve(ln); err != nil && !errors.Is(err, http.ErrServerClosed) {
		log.Fatalf("HTTP server error: %v", err)
	}
}

func isAlreadyRunning(baseURL string) bool {
	client := &http.Client{Timeout: 400 * time.Millisecond}
	resp, err := client.Get(baseURL + "/api/health")
	if err != nil {
		return false
	}
	defer resp.Body.Close()
	return resp.StatusCode == http.StatusOK
}

func openBrowserWindow(url string) {
	// Prefer dedicated app-mode window when a Chromium-based browser is available, else xdg-open.
	for _, bin := range []string{"google-chrome", "chromium", "chromium-browser", "brave-browser"} {
		if p, err := exec.LookPath(bin); err == nil {
			_ = exec.Command(p, "--app="+url).Start()
			return
		}
	}
	if p, err := exec.LookPath("xdg-open"); err == nil {
		_ = exec.Command(p, url).Start()
	}
}
