package main

import (
	"crypto/tls"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"net"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"time"

	"github.com/gorilla/websocket"
)

// Nombre con el que el puente aparece en el aviso "Permitir" del televisor.
const clientName = "Control Remoto iPhone"

// Estados de la conexión con el televisor.
const (
	LinkUnconfigured = "unconfigured" // aún no se eligió televisor
	LinkOffline      = "offline"      // no responde en la red (apagado o sin Wi-Fi)
	LinkConnecting   = "connecting"
	LinkWaiting      = "waiting" // esperando que acepten el aviso en el televisor
	LinkConnected    = "connected"
	LinkDenied       = "denied" // el televisor rechazó la conexión
)

type App struct {
	ID   string `json:"id"`
	Name string `json:"name"`
	Type int    `json:"type,omitempty"`
}

type TVState struct {
	IP     string `json:"ip"`
	Name   string `json:"name"`
	Model  string `json:"model"`
	Link   string `json:"link"`
	Power  string `json:"power"` // on, standby, off, unknown
	IME    bool   `json:"ime"`   // el televisor muestra su teclado
	CanWOL bool   `json:"canWol"`
}

// Información que publica el televisor en http://IP:8001/api/v2/
type apiInfo struct {
	Device struct {
		Name             string `json:"name"`
		ModelName        string `json:"modelName"`
		WifiMac          string `json:"wifiMac"`
		PowerState       string `json:"PowerState"`
		TokenAuthSupport string `json:"TokenAuthSupport"`
		NetworkType      string `json:"networkType"`
		Type             string `json:"type"`
	} `json:"device"`
	Name string `json:"name"`
}

var infoClient = &http.Client{Timeout: 1500 * time.Millisecond}

func fetchInfo(ip string) (*apiInfo, error) {
	resp, err := infoClient.Get("http://" + ip + ":8001/api/v2/")
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode != 200 {
		return nil, fmt.Errorf("respuesta %d", resp.StatusCode)
	}
	var info apiInfo
	if err := json.NewDecoder(resp.Body).Decode(&info); err != nil {
		return nil, err
	}
	if info.Device.ModelName == "" && info.Device.Name == "" && info.Name == "" {
		return nil, errors.New("no es un televisor Samsung")
	}
	return &info, nil
}

func displayName(info *apiInfo) string {
	n := info.Device.Name
	if n == "" {
		n = info.Name
	}
	return strings.TrimSpace(strings.ReplaceAll(n, "&quot;", "\""))
}

type TV struct {
	cfg *Config

	mu    sync.Mutex
	conn  *websocket.Conn
	state TVState
	apps  []App

	writeMu  sync.Mutex
	kick     chan struct{}
	appsWait chan []App

	OnChange func(TVState)
	OnApps   func([]App)
}

func NewTV(cfg *Config) *TV {
	t := &TV{cfg: cfg, kick: make(chan struct{}, 1)}
	t.state = TVState{IP: cfg.IP, Name: cfg.Name, Model: cfg.Model, Link: LinkUnconfigured, Power: "unknown"}
	t.state.CanWOL = cfg.MAC != ""
	return t
}

func (t *TV) State() TVState {
	t.mu.Lock()
	defer t.mu.Unlock()
	return t.state
}

func (t *TV) Apps() []App {
	t.mu.Lock()
	defer t.mu.Unlock()
	return append([]App{}, t.apps...)
}

func (t *TV) update(f func(s *TVState)) {
	t.mu.Lock()
	before := t.state
	f(&t.state)
	after := t.state
	t.mu.Unlock()
	if before != after && t.OnChange != nil {
		t.OnChange(after)
	}
}

// Select cambia de televisor (o lo configura por primera vez).
func (t *TV) Select(ip string) {
	t.cfg.mu.Lock()
	if t.cfg.IP != ip {
		t.cfg.IP = ip
		t.cfg.Token = ""
		t.cfg.MAC = ""
		t.cfg.Name = ""
		t.cfg.Model = ""
	}
	t.cfg.mu.Unlock()
	t.cfg.Save()
	t.closeConn()
	t.update(func(s *TVState) {
		*s = TVState{IP: ip, Link: LinkConnecting, Power: "unknown"}
	})
	t.Kick()
}

