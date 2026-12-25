package main

import (
	"bytes"
	"crypto/aes"
	"crypto/cipher"
	"crypto/rand"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"strings"
	"sync"
	"time"
)

// Por internet, el tráfico pasa por terceros (Cloudflare y ntfy). Todo va
// cifrado con claves derivadas del código, que solo conocen el PC y el móvil.

const maxBody = 256 << 10

func deriveKey(token, purpose string) []byte {
	k := sha256.Sum256([]byte("clauderemoto/1/" + purpose + "/" + token))
	return k[:]
}

func newGCM(token, purpose string) cipher.AEAD {
	b, err := aes.NewCipher(deriveKey(token, purpose))
	if err != nil {
		panic(err)
	}
	g, err := cipher.NewGCM(b)
	if err != nil {
		panic(err)
	}
	return g
}

// seal devuelve nonce + texto cifrado. aad no se envía, pero debe coincidir.
func seal(g cipher.AEAD, plain, aad []byte) []byte {
	n := make([]byte, g.NonceSize(), g.NonceSize()+len(plain)+g.Overhead())
	if _, err := rand.Read(n); err != nil {
		panic(err)
	}
	return g.Seal(n, n, plain, aad)
}

func open(g cipher.AEAD, box, aad []byte) ([]byte, error) {
	if len(box) < g.NonceSize() {
		return nil, errors.New("mensaje incompleto")
	}
	return g.Open(nil, box[:g.NonceSize()], box[g.NonceSize():], aad)
}

const clockWindow = 10 * time.Minute

// sealedHandler recibe peticiones cifradas del túnel y las pasa a inner.
// A cualquier otra cosa responde 404 sin dar pistas.
type sealedHandler struct {
	inner    http.Handler
	token    string
	req, res cipher.AEAD
	host     func() string // dirección actual del túnel

	mu   sync.Mutex
	seen map[string]time.Time
}

func newSealedHandler(inner http.Handler, token string, host func() string) *sealedHandler {
	return &sealedHandler{inner: inner, token: token, host: host,
		req: newGCM(token, "peticion"), res: newGCM(token, "respuesta"), seen: map[string]time.Time{}}
}

type sealedRequest struct {
	Time   int64  `json:"ts"`
	Method string `json:"metodo"`
	Path   string `json:"ruta"`
	Body   string `json:"cuerpo"`
}

func (s *sealedHandler) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	box, err := io.ReadAll(http.MaxBytesReader(w, r.Body, 2*maxBody))
	if err != nil || r.Method != "POST" {
		w.WriteHeader(404)
		return
	}
	// Ligar la petición a la dirección del túnel impide repetirla en otro arranque.
	plain, err := open(s.req, box, []byte(s.host()))
	var q sealedRequest
	if err != nil || json.Unmarshal(plain, &q) != nil {
		w.WriteHeader(404)
		return
	}
	nonce := box[:s.req.NonceSize()]
	rec := &recorder{header: http.Header{}, status: 200}
	if skew := time.Since(time.UnixMilli(q.Time)); skew > clockWindow || skew < -clockWindow {
		reply(rec, 425, map[string]string{"error": "La hora del móvil y la del PC no coinciden. Ponlas en automático."})
	} else if !s.firstTime(string(nonce)) {
		w.WriteHeader(404)
		return
	} else if in, err := http.NewRequestWithContext(r.Context(), q.Method, "http://pc"+q.Path, strings.NewReader(q.Body)); err != nil {
		reply(rec, 400, map[string]string{"error": "petición no válida"})
	} else {
		in.Header.Set("Authorization", "Bearer "+s.token)
		s.inner.ServeHTTP(rec, in)
	}
	out, _ := json.Marshal(map[string]any{"estado": rec.status, "cuerpo": rec.body.String()})
	w.Header().Set("Content-Type", "application/octet-stream")
	w.Header().Set("Cache-Control", "no-store")
	w.Write(seal(s.res, out, nonce))
}

// firstTime impide que alguien repita una petición capturada.
func (s *sealedHandler) firstTime(nonce string) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	now := time.Now()
	if len(s.seen) > 1000 {
		for k, t := range s.seen {
			if now.Sub(t) > 2*clockWindow+time.Minute {
				delete(s.seen, k)
			}
		}
	}
	if _, ok := s.seen[nonce]; ok {
		return false
	}
	s.seen[nonce] = now
	return true
}

type recorder struct {
	header http.Header
	status int
	body   bytes.Buffer
}

func (r *recorder) Header() http.Header         { return r.header }
func (r *recorder) WriteHeader(code int)        { r.status = code }
func (r *recorder) Write(p []byte) (int, error) { return r.body.Write(p) }

func reply(w http.ResponseWriter, code int, v any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(code)
	json.NewEncoder(w).Encode(v)
}
