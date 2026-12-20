package main

import (
	"context"
	"crypto/rand"
	"crypto/subtle"
	"embed"
	"encoding/hex"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"log"
	"net"
	"net/http"
	"os"
	"os/exec"
	"os/signal"
	"runtime"
	"sync"
	"time"

	"github.com/Genusor/lhcar-sdk/core"
)

//go:embed index.html
var assets embed.FS

type connection struct {
	Host      string
	Source    string
	VideoOnly bool
}

type desktopStats struct {
	core.Stats
	connection
	Connected bool
	Session   uint64
}

type desktop struct {
	mu      sync.Mutex
	client  *core.Client
	config  connection
	session uint64
}

func (d *desktop) status() desktopStats {
	d.mu.Lock()
	defer d.mu.Unlock()
	s := desktopStats{connection: d.config, Connected: d.client != nil, Session: d.session}
	s.FrameAgeMs = -1
	if d.client != nil {
		s.Stats = d.client.Statistics()
	}
	return s
}

func (d *desktop) snapshot() ([]byte, uint64, uint64) {
	d.mu.Lock()
	defer d.mu.Unlock()
	if d.client == nil {
		return nil, d.session, 0
	}
	f, s := d.client.Snapshot()
	return f, d.session, s.Frames
}

func validIPv4(s string) bool {
	ip := net.ParseIP(s)
	return ip != nil && ip.To4() != nil && !ip.IsUnspecified() && !ip.IsMulticast() && !ip.Equal(net.IPv4bcast)
}

func (d *desktop) connect(cfg connection) error {
	if !validIPv4(cfg.Host) || (cfg.Source != "" && !validIPv4(cfg.Source)) {
		return errors.New("Укажите IPv4 машинки/симулятора и, при необходимости, локальный IPv4")
	}
	hostIP := net.ParseIP(cfg.Host)
	if !hostIP.IsPrivate() && !hostIP.IsLoopback() {
		return errors.New("Разрешены только локальные частные IPv4 и loopback")
	}
	d.mu.Lock()
	defer d.mu.Unlock()
	// Never silently replace a running session.
	if d.client != nil {
		return errors.New("Сначала отключите текущую сессию")
	}
	c := core.New()
	var err error
	if cfg.VideoOnly {
		err = c.StartVideoOnly(cfg.Host, cfg.Source)
	} else {
		err = c.Start(cfg.Host, cfg.Source)
	}
	if err != nil {
		return err
	}
	d.config = cfg
	d.session++
	d.client = c
	return nil
}

func (d *desktop) disconnect() {
	d.mu.Lock()
	defer d.mu.Unlock()
	if d.client != nil {
		d.client.Arm(false)
		d.client.Stop()
		d.client = nil
		d.session++
	}
}

type command struct {
	Action  string
	Session uint64
	Fast    bool
}

func (d *desktop) control(v command) error {
	d.mu.Lock()
	defer d.mu.Unlock()
	if d.client == nil || v.Session != d.session {
		return errors.New("Сессия не активна")
	}
	c := d.client
	switch v.Action {
	case "arm":
		if d.config.VideoOnly {
			return errors.New("В режиме просмотра управление отключено")
		}
		c.Arm(true)
		if !c.Statistics().Armed {
			return errors.New("Управление недоступно: дождитесь свежего видео и соединения")
		}
	case "stop":
		c.Arm(false)
	case "speed":
		c.SetSpeedMode(v.Fast)
	case "forward", "backward", "left", "right", "neutral":
		c.Drive(v.Action)
	default:
		return errors.New("Неизвестная команда")
	}
	return nil
}

func jsonBody(w http.ResponseWriter, r *http.Request, dst any) bool {
	r.Body = http.MaxBytesReader(w, r.Body, 2048)
	if err := json.NewDecoder(r.Body).Decode(dst); err != nil {
		http.Error(w, "bad request", http.StatusBadRequest)
		return false
	}
	return true
}