func (t *TV) Kick() {
	select {
	case t.kick <- struct{}{}:
	default:
	}
}

func (t *TV) waitKick(d time.Duration) {
	select {
	case <-t.kick:
	case <-time.After(d):
	}
}

func (t *TV) closeConn() {
	t.mu.Lock()
	c := t.conn
	t.conn = nil
	t.mu.Unlock()
	if c != nil {
		c.Close()
	}
}

// Run mantiene la conexión con el televisor y la restablece cuando se pierde.
func (t *TV) Run() {
	go t.pollPower()
	for {
		ip := t.cfg.Get().IP
		if ip == "" {
			t.update(func(s *TVState) { s.Link = LinkUnconfigured })
			t.waitKick(5 * time.Second)
			continue
		}
		err := t.session(ip)
		if err != nil {
			log.Printf("televisor %s: %v", ip, err)
		}
		if t.State().Link == LinkDenied {
			t.waitKick(30 * time.Second)
		} else {
			t.waitKick(3 * time.Second)
		}
	}
}

// pollPower consulta cada pocos segundos si el televisor está encendido.
func (t *TV) pollPower() {
	for {
		ip := t.cfg.Get().IP
		if ip != "" {
			info, err := fetchInfo(ip)
			power := "off"
			if err == nil {
				power = strings.ToLower(info.Device.PowerState)
				if power == "" {
					power = "on"
				}
			}
			t.update(func(s *TVState) {
				if s.IP == ip {
					s.Power = power
				}
			})
			if power == "on" && t.State().Link == LinkOffline {
				t.Kick()
			}
		}
		time.Sleep(4 * time.Second)
	}
}

func (t *TV) session(ip string) error {
	info, err := fetchInfo(ip)
	if err != nil {
		t.update(func(s *TVState) { s.Link = LinkOffline; s.Power = "off" })
		return err
	}
	name, model := displayName(info), info.Device.ModelName
	t.cfg.mu.Lock()
	t.cfg.Name, t.cfg.Model = name, model
	if t.cfg.MAC == "" && info.Device.WifiMac != "" && !strings.EqualFold(info.Device.NetworkType, "wired") {
		t.cfg.MAC = info.Device.WifiMac
	}
	token := t.cfg.Token
	t.cfg.mu.Unlock()
	t.cfg.Save()

	secure := strings.EqualFold(info.Device.TokenAuthSupport, "true")
	q := url.Values{}
	q.Set("name", base64.StdEncoding.EncodeToString([]byte(clientName)))
	var endpoint string
	if secure {
		if token != "" {
			q.Set("token", token)
		}
		endpoint = "wss://" + ip + ":8002/api/v2/channels/samsung.remote.control?" + q.Encode()
	} else {
		endpoint = "ws://" + ip + ":8001/api/v2/channels/samsung.remote.control?" + q.Encode()
	}

	t.update(func(s *TVState) {
		s.Name, s.Model, s.Link, s.IME = name, model, LinkConnecting, false
		s.CanWOL = t.cfg.Get().MAC != ""
	})

	dialer := websocket.Dialer{
		HandshakeTimeout: 6 * time.Second,
		// El televisor usa un certificado propio, no firmado por una autoridad pública.
		TLSClientConfig: &tls.Config{InsecureSkipVerify: true},
	}
	conn, _, err := dialer.Dial(endpoint, nil)
	if err != nil {
		t.update(func(s *TVState) { s.Link = LinkOffline })
		return err
	}
	t.mu.Lock()
	t.conn = conn
	t.mu.Unlock()
	defer t.closeConn()

	t.update(func(s *TVState) { s.Link = LinkWaiting })
	conn.SetReadDeadline(time.Now().Add(90 * time.Second)) // tiempo para aceptar el aviso en el televisor

	stopPing := make(chan struct{})
	defer close(stopPing)
	go func() {
		tick := time.NewTicker(20 * time.Second)
		defer tick.Stop()
		for {
			select {
			case <-stopPing:
				return
			case <-tick.C:
				t.writeMu.Lock()
				err := conn.WriteControl(websocket.PingMessage, nil, time.Now().Add(5*time.Second))
				t.writeMu.Unlock()
				if err != nil {
					conn.Close()
					return
				}
			}
		}
	}()

	for {
		_, data, err := conn.ReadMessage()
		if err != nil {
			if t.State().Link != LinkDenied {
				t.update(func(s *TVState) { s.Link = LinkOffline })
			}
			return err
		}
		var msg struct {
			Event string          `json:"event"`
			Data  json.RawMessage `json:"data"`
		}
		if json.Unmarshal(data, &msg) != nil {
			continue
		}
		switch msg.Event {
		case "ms.channel.connect":
			var d struct {
				Token string `json:"token"`
			}
			json.Unmarshal(msg.Data, &d)
			if d.Token != "" {
				t.cfg.mu.Lock()
				t.cfg.Token = d.Token
				t.cfg.mu.Unlock()
				t.cfg.Save()
			}
			conn.SetReadDeadline(time.Time{})
			t.update(func(s *TVState) { s.Link = LinkConnected })
			go t.learnMAC(ip)
			go t.RefreshApps()
		case "ms.channel.unauthorized":
			t.update(func(s *TVState) { s.Link = LinkDenied })
			return errors.New("el televisor rechazó la conexión")
		case "ms.channel.timeOut":
			t.update(func(s *TVState) { s.Link = LinkOffline })
			return errors.New("no se aceptó el aviso en el televisor a tiempo")
		case "ms.remote.imeStart":
			t.update(func(s *TVState) { s.IME = true })
		case "ms.remote.imeEnd":
			t.update(func(s *TVState) { s.IME = false })
		case "ed.installedApp.get":
			var d struct {
				Data []struct {
					AppID   string `json:"appId"`
					Name    string `json:"name"`
					AppType int    `json:"app_type"`
				} `json:"data"`
			}
			if json.Unmarshal(msg.Data, &d) == nil {
				list := make([]App, 0, len(d.Data))
				for _, a := range d.Data {
					list = append(list, App{ID: a.AppID, Name: a.Name, Type: a.AppType})
				}
				t.mu.Lock()
				w := t.appsWait
				t.mu.Unlock()
				if w != nil {
					select {
					case w <- list:
					default:
					}
				}
			}
		}
	}
}

