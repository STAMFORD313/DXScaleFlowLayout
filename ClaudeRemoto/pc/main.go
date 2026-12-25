//go:build windows

// ClaudeRemoto: permite controlar desde el móvil una sesión de Claude Code
// que ya está abierta en una consola de Windows.
package main

import (
	"crypto/tls"
	"flag"
	"fmt"
	"log"
	"net"
	"net/http"
	"os"
	"strings"
	"time"

	qrcode "github.com/skip2/go-qrcode"
)

func main() {
	worker := flag.Uint("worker", 0, "uso interno")
	port := flag.Int("puerto", 8765, "puerto en el que escuchar")
	reset := flag.Bool("nuevo-codigo", false, "invalida el código anterior y crea uno nuevo")
	wifiOnly := flag.Bool("solo-wifi", false, "no permitir el acceso por internet")
	cfExe := flag.String("cloudflared", "", "usar este cloudflared.exe en vez de descargarlo")
	directory := flag.String("ntfy", "https://ntfy.sh", "servidor ntfy donde publicar la dirección del túnel")
	flag.Parse()
	if *worker != 0 {
		runWorker(uint32(*worker))
		return
	}

	id, err := loadIdentity(*reset)
	if err != nil {
		fail("No se pudo preparar la identidad: %v", err)
	}
	ln, err := net.Listen("tcp4", fmt.Sprintf(":%d", *port))
	if err != nil {
		fail("No se pudo abrir el puerto %d (¿ya está abierto ClaudeRemoto?): %v", *port, err)
	}

	hosts := localAddrs(*port)
	fmt.Println("ClaudeRemoto en marcha. Deja esta ventana abierta.")
	fmt.Println()
	if qr, err := qrcode.New("clauderemoto:"+strings.Join(hosts, ",")+"/"+id.code, qrcode.Low); err == nil {
		fmt.Println(qr.ToSmallString(false))
	}
	fmt.Println("Escanea el QR desde la app, o escribe estos datos a mano:")
	if len(hosts) > 0 {
		fmt.Println("  Dirección (opcional):", strings.Join(hosts, "  o  "))
	}
	fmt.Println("  Código:   ", groupCode(id.code))
	fmt.Println()
	fmt.Println("Quien tenga este código puede manejar tu Claude Code: no lo compartas.")
	fmt.Println("Si el Firewall de Windows pregunta, permite solo redes privadas.")
	fmt.Println()
	if s := listSessions(); len(s) == 0 {
		fmt.Println("Aviso: ahora mismo no encuentro ningún Claude Code abierto.")
	} else {
		for _, x := range s {
			fmt.Printf("Sesión encontrada: %s (pid %d)\n", x.Title, x.ID)
		}
	}

	handler := newHandler(id.token)
	if !*wifiOnly {
		go newTunnel(id.token, *cfExe, *directory).run(handler)
	}
	srv := &http.Server{
		Handler:           handler,
		ReadHeaderTimeout: 10 * time.Second,
		ReadTimeout:       20 * time.Second,
		IdleTimeout:       90 * time.Second,
		ErrorLog:          log.New(discard{}, "", 0),
		TLSConfig: &tls.Config{
			Certificates: []tls.Certificate{id.cert},
			MinVersion:   tls.VersionTLS12,
		},
	}
	fail("El servidor se detuvo: %v", srv.ServeTLS(ln, "", ""))
}

type discard struct{}

func (discard) Write(p []byte) (int, error) { return len(p), nil }

func fail(f string, a ...any) {
	fmt.Printf(f+"\n\nPulsa Intro para cerrar.\n", a...)
	fmt.Scanln()
	os.Exit(1)
}

// localAddrs devuelve las direcciones IPv4 privadas (y de Tailscale) del PC.
// La que usa la ruta por defecto va primero.
func localAddrs(port int) []string {
	first := ""
	if c, err := net.Dial("udp4", "192.0.2.1:9"); err == nil { // no envía nada
		first = c.LocalAddr().(*net.UDPAddr).IP.String()
		c.Close()
	}
	_, cgnat, _ := net.ParseCIDR("100.64.0.0/10")
	var out []string
	addrs, _ := net.InterfaceAddrs()
	for _, a := range addrs {
		n, ok := a.(*net.IPNet)
		if !ok || n.IP.To4() == nil || !(n.IP.IsPrivate() || cgnat.Contains(n.IP)) {
			continue
		}
		s := fmt.Sprintf("%s:%d", n.IP, port)
		if n.IP.String() == first {
			out = append([]string{s}, out...)
		} else {
			out = append(out, s)
		}
	}
	if len(out) > 5 {
		out = out[:5]
	}
	return out
}
