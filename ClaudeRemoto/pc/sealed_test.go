package main

import (
	"bytes"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"
)

func TestSealedHandler(t *testing.T) {
	const token, host = "BIFQYDIOB4IBCEQT", "a.trycloudflare.com"
	calls := 0
	inner := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		calls++
		b, _ := io.ReadAll(r.Body)
		if r.Header.Get("Authorization") != "Bearer "+token {
			t.Error("falta la autorización")
		}
		reply(w, 201, r.Method+r.URL.String()+string(b))
	})
	h := newSealedHandler(inner, token, func() string { return host })
	box := func(tok, aad string, at time.Time) []byte {
		p, _ := json.Marshal(sealedRequest{at.UnixMilli(), "POST", "/x?id=1", "ñ"})
		return seal(newGCM(tok, "peticion"), p, []byte(aad))
	}
	post := func(b []byte) *httptest.ResponseRecorder {
		w := httptest.NewRecorder()
		h.ServeHTTP(w, httptest.NewRequest("POST", "/", bytes.NewReader(b)))
		return w
	}
	status := func(b []byte) int {
		w := post(b)
		if w.Code != 200 {
			return w.Code
		}
		p, err := open(newGCM(token, "respuesta"), w.Body.Bytes(), b[:12])
		if err != nil {
			t.Fatal(err)
		}
		var r struct{ Estado int }
		json.Unmarshal(p, &r)
		return r.Estado
	}
	now := time.Now()
	good := box(token, host, now)
	for _, c := range []struct {
		name string
		box  []byte
		want int
	}{
		{"válida", good, 201},
		{"repetida", good, 404},
		{"otra clave", box("AAAAAAAAAAAAAAAA", host, now), 404},
		{"otro túnel", box(token, "b.trycloudflare.com", now), 404},
		{"antigua", box(token, host, now.Add(-time.Hour)), 425},
		{"vacía", nil, 404},
	} {
		if got := status(c.box); got != c.want {
			t.Errorf("%s: %d, se esperaba %d", c.name, got, c.want)
		}
	}
	if calls != 1 {
		t.Errorf("la petición se ejecutó %d veces", calls)
	}
}