// learnMAC obtiene la dirección física real (cable o Wi-Fi) desde la tabla ARP del PC.
func (t *TV) learnMAC(ip string) {
	mac := arpLookup(ip)
	if mac == "" {
		return
	}
	t.cfg.mu.Lock()
	changed := t.cfg.MAC != mac
	t.cfg.MAC = mac
	t.cfg.mu.Unlock()
	if changed {
		t.cfg.Save()
	}
	t.update(func(s *TVState) { s.CanWOL = true })
}

var errNotConnected = errors.New("el televisor no está conectado")

func (t *TV) send(v any) error {
	t.mu.Lock()
	c := t.conn
	ok := t.state.Link == LinkConnected
	t.mu.Unlock()
	if c == nil || !ok {
		return errNotConnected
	}
	t.writeMu.Lock()
	defer t.writeMu.Unlock()
	c.SetWriteDeadline(time.Now().Add(3 * time.Second))
	return c.WriteJSON(v)
}

func remoteControl(params map[string]any) map[string]any {
	return map[string]any{"method": "ms.remote.control", "params": params}
}

// Key envía una tecla del control (por ejemplo KEY_VOLUP).
func (t *TV) Key(key string) error {
	return t.send(remoteControl(map[string]any{
		"Cmd": "Click", "DataOfCmd": key, "Option": "false", "TypeOfRemote": "SendRemoteKey",
	}))
}

// Text escribe en el campo de texto que el televisor tenga abierto.
func (t *TV) Text(s string) error {
	err := t.send(remoteControl(map[string]any{
		"Cmd": base64.StdEncoding.EncodeToString([]byte(s)), "DataOfCmd": "base64", "TypeOfRemote": "SendInputString",
	}))
	if err != nil {
		return err
	}
	return t.send(remoteControl(map[string]any{"TypeOfRemote": "SendInputEnd"}))
}

