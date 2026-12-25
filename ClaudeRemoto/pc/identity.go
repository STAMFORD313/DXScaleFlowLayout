package main

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/base32"
	"encoding/pem"
	"errors"
	"math/big"
	"os"
	"path/filepath"
	"strings"
	"time"
)

// identity es el certificado del PC y la clave que da acceso.
//
// El código que ve el usuario son 20 bytes: los 10 primeros del SHA-256 del
// certificado (para que el móvil sepa que habla con este PC) y 10 aleatorios
// (para que el PC sepa que habla con un móvil autorizado).
type identity struct {
	cert  tls.Certificate
	token string
	code  string
}

var b32 = base32.StdEncoding.WithPadding(base32.NoPadding)

func loadIdentity(reset bool) (*identity, error) {
	base, err := os.UserConfigDir()
	if err != nil {
		return nil, err
	}
	dir := filepath.Join(base, "ClaudeRemoto")
	file := filepath.Join(dir, "identidad.pem")
	data, err := os.ReadFile(file)
	if reset || errors.Is(err, os.ErrNotExist) {
		if data, err = newIdentity(); err != nil {
			return nil, err
		}
		if err = os.MkdirAll(dir, 0o700); err != nil {
			return nil, err
		}
		err = os.WriteFile(file, data, 0o600)
	}
	if err != nil {
		return nil, err
	}
	return parseIdentity(data)
}

func newIdentity() ([]byte, error) {
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		return nil, err
	}
	tpl := &x509.Certificate{
		SerialNumber: big.NewInt(time.Now().UnixNano()),
		Subject:      pkix.Name{CommonName: "ClaudeRemoto"},
		NotBefore:    time.Now().Add(-24 * time.Hour),
		NotAfter:     time.Now().AddDate(20, 0, 0),
		KeyUsage:     x509.KeyUsageDigitalSignature,
		ExtKeyUsage:  []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
	}
	der, err := x509.CreateCertificate(rand.Reader, tpl, tpl, &key.PublicKey, key)
	if err != nil {
		return nil, err
	}
	k, err := x509.MarshalECPrivateKey(key)
	if err != nil {
		return nil, err
	}
	token := make([]byte, 10)
	if _, err = rand.Read(token); err != nil {
		return nil, err
	}
	out := pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der})
	out = append(out, pem.EncodeToMemory(&pem.Block{Type: "EC PRIVATE KEY", Bytes: k})...)
	return append(out, pem.EncodeToMemory(&pem.Block{Type: "TOKEN", Bytes: token})...), nil
}

func parseIdentity(data []byte) (*identity, error) {
	cert, err := tls.X509KeyPair(data, data)
	if err != nil {
		return nil, err
	}
	for rest := data; ; {
		var b *pem.Block
		if b, rest = pem.Decode(rest); b == nil {
			return nil, errors.New("identidad.pem está dañado; usa -nuevo-codigo")
		}
		if b.Type == "TOKEN" && len(b.Bytes) == 10 {
			fp := sha256.Sum256(cert.Certificate[0])
			return &identity{
				cert:  cert,
				token: b32.EncodeToString(b.Bytes),
				code:  b32.EncodeToString(append(fp[:10:10], b.Bytes...)),
			}, nil
		}
	}
}

func groupCode(c string) string {
	var g []string
	for ; len(c) > 4; c = c[4:] {
		g = append(g, c[:4])
	}
	return strings.Join(append(g, c), "-")
}
