//go:build windows

package main

import (
	"bufio"
	"encoding/json"
	"errors"
	"io"
	"os"
	"os/exec"
	"strings"
	"sync"
	"time"
	"unsafe"

	"golang.org/x/sys/windows"
)

var errClosed = errors.New("esa sesión de Claude Code ya no está abierta")

type session struct {
	ID    uint32 `json:"id"`
	Title string `json:"titulo"`
}

type proc struct {
	parent uint32
	exe    string
}

// claudeProcs devuelve los procesos de Claude Code. Los que cuelgan de otro
// Claude (subprocesos) se omiten porque comparten su consola.
func claudeProcs() []uint32 {
	snap, err := windows.CreateToolhelp32Snapshot(windows.TH32CS_SNAPPROCESS, 0)
	if err != nil {
		return nil
	}
	defer windows.CloseHandle(snap)
	all := map[uint32]proc{}
	var order []uint32
	e := windows.ProcessEntry32{Size: uint32(unsafe.Sizeof(windows.ProcessEntry32{}))}
	for err = windows.Process32First(snap, &e); err == nil; err = windows.Process32Next(snap, &e) {
		all[e.ProcessID] = proc{e.ParentProcessID, strings.ToLower(windows.UTF16ToString(e.ExeFile[:]))}
		order = append(order, e.ProcessID)
	}
	match := map[uint32]bool{}
	for pid, p := range all {
		switch p.exe {
		case "claude.exe":
			match[pid] = true
		case "node.exe", "bun.exe": // instalación con npm
			match[pid] = strings.Contains(strings.ToLower(commandLine(pid)), "claude-code")
		}
	}
	var out []uint32
	for _, pid := range order {
		if !match[pid] {
			continue
		}
		nested := false
		for p, n := all[pid].parent, 0; p != 0 && n < 32; p, n = all[p].parent, n+1 {
			if match[p] {
				nested = true
				break
			}
		}
		if !nested {
			out = append(out, pid)
		}
	}
	return out
}

func isClaude(pid uint32) bool {
	for _, p := range claudeProcs() {
		if p == pid {
			return true
		}
	}
	return false
}

func commandLine(pid uint32) string {
	h, err := windows.OpenProcess(windows.PROCESS_QUERY_LIMITED_INFORMATION, false, pid)
	if err != nil {
		return ""
	}
	defer windows.CloseHandle(h)
	buf := make([]uint64, 8<<10) // 64 KiB alineados
	const processCommandLineInformation = 60
	if windows.NtQueryInformationProcess(h, processCommandLineInformation, unsafe.Pointer(&buf[0]), uint32(len(buf)*8), nil) != nil {
		return ""
	}
	return (*windows.NTUnicodeString)(unsafe.Pointer(&buf[0])).String()
}

// listSessions deja fuera lo que no tenga consola (p. ej. Claude Desktop).
func listSessions() []session {
	out := []session{}
	for _, pid := range claudeProcs() {
		res, err := askWorker(pid, request{Op: "info"})
		if err != nil {
			continue
		}
		t := strings.TrimSpace(res.Title)
		if t == "" {
			t = "Claude Code"
		}
		out = append(out, session{pid, t})
	}
	return out
}

// Un proceso solo puede estar unido a una consola a la vez, así que cada
// sesión se atiende desde un proceso auxiliar propio ("worker").

type request struct {
	Op     string `json:"op"`
	Text   string `json:"text,omitempty"`
	Key    string `json:"key,omitempty"`
	Submit bool   `json:"submit,omitempty"`
}

type response struct {
	Error string  `json:"error,omitempty"`
	Title string  `json:"titulo,omitempty"`
	Rev   string  `json:"rev,omitempty"`
	Lines [][]run `json:"lineas,omitempty"`
}

type worker struct {
	mu  sync.Mutex
	cmd *exec.Cmd
	in  io.WriteCloser
	out *bufio.Reader
}

var (
	workersMu sync.Mutex
	workers   = map[uint32]*worker{}
)

func getWorker(pid uint32) (*worker, error) {
	workersMu.Lock()
	defer workersMu.Unlock()
	if w := workers[pid]; w != nil {
		return w, nil
	}
	exe, err := os.Executable()
	if err != nil {
		return nil, err
	}
	cmd := exec.Command(exe, "-worker", itoa(pid))
	cmd.SysProcAttr = &windows.SysProcAttr{CreationFlags: windows.DETACHED_PROCESS}
	in, err := cmd.StdinPipe()
	if err != nil {
		return nil, err
	}
	out, err := cmd.StdoutPipe()
	if err != nil {
		return nil, err
	}
	if err := cmd.Start(); err != nil {
		return nil, err
	}
	w := &worker{cmd: cmd, in: in, out: bufio.NewReader(out)}
	workers[pid] = w
	return w, nil
}

func askWorker(pid uint32, q request) (*response, error) {
	w, err := getWorker(pid)
	if err != nil {
		return nil, err
	}
	w.mu.Lock()
	defer w.mu.Unlock()
	kill := time.AfterFunc(15*time.Second, func() { w.cmd.Process.Kill() })
	defer kill.Stop()
	res := &response{}
	err = json.NewEncoder(w.in).Encode(q)
	if err == nil {
		var line []byte
		if line, err = w.out.ReadBytes('\n'); err == nil {
			err = json.Unmarshal(line, res)
		}
	}
	if err != nil {
		workersMu.Lock()
		if workers[pid] == w {
			delete(workers, pid)
			w.in.Close()
			go func() { w.cmd.Process.Kill(); w.cmd.Wait() }()
		}
		workersMu.Unlock()
		return nil, errClosed
	}
	if res.Error != "" {
		return nil, errors.New(res.Error)
	}
	return res, nil
}