// Power apaga si está encendido; si no, lo enciende por red (Wake-on-LAN).
func (t *TV) Power() (string, error) {
	st := t.State()
	if st.Power == "on" && st.Link == LinkConnected {
		return "Apagando el televisor…", t.Key("KEY_POWER")
	}
	mac := t.cfg.Get().MAC
	if mac == "" {
		return "", errors.New("aún no conozco la dirección física del televisor: enciéndelo una vez con su control para que el puente la aprenda")
	}
	if err := wakeOnLAN(mac); err != nil {
		return "", err
	}
	if st.Link == LinkConnected { // en reposo con red activa
		t.Key("KEY_POWER")
	}
	go func() {
		for i := 0; i < 10; i++ {
			time.Sleep(2 * time.Second)
			t.Kick()
		}
	}()
	return "Encendiendo el televisor…", nil
}

// Aplicaciones conocidas: se usan solo si el televisor no entrega su lista,
// y cada una se verifica contra el televisor antes de mostrarla.
var knownApps = []App{
	{ID: "111299001912", Name: "YouTube"},
	{ID: "3201907018807", Name: "Netflix"},
	{ID: "3201910019365", Name: "Prime Video"},
	{ID: "3201901017640", Name: "Disney+"},
	{ID: "3201606009684", Name: "Spotify"},
	{ID: "3201807016597", Name: "Apple TV"},
}

func (t *TV) RefreshApps() {
	ch := make(chan []App, 1)
	t.mu.Lock()
	t.appsWait = ch
	t.mu.Unlock()
	list := []App{}
	if t.send(map[string]any{"method": "ms.channel.emit", "params": map[string]any{"event": "ed.installedApp.get", "to": "host"}}) == nil {
		select {
		case list = <-ch:
		case <-time.After(4 * time.Second):
		}
	}
	t.mu.Lock()
	t.appsWait = nil
	t.mu.Unlock()
	if len(list) == 0 {
		ip := t.cfg.Get().IP
		for _, a := range knownApps {
			resp, err := infoClient.Get("http://" + ip + ":8001/api/v2/applications/" + a.ID)
			if err == nil {
				resp.Body.Close()
				if resp.StatusCode == 200 {
					list = append(list, a)
				}
			}
		}
	}
	t.mu.Lock()
	t.apps = list
	t.mu.Unlock()
	if t.OnApps != nil {
		t.OnApps(list)
	}
}

func (t *TV) LaunchApp(id string) error {
	var appType int
	known := false
	for _, a := range t.Apps() {
		if a.ID == id {
			appType, known = a.Type, true
		}
	}
	if !known {
		return errors.New("aplicación desconocida")
	}
	if appType == 0 { // de la lista conocida: primero por la interfaz web del televisor
		ip := t.cfg.Get().IP
		resp, err := infoClient.Post("http://"+ip+":8001/api/v2/applications/"+id, "application/json", nil)
		if err == nil {
			resp.Body.Close()
			if resp.StatusCode/100 == 2 {
				return nil
			}
		}
	}
	action := "DEEP_LINK"
	if appType != 0 && appType != 2 {
		action = "NATIVE_LAUNCH"
	}
	return t.send(map[string]any{"method": "ms.channel.emit", "params": map[string]any{
		"event": "ed.apps.launch", "to": "host",
		"data": map[string]any{"appId": id, "action_type": action},
	}})
}

// ---------- Red ----------

func wakeOnLAN(mac string) error {
	hw, err := net.ParseMAC(mac)
	if err != nil || len(hw) != 6 {
		return fmt.Errorf("dirección física no válida: %s", mac)
	}
	packet := make([]byte, 0, 102)
	for i := 0; i < 6; i++ {
		packet = append(packet, 0xFF)
	}
	for i := 0; i < 16; i++ {
		packet = append(packet, hw...)
	}
	targets := []string{"255.255.255.255"}
	for _, n := range localNets() {
		b := make(net.IP, 4)
		for i := range b {
			b[i] = n.IP[i] | ^n.Mask[i]
		}
		targets = append(targets, b.String())
	}
	sent := 0
	for _, host := range targets {
		for _, port := range []string{"9", "7"} {
			c, err := net.Dial("udp4", net.JoinHostPort(host, port))
			if err != nil {
				continue
			}
			if _, err := c.Write(packet); err == nil {
				sent++
			}
			c.Close()
		}
	}
	if sent == 0 {
		return errors.New("no se pudo enviar la señal de encendido")
	}
	return nil
}

