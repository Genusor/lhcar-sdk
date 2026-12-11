package main

import (
	"context"
	"crypto/rand"
	"embed"
	"encoding/hex"
	"encoding/json"
	"flag"
	"fmt"
	"github.com/Genusor/lhcar-sdk/core"
	"log"
	"net/http"
	"os"
	"os/signal"
	"time"
)

//go:embed index.html
var assets embed.FS

func main() {
	host := flag.String("host", "192.168.18.1", "car IP")
	source := flag.String("source", "", "local Wi-Fi IPv4")
	flag.Parse()
	c := core.New()
	if e := c.Start(*host, *source); e != nil {
		log.Fatal(e)
	}
	defer c.Stop()
	var secret [24]byte
	if _, e := rand.Read(secret[:]); e != nil {
		log.Fatal(e)
	}
	token := hex.EncodeToString(secret[:])
	mux := http.NewServeMux()
	mux.HandleFunc("/", func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/" {
			http.NotFound(w, r)
			return
		}
		http.SetCookie(w, &http.Cookie{Name: "lhcar", Value: token, Path: "/", SameSite: http.SameSiteStrictMode, HttpOnly: true})
		b, _ := assets.ReadFile("index.html")
		w.Header().Set("Content-Type", "text/html; charset=utf-8")
		w.Write(b)
	})
	mux.HandleFunc("/stats", func(w http.ResponseWriter, r *http.Request) {
		_, s := c.Snapshot()
		w.Header().Set("Content-Type", "application/json")
		json.NewEncoder(w).Encode(s)
	})
	mux.HandleFunc("/control", func(w http.ResponseWriter, r *http.Request) {
		cookie, e := r.Cookie("lhcar")
		if r.Method != "POST" || e != nil || cookie.Value != token || r.Header.Get("X-LHCar") != "1" {
			http.Error(w, "forbidden", 403)
			return
		}
		r.Body = http.MaxBytesReader(w, r.Body, 256)
		var v struct{ Action string }
		if json.NewDecoder(r.Body).Decode(&v) != nil {
			http.Error(w, "bad request", 400)
			return
		}
		switch v.Action {
		case "arm":
			c.Arm(true)
		case "stop":
			c.Arm(false)
		default:
			c.Drive(v.Action)
		}
		w.WriteHeader(204)
	})
	mux.HandleFunc("/snapshot", func(w http.ResponseWriter, r *http.Request) {
		f, _ := c.Snapshot()
		if len(f) == 0 {
			http.Error(w, "no frame", 503)
			return
		}
		w.Header().Set("Content-Type", "image/jpeg")
		w.Header().Set("Cache-Control", "no-store")
		w.Write(f)
	})
	mux.HandleFunc("/stream", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "multipart/x-mixed-replace; boundary=frame")
		w.Header().Set("Cache-Control", "no-store")
		t := time.NewTicker(25 * time.Millisecond)
		defer t.Stop()
		var last uint64
		for {
			select {
			case <-r.Context().Done():
				return
			case <-t.C:
				f, s := c.Snapshot()
				if s.Frames == last || len(f) == 0 {
					continue
				}
				last = s.Frames
				http.NewResponseController(w).SetWriteDeadline(time.Now().Add(2 * time.Second))
				if _, e := fmt.Fprintf(w, "--frame\r\nContent-Type: image/jpeg\r\nContent-Length: %d\r\n\r\n", len(f)); e != nil {
					return
				}
				if _, e := w.Write(f); e != nil {
					return
				}
				if _, e := w.Write([]byte("\r\n")); e != nil {
					return
				}
				if http.NewResponseController(w).Flush() != nil {
					return
				}
			}
		}
	})
	srv := &http.Server{Addr: "127.0.0.1:8080", Handler: mux, ReadHeaderTimeout: 3 * time.Second}
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt)
	defer stop()
	go func() { <-ctx.Done(); c.Arm(false); srv.Close() }()
	log.Print("http://127.0.0.1:8080")
	if e := srv.ListenAndServe(); e != http.ErrServerClosed {
		log.Print(e)
	}
}
