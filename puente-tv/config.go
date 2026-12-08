package main

import (
	"encoding/json"
	"log"
	"os"
	"path/filepath"
	"sync"
)

// Config se guarda en %APPDATA%\PuenteTV\config.json (Windows).
type Config struct {
	mu    sync.Mutex
	path  string
	IP    string `json:"ip"`
	Token string `json:"token"` // autorización que entrega el televisor al aceptar el aviso
	MAC   string `json:"mac"`   // para encender por red
	Name  string `json:"name"`
	Model string `json:"model"`
}

type ConfigData struct {
	IP, Token, MAC, Name, Model string
}

func configDir() string {
	base, err := os.UserConfigDir()
	if err != nil {
		base = "."
	}
	dir := filepath.Join(base, "PuenteTV")
	os.MkdirAll(dir, 0o700)
	return dir
}

func LoadConfig(dir string) *Config {
	c := &Config{path: filepath.Join(dir, "config.json")}
	if b, err := os.ReadFile(c.path); err == nil {
		if err := json.Unmarshal(b, c); err != nil {
			log.Printf("configuración ilegible, se empieza de cero: %v", err)
		}
	}
	return c
}

func (c *Config) Get() ConfigData {
	c.mu.Lock()
	defer c.mu.Unlock()
	return ConfigData{c.IP, c.Token, c.MAC, c.Name, c.Model}
}

func (c *Config) Save() {
	c.mu.Lock()
	b, _ := json.MarshalIndent(c, "", "  ")
	path := c.path
	c.mu.Unlock()
	tmp := path + ".tmp"
	if err := os.WriteFile(tmp, b, 0o600); err != nil {
		log.Printf("no se pudo guardar la configuración: %v", err)
		return
	}
	os.Rename(tmp, path)
}
