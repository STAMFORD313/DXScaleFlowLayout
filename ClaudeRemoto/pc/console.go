//go:build windows

package main

import (
	"bufio"
	"encoding/json"
	"errors"
	"fmt"
	"hash/fnv"
	"os"
	"strconv"
	"strings"
	"time"
	"unicode/utf16"
	"unsafe"

	"golang.org/x/sys/windows"
)

const (
	maxLines   = 400
	defaultCol = 7 // gris sobre negro
)

var (
	k32               = windows.NewLazySystemDLL("kernel32.dll")
	u32               = windows.NewLazySystemDLL("user32.dll")
	pAttachConsole    = k32.NewProc("AttachConsole")
	pFreeConsole      = k32.NewProc("FreeConsole")
	pSetCtrlHandler   = k32.NewProc("SetConsoleCtrlHandler")
	pReadOutput       = k32.NewProc("ReadConsoleOutputW")
	pWriteInput       = k32.NewProc("WriteConsoleInputW")
	pGetConsoleTitleW = k32.NewProc("GetConsoleTitleW")
	pMapVirtualKey    = u32.NewProc("MapVirtualKeyW")
)

// run es un tramo de texto con el mismo color: [texto, atributo].
type run struct {
	Text string
	Attr uint16
}

func (r run) MarshalJSON() ([]byte, error) { return json.Marshal([]any{r.Text, r.Attr}) }
func (r *run) UnmarshalJSON(b []byte) error {
	return json.Unmarshal(b, &[]any{&r.Text, &r.Attr})
}

type charInfo struct {
	Char uint16
	Attr uint16
}

type keyEvent struct {
	EventType uint16
	_         uint16
	Down      int32
	Repeat    uint16
	VK        uint16
	Scan      uint16
	Char      uint16
	Ctrl      uint32
}

func itoa(n uint32) string { return strconv.FormatUint(uint64(n), 10) }

// runWorker se une a la consola de pid y atiende órdenes por stdin/stdout.
func runWorker(pid uint32) {
	target, err := windows.OpenProcess(windows.SYNCHRONIZE, false, pid)
	if err != nil {
		os.Exit(1)
	}
	pFreeConsole.Call()
	if ok, _, _ := pAttachConsole.Call(uintptr(pid)); ok == 0 {
		os.Exit(1)
	}
	pSetCtrlHandler.Call(0, 1) // que un Ctrl+C del usuario no nos cierre
	in, err1 := openConsole("CONIN$")
	out, err2 := openConsole("CONOUT$")
	if err1 != nil || err2 != nil {
		os.Exit(1)
	}
	sc := bufio.NewScanner(os.Stdin)
	sc.Buffer(nil, 4*maxBody)
	enc := json.NewEncoder(os.Stdout)
	for sc.Scan() {
		// Si Claude terminó, la consola puede seguir abierta con el cmd
		// detrás: hay que parar para no escribir comandos ahí.
		if ev, _ := windows.WaitForSingleObject(target, 0); ev != uint32(windows.WAIT_TIMEOUT) {
			os.Exit(1)
		}
		var q request
		res := &response{}
		err := json.Unmarshal(sc.Bytes(), &q)
		if err == nil {
			switch q.Op {
			case "info":
				res.Title = title()
			case "read":
				res.Title = title()
				res.Lines, err = readScreen(out)
				h := fnv.New64a()
				fmt.Fprint(h, res.Title, res.Lines)
				res.Rev = strconv.FormatUint(h.Sum64(), 36)
			case "write":
				err = writeInput(in, q)
			default:
				err = errors.New("orden desconocida")
			}
		}
		if err != nil {
			res = &response{Error: err.Error()}
		}
		if enc.Encode(res) != nil {
			return
		}
	}
}

func openConsole(name string) (windows.Handle, error) {
	return windows.CreateFile(windows.StringToUTF16Ptr(name), windows.GENERIC_READ|windows.GENERIC_WRITE,
		windows.FILE_SHARE_READ|windows.FILE_SHARE_WRITE, nil, windows.OPEN_EXISTING, 0, 0)
}

func title() string {
	buf := make([]uint16, 512)
	pGetConsoleTitleW.Call(uintptr(unsafe.Pointer(&buf[0])), uintptr(len(buf)))
	return windows.UTF16ToString(buf)
}

func readScreen(out windows.Handle) ([][]run, error) {
	var info windows.ConsoleScreenBufferInfo
	if err := windows.GetConsoleScreenBufferInfo(out, &info); err != nil {
		return nil, err
	}
	width := int(info.Size.X)
	height := int(info.Window.Bottom-info.Window.Top) + 1
	// Parte del cursor y no de la ventana: en el PC pueden haber subido el scroll.
	end := min(int(info.CursorPosition.Y)+height, int(info.Size.Y))
	start := max(0, end-maxLines)
	var lines [][]run
	const step = 25
	for y := start; y < end; y += step {
		n := min(step, end-y)
		cells := make([]charInfo, width*n)
		rect := windows.SmallRect{Left: 0, Top: int16(y), Right: int16(width - 1), Bottom: int16(y + n - 1)}
		ok, _, err := pReadOutput.Call(uintptr(out), uintptr(unsafe.Pointer(&cells[0])),
			uintptr(uint32(n)<<16|uint32(width)), 0, uintptr(unsafe.Pointer(&rect)))
		if ok == 0 {
			return nil, err
		}
		for i := 0; i < n; i++ {
			lines = append(lines, toRuns(cells[i*width:(i+1)*width]))
		}
	}
	for len(lines) > 0 && len(lines[len(lines)-1]) == 0 {
		lines = lines[:len(lines)-1]
	}
	return lines, nil
}

