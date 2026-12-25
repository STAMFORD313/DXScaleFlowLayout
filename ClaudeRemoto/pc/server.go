//go:build windows

package main

import (
	"crypto/subtle"
	"encoding/json"
	"net/http"
	"strconv"
	"time"
)

const maxBody = 256 << 10

func newHandler(token string) http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /sesiones", func(w http.ResponseWriter, r *http.Request) {
		reply(w, 200, map[string]any{"sesiones": listSessions()})
	})
	// Espera larga: responde cuando la pantalla cambia respecto a "rev",
	// o a los 20 s con 204 si no hay novedades.
	mux.HandleFunc("GET /pantalla", func(w http.ResponseWriter, r *http.Request) {
		pid, ok := pidOf(w, r)
		if !ok {
			return
		}
		rev := r.URL.Query().Get("rev")
		for end := time.Now().Add(20 * time.Second); ; {
			res, err := askWorker(pid, request{Op: "read"})
			if err != nil {
				reply(w, 410, map[string]string{"error": err.Error()})
				return
			}
			if res.Rev != rev {
				reply(w, 200, res)
				return
			}
			if time.Now().After(end) {
				w.WriteHeader(204)
				return
			}
			select {
			case <-r.Context().Done():
				return
			case <-time.After(200 * time.Millisecond):
			}
		}
	})
	mux.HandleFunc("POST /entrada", func(w http.ResponseWriter, r *http.Request) {
		pid, ok := pidOf(w, r)
		if !ok {
			return
		}
		var in struct {
			Texto  string `json:"texto"`
			Tecla  string `json:"tecla"`
			Enviar bool   `json:"enviar"`
		}
		if json.NewDecoder(http.MaxBytesReader(w, r.Body, maxBody)).Decode(&in) != nil {
			reply(w, 400, map[string]string{"error": "petición no válida"})
			return
		}
		if _, err := askWorker(pid, request{Op: "write", Text: in.Texto, Key: in.Tecla, Submit: in.Enviar}); err != nil {
			reply(w, 409, map[string]string{"error": err.Error()})
			return
		}
		reply(w, 200, map[string]bool{"ok": true})
	})
	want := []byte("Bearer " + token)
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if subtle.ConstantTimeCompare([]byte(r.Header.Get("Authorization")), want) != 1 {
			reply(w, 401, map[string]string{"error": "código no válido"})
			return
		}
		mux.ServeHTTP(w, r)
	})
}

func pidOf(w http.ResponseWriter, r *http.Request) (uint32, bool) {
	n, err := strconv.ParseUint(r.URL.Query().Get("id"), 10, 32)
	if err != nil || n == 0 {
		reply(w, 400, map[string]string{"error": "falta la sesión"})
		return 0, false
	}
	// Solo se puede manejar un Claude Code, nunca un proceso cualquiera.
	if !isClaude(uint32(n)) {
		reply(w, 410, map[string]string{"error": errClosed.Error()})
		return 0, false
	}
	return uint32(n), true
}

func reply(w http.ResponseWriter, code int, v any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(code)
	json.NewEncoder(w).Encode(v)
}