func handler(d *desktop, localAddr, token string, exit context.CancelFunc) http.Handler {
	mux := http.NewServeMux()
	authorize := func(w http.ResponseWriter, r *http.Request) bool {
		cookie, err := r.Cookie("lhcar")
		if r.Method != http.MethodPost || err != nil ||
			subtle.ConstantTimeCompare([]byte(cookie.Value), []byte(token)) != 1 ||
			r.Header.Get("X-LHCar") != "1" ||
			(r.Header.Get("Origin") != "" && r.Header.Get("Origin") != "http://"+localAddr) {
			http.Error(w, "forbidden", http.StatusForbidden)
			return false
		}
		return true
	}
	mux.HandleFunc("/", func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/" || r.Method != http.MethodGet {
			http.NotFound(w, r)
			return
		}
		http.SetCookie(w, &http.Cookie{Name: "lhcar", Value: token, Path: "/", SameSite: http.SameSiteStrictMode, HttpOnly: true})
		b, _ := assets.ReadFile("index.html")
		w.Header().Set("Content-Type", "text/html; charset=utf-8")
		w.Write(b)
	})
	mux.HandleFunc("/stats", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		json.NewEncoder(w).Encode(d.status())
	})
	mux.HandleFunc("/connect", func(w http.ResponseWriter, r *http.Request) {
		if !authorize(w, r) {
			return
		}
		var cfg connection
		if !jsonBody(w, r, &cfg) {
			return
		}
		if err := d.connect(cfg); err != nil {
			http.Error(w, err.Error(), http.StatusConflict)
			return
		}
		w.WriteHeader(http.StatusNoContent)
	})
	mux.HandleFunc("/disconnect", func(w http.ResponseWriter, r *http.Request) {
		if !authorize(w, r) {
			return
		}
		d.disconnect()
		w.WriteHeader(http.StatusNoContent)
	})
	mux.HandleFunc("/control", func(w http.ResponseWriter, r *http.Request) {
		if !authorize(w, r) {
			return
		}
		var v command
		if !jsonBody(w, r, &v) {
			return
		}
		if err := d.control(v); err != nil {
			http.Error(w, err.Error(), http.StatusConflict)
			return
		}
		w.WriteHeader(http.StatusNoContent)
	})
	mux.HandleFunc("/exit", func(w http.ResponseWriter, r *http.Request) {
		if !authorize(w, r) {
			return
		}
		d.disconnect()
		w.WriteHeader(http.StatusNoContent)
		_ = http.NewResponseController(w).Flush()
		exit()
	})
	mux.HandleFunc("/snapshot", func(w http.ResponseWriter, r *http.Request) {
		f, _, _ := d.snapshot()
		if len(f) == 0 {
			http.Error(w, "no frame", http.StatusServiceUnavailable)
			return
		}
		w.Header().Set("Content-Type", "image/jpeg")
		w.Write(f)
	})
	mux.HandleFunc("/stream", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "multipart/x-mixed-replace; boundary=frame")
		t := time.NewTicker(25 * time.Millisecond)
		defer t.Stop()
		var lastSession, lastFrame uint64
		for {
			select {
			case <-r.Context().Done():
				return
			case <-t.C:
				f, session, frame := d.snapshot()
				if len(f) == 0 || (lastSession == session && lastFrame == frame) {
					continue
				}
				lastSession, lastFrame = session, frame
				ctl := http.NewResponseController(w)
				_ = ctl.SetWriteDeadline(time.Now().Add(2 * time.Second))
				if _, err := fmt.Fprintf(w, "--frame\r\nContent-Type: image/jpeg\r\nContent-Length: %d\r\n\r\n", len(f)); err != nil {
					return
				}
				if _, err := w.Write(f); err != nil {
					return
				}
				if _, err := w.Write([]byte("\r\n")); err != nil || ctl.Flush() != nil {
					return
				}
			}
		}
	})
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		// Reject foreign Host values (including DNS rebinding to loopback).
		if r.Host != localAddr {
			http.Error(w, "invalid host", http.StatusForbidden)
			return
		}
		w.Header().Set("Cache-Control", "no-store")
		w.Header().Set("X-Content-Type-Options", "nosniff")
		w.Header().Set("X-Frame-Options", "DENY")
		w.Header().Set("Referrer-Policy", "no-referrer")
		w.Header().Set("Content-Security-Policy", "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; img-src 'self'; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'")
		mux.ServeHTTP(w, r)
	})
}

func openBrowser(url string) {
	var cmd *exec.Cmd
	switch runtime.GOOS {
	case "windows":
		cmd = exec.Command("rundll32.exe", "url.dll,FileProtocolHandler", url)
	case "darwin":
		cmd = exec.Command("open", url)
	default:
		cmd = exec.Command("xdg-open", url)
	}
	if err := cmd.Start(); err != nil {
		log.Printf("Откройте в браузере %s (%v)", url, err)
		return
	}
	go func() {
		if err := cmd.Wait(); err != nil {
			log.Printf("Откройте в браузере %s (%v)", url, err)
		}
	}()
}

func main() {
	host := flag.String("host", "192.168.18.1", "car/simulator IPv4")
	source := flag.String("source", "", "local Wi-Fi IPv4")
	videoOnly := flag.Bool("video-only", false, "start with FPV-only mode selected")
	autoConnect := flag.Bool("connect", false, "connect immediately (default: connect in UI)")
	open := flag.Bool("open", true, "open default browser")
	port := flag.Int("port", 8080, "local HTTP port (0 selects a free port)")
	flag.Parse()

	listener, err := net.Listen("tcp4", fmt.Sprintf("127.0.0.1:%d", *port))
	if err != nil && *port == 8080 {
		log.Printf("Port 8080 unavailable: selecting a free loopback port")
		listener, err = net.Listen("tcp4", "127.0.0.1:0")
	}
	if err != nil {
		log.Fatal(err)
	}
	defer listener.Close()
	var secret [24]byte
	if _, err := rand.Read(secret[:]); err != nil {
		log.Fatal(err)
	}

	d := &desktop{config: connection{Host: *host, Source: *source, VideoOnly: *videoOnly}}
	defer d.disconnect()
	if *autoConnect {
		if err := d.connect(d.config); err != nil {
			log.Printf("Connection: %v", err)
		}
	}
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt)
	defer stop()
	localAddr := listener.Addr().String()
	url := "http://" + localAddr + "/"
	srv := &http.Server{
		Handler:           handler(d, localAddr, hex.EncodeToString(secret[:]), stop),
		ReadHeaderTimeout: 3 * time.Second,
		ReadTimeout:       5 * time.Second,
		IdleTimeout:       30 * time.Second,
	}
	go func() {
		<-ctx.Done()
		d.disconnect()
		_ = srv.Close()
	}()
	log.Printf("LHCar FPV Desktop: %s", url)
	log.Print("Close via Exit in the browser or Ctrl+C in this terminal")
	if *open {
		go openBrowser(url)
	}
	if err := srv.Serve(listener); err != nil && !errors.Is(err, http.ErrServerClosed) {
		log.Print(err)
	}
}