func toRuns(cells []charInfo) []run {
	const trailing, reverse = 0x200, 0x4000
	runs := []run{}
	var text []uint16
	var cur uint16
	flush := func() {
		if len(text) > 0 {
			runs = append(runs, run{string(utf16.Decode(text)), cur})
			text = nil
		}
	}
	for _, c := range cells {
		if c.Attr&trailing != 0 { // segunda mitad de un carácter ancho
			continue
		}
		a := c.Attr & 0xff
		if c.Attr&reverse != 0 {
			a = a>>4 | a<<4&0xf0
		}
		if a != cur {
			flush()
			cur = a
		}
		if c.Char < ' ' {
			c.Char = ' '
		}
		text = append(text, c.Char)
	}
	flush()
	// Quita el relleno de la derecha.
	for len(runs) > 0 {
		r := &runs[len(runs)-1]
		if r.Attr>>4 != 0 {
			break
		}
		if r.Text = strings.TrimRight(r.Text, " "); r.Text != "" {
			break
		}
		runs = runs[:len(runs)-1]
	}
	return runs
}

const (
	leftCtrl = 0x8
	shift    = 0x10
	enhanced = 0x100
)

var keys = map[string]keyEvent{
	"enter":     {VK: 0x0D, Char: '\r'},
	"esc":       {VK: 0x1B, Char: 0x1B},
	"tab":       {VK: 0x09, Char: '\t'},
	"shift-tab": {VK: 0x09, Char: '\t', Ctrl: shift},
	"borrar":    {VK: 0x08, Char: 0x08},
	"arriba":    {VK: 0x26, Ctrl: enhanced},
	"abajo":     {VK: 0x28, Ctrl: enhanced},
	"izquierda": {VK: 0x25, Ctrl: enhanced},
	"derecha":   {VK: 0x27, Ctrl: enhanced},
	"repag":     {VK: 0x21, Ctrl: enhanced},
	"avpag":     {VK: 0x22, Ctrl: enhanced},
	"ctrl-c":    {VK: 'C', Char: 0x03, Ctrl: leftCtrl},
	"ctrl-o":    {VK: 'O', Char: 0x0F, Ctrl: leftCtrl},
	"salto":     {VK: 'J', Char: '\n', Ctrl: leftCtrl}, // nueva línea sin enviar
}

func writeInput(in windows.Handle, q request) error {
	if q.Key != "" {
		k, ok := keys[q.Key]
		if !ok {
			return errors.New("tecla desconocida")
		}
		return send(in, []keyEvent{k})
	}
	text := strings.ReplaceAll(q.Text, "\r\n", "\n")
	var evs []keyEvent
	for _, r := range text {
		switch {
		case r == '\n':
			evs = append(evs, keys["salto"])
		case r == '\t':
			evs = append(evs, keyEvent{Char: ' '})
		case r < ' ' || r >= 0x7f && r < 0xa0: // sin secuencias de control
		default:
			for _, u := range utf16.Encode([]rune{r}) {
				evs = append(evs, keyEvent{Char: u})
			}
		}
	}
	for len(evs) > 0 {
		n := min(len(evs), 128)
		if err := send(in, evs[:n]); err != nil {
			return err
		}
		evs = evs[n:]
	}
	if q.Submit {
		if text != "" {
			// Junto al texto, Claude lo tomaría como parte de un pegado.
			time.Sleep(250 * time.Millisecond)
		}
		return send(in, []keyEvent{keys["enter"]})
	}
	return nil
}

func send(in windows.Handle, evs []keyEvent) error {
	recs := make([]keyEvent, 0, len(evs)*2)
	for _, e := range evs {
		e.EventType, e.Repeat = 1, 1
		if e.VK != 0 {
			s, _, _ := pMapVirtualKey.Call(uintptr(e.VK), 0)
			e.Scan = uint16(s)
		}
		e.Down = 1
		recs = append(recs, e)
		e.Down = 0
		recs = append(recs, e)
	}
	for len(recs) > 0 {
		var n uint32
		ok, _, err := pWriteInput.Call(uintptr(in), uintptr(unsafe.Pointer(&recs[0])), uintptr(len(recs)), uintptr(unsafe.Pointer(&n)))
		if ok == 0 {
			return err
		}
		if n == 0 {
			return errors.New("la consola no acepta texto")
		}
		recs = recs[n:]
	}
	return nil
}
