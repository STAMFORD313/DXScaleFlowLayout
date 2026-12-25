//go:build windows

package main

import (
	"bufio"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"strings"
	"sync/atomic"
	"time"
	"unsafe"

	"golang.org/x/sys/windows"
)

// Versión y huella fijas: si la descarga no coincide, no se ejecuta.
const (
	cloudflaredVersion = "2026.12.2"
	cloudflaredSHA256  = "6957105acaf646bd45a85f651057bde93738a7124dc41d6324f8abfe530a7264"
	republishEvery     = 3 * time.Hour // ntfy guarda los mensajes 12 h
)

var tunnelURL = regexp.MustCompile(`https://([a-z0-9-]+\.trycloudflare\.com)`)

// tunnel hace accesible el PC desde internet mediante una conexión de salida,
// y publica (cifrada) su dirección, que cambia en cada arranque.
type tunnel struct {
	token     string
	exe       string // cloudflared elegido por el usuario, si lo hay
	directory string
	host      atomic.Value
}

func newTunnel(token, exe, directory string) *tunnel {
	t := &tunnel{token: token, exe: exe, directory: strings.TrimRight(directory, "/")}
	t.host.Store("")
	return t
}

func (t *tunnel) run(inner http.Handler) {
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		say("No se pudo preparar el acceso por internet: %v", err)
		return
	}
	srv := &http.Server{
		Handler:           newSealedHandler(inner, t.token, func() string { return t.host.Load().(string) }),
		ReadHeaderTimeout: 10 * time.Second,
	}
	go srv.Serve(ln)

	for wait := 5 * time.Second; ; wait = min(wait*2, 5*time.Minute) {
		began := time.Now()
		err := t.once(ln.Addr().String())
		t.host.Store("")
		if time.Since(began) > 10*time.Minute {
			wait = 5 * time.Second
		}
		say("Acceso por internet interrumpido (%v). Reintento en %v.", err, wait)
		time.Sleep(wait)
	}
}

func (t *tunnel) once(target string) error {
	exe, dir, err := t.cloudflared()
	if err != nil {
		return err
	}
	// Una configuración previa de cloudflared del usuario impediría el túnel rápido.
	cfg := filepath.Join(dir, "cloudflared-vacio.yml")
	if err := os.WriteFile(cfg, nil, 0o600); err != nil {
		return err
	}
	ctx, cancel := context.WithCancelCause(context.Background())
	defer cancel(nil)
	cmd := exec.CommandContext(ctx, exe, "tunnel", "--config", cfg, "--no-autoupdate", "--url", "http://"+target)
	cmd.SysProcAttr = &windows.SysProcAttr{CreationFlags: windows.CREATE_NO_WINDOW}
	logs, err := cmd.StderrPipe()
	if err != nil {
		return err
	}
	if err := cmd.Start(); err != nil {
		return err
	}
	dieWithUs(cmd.Process.Pid)
	starting := time.AfterFunc(time.Minute, func() { cancel(errors.New("el túnel no arrancó a tiempo")) })
	defer starting.Stop()

	last := ""
	sc := bufio.NewScanner(logs)
	for sc.Scan() {
		if strings.Contains(sc.Text(), " ERR ") {
			last = sc.Text()
		}
		m := tunnelURL.FindStringSubmatch(sc.Text())
		if m == nil || m[1] == "api.trycloudflare.com" || t.host.Load() != "" {
			continue
		}
		starting.Stop()
		t.host.Store(m[1])
		go t.watch(ctx, cancel, m[1])
	}
	io.Copy(io.Discard, logs)
	err = cmd.Wait()
	if c := context.Cause(ctx); c != nil {
		return c
	}
	if last != "" {
		return errors.New(last)
	}
	return fmt.Errorf("cloudflared terminó: %v", err)
}

// watch publica la dirección y comprueba cada minuto que el túnel sigue vivo
// (tras suspender el PC, por ejemplo, puede caducar).
func (t *tunnel) watch(ctx context.Context, cancel context.CancelCauseFunc, host string) {
	var published time.Time
	announced := false
	fails := 0
	for {
		if time.Since(published) > republishEvery {
			if err := t.publish(ctx, host); err == nil {
				published = time.Now()
				if !announced {
					announced = true
					say("Acceso por internet listo: la app funciona también con datos móviles.")
				}
			} else if fails == 0 && !announced {
				say("No se pudo publicar la dirección del túnel (%v). Sigo intentándolo.", err)
			}
		}
		select {
		case <-ctx.Done():
			return
		case <-time.After(time.Minute):
		}
		if status(ctx, "https://"+host+"/") == 404 {
			fails = 0
		} else if status(ctx, t.directory+"/v1/health") != 0 { // hay internet; falla el túnel
			if fails++; fails >= 3 {
				cancel(errors.New("el túnel dejó de responder"))
				return
			}
		}
	}
}

