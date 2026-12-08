package main

import (
	"embed"
	"encoding/json"
	"flag"
	"fmt"
	"io"
	"io/fs"
	"log"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"

	"github.com/gorilla/websocket"
	qrcode "github.com/skip2/go-qrcode"
)

//go:embed web
var webFiles embed.FS

const version = "1.0.0"

// Puertos que se intentan en orden; 8080 es el habitual.
var ports = []int{8080, 8090, 8091, 8092, 8093}

func main() {
	background := flag.Bool("segundo-plano", false, "no abrir el navegador al iniciar (arranque con Windows)")
	flag.Parse()

	dir := configDir()
	if f, err := os.OpenFile(filepath.Join(dir, "registro.txt"), os.O_CREATE|os.O_WRONLY|os.O_TRUNC, 0o600); err == nil {
		log.SetOutput(io.MultiWriter(f, os.Stderr))
	}
	log.Printf("Puente TV %s", version)

	// Si ya hay un puente funcionando, solo se abre su página.
	for _, p := range ports {
		if alreadyRunning(p) {
			if !*background {
				openBrowser(fmt.Sprintf("http://localhost:%d/pc", p))
			}
			return
		}
	}

	var ln net.Listener
	var port int
	var err error
	for _, p := range ports {
		if ln, err = net.Listen("tcp4", fmt.Sprintf(":%d", p)); err == nil {
			port = p
			break
		}
	}
	if ln == nil {
		log.Fatalf("no hay puerto libre: %v", err)
	}

	cfg := LoadConfig(dir)
	tv := NewTV(cfg)
	srv := &Server{tv: tv, port: port, clients: map[*client]bool{}}
	tv.OnChange = func(s TVState) { srv.broadcast(map[string]any{"t": "state", "tv": s}) }
	tv.OnApps = func(a []App) { srv.broadcast(map[string]any{"t": "apps", "list": a}) }
	go tv.Run()

	log.Printf("escuchando en http://%s:%d", lanIP(), port)
	if !*background {
		go func() {
			time.Sleep(400 * time.Millisecond)
			openBrowser(fmt.Sprintf("http://localhost:%d/pc", port))
		}()
	}
	log.Fatal(http.Serve(ln, srv.routes()))
}

func alreadyRunning(port int) bool {
	c := http.Client{Timeout: 700 * time.Millisecond}
	resp, err := c.Get(fmt.Sprintf("http://127.0.0.1:%d/api/ping", port))
	if err != nil {
		return false
	}
	defer resp.Body.Close()
	b, _ := io.ReadAll(io.LimitReader(resp.Body, 64))
	return strings.HasPrefix(string(b), "puente-tv")
}

type Server struct {
	tv   *TV
	port int

	mu      sync.Mutex
	clients map[*client]bool

	scanMu sync.Mutex
}

type client struct {
	conn *websocket.Conn
	mu   sync.Mutex
}

func (c *client) send(v any) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.conn.SetWriteDeadline(time.Now().Add(3 * time.Second))
	c.conn.WriteJSON(v)
}

func (s *Server) broadcast(v any) {
	s.mu.Lock()
	list := make([]*client, 0, len(s.clients))
	for c := range s.clients {
		list = append(list, c)
	}
	s.mu.Unlock()
	for _, c := range list {
		c.send(v)
	}
}

func (s *Server) phoneURL() string { return fmt.Sprintf("http://%s:%d/", lanIP(), s.port) }

func isLocal(r *http.Request) bool {
	host, _, _ := net.SplitHostPort(r.RemoteAddr)
	ip := net.ParseIP(host)
	return ip != nil && ip.IsLoopback()
}

func writeJSON(w http.ResponseWriter, v any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.Header().Set("Cache-Control", "no-store")
	json.NewEncoder(w).Encode(v)
}

