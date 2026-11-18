package bridge

import (
	"encoding/json"
	"io"
	stdlog "log"
	"log/slog"
	"sync"
	"sync/atomic"
	"time"
	"unicode/utf8"

	corelog "github.com/metacubex/mihomo/log"
	"github.com/sirupsen/logrus"
)

const logCapacity = 512
const logMessageBytes = 4096

type logEntry struct {
	Level   int32  `json:"level"`
	Message string `json:"message"`
	AtMs    int64  `json:"atMs"`
}

type logBuffer struct {
	mu      sync.Mutex
	entries []logEntry
	head    int
}

var logEngine atomic.Pointer[Engine]
var logThreshold = func() *atomic.Int32 {
	value := new(atomic.Int32)
	value.Store(-1)
	return value
}()

func init() {
	// Dependencies do not participate in Mihomo's level setting or redaction.
	slog.SetDefault(slog.New(slog.DiscardHandler))
	stdlog.SetOutput(io.Discard)
	logrus.SetOutput(io.Discard)
	logrus.SetLevel(logrus.PanicLevel)
	corelog.SetLevel(corelog.SILENT)
	corelog.SetSink(func(event corelog.Event) {
		if engine := logEngine.Load(); engine != nil {
			level := int32(2)
			switch event.LogLevel {
			case corelog.WARNING:
				level = 3
			case corelog.INFO:
				level = 5
			case corelog.DEBUG:
				level = 6
			}
			engine.WriteMessage(level, event.Payload)
		}
	})
}

func platformLogLevel() corelog.LogLevel {
	switch value := logThreshold.Load(); {
	case value < 0:
		return corelog.SILENT
	case value <= 2:
		return corelog.ERROR
	case value <= 4:
		return corelog.WARNING
	case value == 5:
		return corelog.INFO
	default:
		return corelog.DEBUG
	}
}

// SetPlatformLogLevel applies the app's stable numeric levels immediately. -1 disables logging.
// The setting overrides generated configs, including subsequent reloads and DNS updates.
func SetPlatformLogLevel(level int32) {
	coreMu.Lock()
	defer coreMu.Unlock()
	logThreshold.Store(level)
	selected := platformLogLevel()
	corelog.SetLevel(selected)
	if activeEngine != nil {
		activeEngine.cfg.General.LogLevel = selected
		if level < 0 {
			activeEngine.logs.mu.Lock()
			activeEngine.logs.entries = nil
			activeEngine.logs.head = 0
			activeEngine.logs.mu.Unlock()
		}
	}
}

// WriteMessage keeps only masked, bounded messages in memory; it never writes a file or logcat.
func (e *Engine) WriteMessage(level int32, message string) {
	if threshold := logThreshold.Load(); threshold < 0 || level < 0 || level > threshold {
		return
	}
	message = maskSecrets(message)
	if len(message) > logMessageBytes {
		end := logMessageBytes
		for !utf8.RuneStart(message[end]) {
			end--
		}
		message = message[:end] + "…"
	}
	entry := logEntry{Level: level, Message: message, AtMs: time.Now().UnixMilli()}
	e.logs.mu.Lock()
	defer e.logs.mu.Unlock()
	// A concurrent switch to OFF must not leave a message behind.
	if threshold := logThreshold.Load(); threshold < 0 || level > threshold {
		return
	}
	if len(e.logs.entries) < logCapacity {
		e.logs.entries = append(e.logs.entries, entry)
	} else {
		e.logs.entries[e.logs.head] = entry
		e.logs.head = (e.logs.head + 1) % logCapacity
	}
}

// DrainLogs transfers the oldest-to-newest batch to Android and releases retained strings.
func (e *Engine) DrainLogs() string {
	e.logs.mu.Lock()
	if len(e.logs.entries) == 0 {
		e.logs.mu.Unlock()
		return "[]"
	}
	entries := append([]logEntry(nil), e.logs.entries[e.logs.head:]...)
	entries = append(entries, e.logs.entries[:e.logs.head]...)
	e.logs.entries = nil
	e.logs.head = 0
	e.logs.mu.Unlock()
	data, _ := json.Marshal(entries)
	return string(data)
}
