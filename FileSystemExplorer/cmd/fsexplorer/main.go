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

	"filesystemexplorer/internal/server"
)

func main() {
	addr := flag.String("addr", "127.0.0.1:8096", "HTTP listen address (127.0.0.1 for local-only security)")
	noOpen := flag.Bool("no-open", false, "Do not automatically open the UI window on startup")
	flag.Parse()

	existingURL := fmt.Sprintf("http://%s", *addr)
	if isAlreadyRunning(existingURL) {
		if !*noOpen {
			openBrowserWindow(existingURL)
		}
		log.Printf("File System Explorer is already running at %s; opened window.", existingURL)
		return
	}

	srv, err := server.New(nil)
	if err != nil {
		log.Fatalf("Failed to initialize server: %v", err)
	}
	defer srv.Close()

	ln, err := net.Listen("tcp", *addr)
	if err != nil {
		log.Fatalf("Failed to listen on %s: %v", *addr, err)
	}

	url := fmt.Sprintf("http://%s", ln.Addr().String())
	log.Printf("File System Explorer running at %s", url)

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
		log.Println("Shutting down File System Explorer...")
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