// localNets devuelve las redes IPv4 privadas del PC (Wi-Fi o cable).
func localNets() []*net.IPNet {
	var out []*net.IPNet
	ifaces, _ := net.Interfaces()
	for _, ifc := range ifaces {
		if ifc.Flags&net.FlagUp == 0 || ifc.Flags&net.FlagLoopback != 0 {
			continue
		}
		addrs, _ := ifc.Addrs()
		for _, a := range addrs {
			n, ok := a.(*net.IPNet)
			if !ok || n.IP.To4() == nil || !n.IP.IsPrivate() {
				continue
			}
			out = append(out, &net.IPNet{IP: n.IP.To4(), Mask: n.Mask[len(n.Mask)-4:]})
		}
	}
	return out
}

// lanIP es la dirección del PC en la red local (la de la ruta principal).
func lanIP() string {
	c, err := net.Dial("udp4", "192.0.2.1:9") // no envía datos; solo elige la interfaz
	if err == nil {
		defer c.Close()
		ip := c.LocalAddr().(*net.UDPAddr).IP
		if ip.IsPrivate() {
			return ip.String()
		}
	}
	for _, n := range localNets() {
		return n.IP.String()
	}
	return "127.0.0.1"
}

type Found struct {
	IP    string `json:"ip"`
	Name  string `json:"name"`
	Model string `json:"model"`
}

// Scan busca televisores Samsung en la red: por SSDP y probando el puerto 8001 en cada red local.
func Scan() []Found {
	candidates := make(chan string, 512)
	var wg sync.WaitGroup

	wg.Add(1)
	go func() {
		defer wg.Done()
		for _, ip := range ssdpSearch(2500 * time.Millisecond) {
			candidates <- ip
		}
	}()

	sem := make(chan struct{}, 96)
	nets := localNets()
	if len(nets) > 4 {
		nets = nets[:4]
	}
	for _, n := range nets {
		base := n.IP.Mask(net.CIDRMask(24, 32))
		for i := 1; i < 255; i++ {
			ip := net.IPv4(base[0], base[1], base[2], byte(i)).String()
			wg.Add(1)
			go func() {
				defer wg.Done()
				sem <- struct{}{}
				defer func() { <-sem }()
				c, err := net.DialTimeout("tcp", ip+":8001", 500*time.Millisecond)
				if err == nil {
					c.Close()
					candidates <- ip
				}
			}()
		}
	}
	go func() { wg.Wait(); close(candidates) }()

	seen := map[string]bool{}
	var mu sync.Mutex
	var out []Found
	var iwg sync.WaitGroup
	for ip := range candidates {
		if seen[ip] {
			continue
		}
		seen[ip] = true
		iwg.Add(1)
		go func(ip string) {
			defer iwg.Done()
			info, err := fetchInfo(ip)
			if err != nil {
				return
			}
			mu.Lock()
			out = append(out, Found{IP: ip, Name: displayName(info), Model: info.Device.ModelName})
			mu.Unlock()
		}(ip)
	}
	iwg.Wait()
	return out
}

func ssdpSearch(wait time.Duration) []string {
	conn, err := net.ListenUDP("udp4", &net.UDPAddr{})
	if err != nil {
		return nil
	}
	defer conn.Close()
	dst := &net.UDPAddr{IP: net.IPv4(239, 255, 255, 250), Port: 1900}
	for _, st := range []string{"urn:samsung.com:device:RemoteControlReceiver:1", "urn:dial-multiscreen-org:service:dial:1"} {
		msg := "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\nST: " + st + "\r\n\r\n"
		conn.WriteTo([]byte(msg), dst)
	}
	conn.SetReadDeadline(time.Now().Add(wait))
	var ips []string
	buf := make([]byte, 2048)
	for {
		_, addr, err := conn.ReadFromUDP(buf)
		if err != nil {
			break
		}
		ips = append(ips, addr.IP.String())
	}
	return ips
}