var web = &http.Client{Timeout: 20 * time.Second}

func status(ctx context.Context, url string) int {
	r, err := http.NewRequestWithContext(ctx, "GET", url, nil)
	if err != nil {
		return 0
	}
	res, err := web.Do(r)
	if err != nil {
		return 0
	}
	res.Body.Close()
	return res.StatusCode
}

func (t *tunnel) publish(ctx context.Context, host string) error {
	msg, _ := json.Marshal(map[string]any{"ts": time.Now().UnixMilli(), "host": host})
	body := hex.EncodeToString(seal(newGCM(t.token, "direccion"), msg, nil))
	r, err := http.NewRequestWithContext(ctx, "POST", t.directory+"/"+topic(t.token), strings.NewReader(body))
	if err != nil {
		return err
	}
	r.Header.Set("Firebase", "no")
	res, err := web.Do(r)
	if err != nil {
		return err
	}
	res.Body.Close()
	if res.StatusCode != 200 {
		return errors.New(res.Status)
	}
	return nil
}

// topic es el buzón de ntfy; sale del código, así que nadie más lo conoce.
func topic(token string) string {
	return "cr" + hex.EncodeToString(deriveKey(token, "buzon"))[:40]
}

func (t *tunnel) cloudflared() (exe, dir string, err error) {
	base, err := os.UserConfigDir()
	if err != nil {
		return "", "", err
	}
	dir = filepath.Join(base, "ClaudeRemoto")
	if t.exe != "" {
		return t.exe, dir, nil
	}
	exe = filepath.Join(dir, "cloudflared-"+cloudflaredVersion+".exe")
	if checksum(exe) == cloudflaredSHA256 {
		return exe, dir, nil
	}
	say("Descargando el túnel de Cloudflare (solo la primera vez)…")
	client := &http.Client{Timeout: 15 * time.Minute}
	res, err := client.Get("https://github.com/cloudflare/cloudflared/releases/download/" + cloudflaredVersion + "/cloudflared-windows-amd64.exe")
	if err != nil {
		return "", "", err
	}
	defer res.Body.Close()
	if res.StatusCode != 200 {
		return "", "", fmt.Errorf("descarga: %s", res.Status)
	}
	tmp := exe + ".parcial"
	defer os.Remove(tmp)
	f, err := os.Create(tmp)
	if err != nil {
		return "", "", err
	}
	_, err = io.Copy(f, res.Body)
	if e := f.Close(); err == nil {
		err = e
	}
	if err != nil {
		return "", "", err
	}
	if checksum(tmp) != cloudflaredSHA256 {
		return "", "", errors.New("la descarga de cloudflared no es la esperada")
	}
	return exe, dir, os.Rename(tmp, exe)
}

func checksum(file string) string {
	f, err := os.Open(file)
	if err != nil {
		return ""
	}
	defer f.Close()
	h := sha256.New()
	if _, err := io.Copy(h, f); err != nil {
		return ""
	}
	return hex.EncodeToString(h.Sum(nil))
}

var job windows.Handle

// dieWithUs hace que Windows cierre el túnel cuando se cierre este programa,
// aunque sea de golpe: no debe quedar nada expuesto.
func dieWithUs(pid int) {
	if job == 0 {
		j, err := windows.CreateJobObject(nil, nil)
		if err != nil {
			return
		}
		info := windows.JOBOBJECT_EXTENDED_LIMIT_INFORMATION{}
		info.BasicLimitInformation.LimitFlags = windows.JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE
		windows.SetInformationJobObject(j, windows.JobObjectExtendedLimitInformation, uintptr(unsafe.Pointer(&info)), uint32(unsafe.Sizeof(info)))
		job = j
	}
	if h, err := windows.OpenProcess(windows.PROCESS_SET_QUOTA|windows.PROCESS_TERMINATE, false, uint32(pid)); err == nil {
		windows.AssignProcessToJobObject(job, h)
		windows.CloseHandle(h)
	}
}

func say(f string, a ...any) {
	fmt.Printf(time.Now().Format("[15:04] ")+f+"\n", a...)
}