func (s *Server) routes() http.Handler {
	sub, _ := fs.Sub(webFiles, "web")
	static := http.FileServer(http.FS(sub))
	mux := http.NewServeMux()

	page := func(name string) http.HandlerFunc {
		return func(w http.ResponseWriter, r *http.Request) {
			b, err := fs.ReadFile(sub, name)
			if err != nil {
				http.Error(w, "no encontrado", 404)
				return
			}
			w.Header().Set("Content-Type", "text/html; charset=utf-8")
			w.Header().Set("Cache-Control", "no-store")
			w.Write(b)
		}
	}
	mux.HandleFunc("GET /{$}", page("remote.html"))
	mux.HandleFunc("GET /pc", page("pc.html"))
	mux.Handle("GET /icon.png", static)
	mux.Handle("GET /manifest.webmanifest", static)

	mux.HandleFunc("GET /api/ping", func(w http.ResponseWriter, r *http.Request) { io.WriteString(w, "puente-tv "+version) })

	mux.HandleFunc("GET /api/status", func(w http.ResponseWriter, r *http.Request) {
		writeJSON(w, map[string]any{
			"tv": s.tv.State(), "url": s.phoneURL(), "version": version,
			"autostart": autostartEnabled(), "autostartSupported": autostartSupported(),
		})
	})

	mux.HandleFunc("GET /qr.png", func(w http.ResponseWriter, r *http.Request) {
		png, err := qrcode.Encode(s.phoneURL(), qrcode.Medium, 640)
		if err != nil {
			http.Error(w, err.Error(), 500)
			return
		}
		w.Header().Set("Content-Type", "image/png")
		w.Header().Set("Cache-Control", "no-store")
		w.Write(png)
	})

	mux.HandleFunc("POST /api/scan", func(w http.ResponseWriter, r *http.Request) {
		s.scanMu.Lock()
		defer s.scanMu.Unlock()
		found := Scan()
		if found == nil {
			found = []Found{}
		}
		writeJSON(w, map[string]any{"found": found})
	})

	mux.HandleFunc("POST /api/select", func(w http.ResponseWriter, r *http.Request) {
		var body struct {
			IP string `json:"ip"`
		}
		json.NewDecoder(io.LimitReader(r.Body, 1024)).Decode(&body)
		ip := net.ParseIP(strings.TrimSpace(body.IP))
		if ip == nil || ip.To4() == nil || !ip.IsPrivate() {
			http.Error(w, "Dirección no válida: debe ser una IP de tu red local, por ejemplo 192.168.1.40", 400)
			return
		}
		s.tv.Select(ip.String())
		writeJSON(w, map[string]any{"ok": true})
	})

	// Solo desde el propio PC.
	mux.HandleFunc("POST /api/autostart", func(w http.ResponseWriter, r *http.Request) {
		if !isLocal(r) {
			http.Error(w, "solo desde el PC", 403)
			return
		}
		var body struct {
			On bool `json:"on"`
		}
		json.NewDecoder(io.LimitReader(r.Body, 256)).Decode(&body)
		if err := setAutostart(body.On); err != nil {
			http.Error(w, err.Error(), 500)
			return
		}
		writeJSON(w, map[string]any{"ok": true, "autostart": autostartEnabled()})
	})
	mux.HandleFunc("POST /api/quit", func(w http.ResponseWriter, r *http.Request) {
		if !isLocal(r) {
			http.Error(w, "solo desde el PC", 403)
			return
		}
		writeJSON(w, map[string]any{"ok": true})
		go func() { time.Sleep(300 * time.Millisecond); os.Exit(0) }()
	})

	mux.HandleFunc("GET /ws", s.handleWS)
	return mux
}

var upgrader = websocket.Upgrader{
	// Evita que una página web cualquiera abierta en el PC controle el televisor.
	CheckOrigin: func(r *http.Request) bool {
		o := r.Header.Get("Origin")
		return o == "" || strings.TrimPrefix(strings.TrimPrefix(o, "http://"), "https://") == r.Host
	},
}

func (s *Server) handleWS(w http.ResponseWriter, r *http.Request) {
	conn, err := upgrader.Upgrade(w, r, nil)
	if err != nil {
		return
	}
	c := &client{conn: conn}
	s.mu.Lock()
	s.clients[c] = true
	s.mu.Unlock()
	defer func() {
		s.mu.Lock()
		delete(s.clients, c)
		s.mu.Unlock()
		conn.Close()
	}()

	c.send(map[string]any{"t": "state", "tv": s.tv.State()})
	c.send(map[string]any{"t": "apps", "list": s.tv.Apps()})

	conn.SetReadLimit(64 * 1024)
	for {
		var m struct {
			T  string `json:"t"`
			K  string `json:"k"`
			S  string `json:"s"`
			ID string `json:"id"`
		}
		if err := conn.ReadJSON(&m); err != nil {
			return
		}
		var info string
		var err error
		switch m.T {
		case "key":
			if !strings.HasPrefix(m.K, "KEY_") || len(m.K) > 32 {
				continue
			}
			err = s.tv.Key(m.K)
		case "text":
			if m.S == "" || len(m.S) > 2000 {
				continue
			}
			err = s.tv.Text(m.S)
		case "power":
			info, err = s.tv.Power()
		case "app":
			err = s.tv.LaunchApp(m.ID)
		case "apps":
			go s.tv.RefreshApps()
		}
		if err != nil {
			msg := err.Error()
			if err == errNotConnected {
				msg = "El televisor no está conectado"
			}
			c.send(map[string]any{"t": "err", "msg": msg})
		} else if info != "" {
			c.send(map[string]any{"t": "info", "msg": info})
		}
	}
}
