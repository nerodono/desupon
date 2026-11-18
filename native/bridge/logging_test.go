package bridge

import (
	"context"
	"encoding/json"
	"fmt"
	stdlog "log"
	"log/slog"
	"os"
	"os/exec"
	"strings"
	"sync"
	"testing"

	corelog "github.com/metacubex/mihomo/log"
	"github.com/sirupsen/logrus"
)

type loggingFormatSpy struct{ calls int }

func (s *loggingFormatSpy) String() string {
	s.calls++
	return "secret"
}

func (s *loggingFormatSpy) LogValue() slog.Value {
	s.calls++
	return slog.StringValue("secret")
}

func loggingEngine(t *testing.T) *Engine {
	t.Helper()
	e := NewEngine(nil)
	t.Cleanup(func() { _ = e.Close(); SetPlatformLogLevel(-1) })
	if err := Setup(t.TempDir(), t.TempDir()); err != nil {
		t.Fatal(err)
	}
	if err := e.Start(directConfig, -1); err != nil {
		t.Fatal(err)
	}
	return e
}

func drainEntries(t *testing.T, e *Engine) []logEntry {
	t.Helper()
	var entries []logEntry
	if err := json.Unmarshal([]byte(e.DrainLogs()), &entries); err != nil {
		t.Fatal(err)
	}
	return entries
}

func TestLogsDefaultToOff(t *testing.T) {
	if os.Getenv("DESUPON_TEST_DEFAULT_LOGS") == "1" {
		if logThreshold.Load() != -1 || corelog.Level() != corelog.SILENT {
			t.Fatal("logging enabled by default")
		}
		spy := new(loggingFormatSpy)
		corelog.Errorln("%s", spy)
		corelog.SingLogger.Error(spy)
		if spy.calls != 0 {
			t.Fatal("disabled logger formatted values")
		}
		return
	}
	cmd := exec.Command(os.Args[0], "-test.run=^TestLogsDefaultToOff$")
	cmd.Env = append(os.Environ(), "DESUPON_TEST_DEFAULT_LOGS=1")
	if output, err := cmd.CombinedOutput(); err != nil {
		t.Fatalf("default: %v\n%s", err, output)
	}
}

func TestRuntimeLogLevelsAndRedaction(t *testing.T) {
	e := loggingEngine(t)
	for _, tc := range []struct {
		level int32
		want  int
	}{{-1, 0}, {2, 1}, {3, 2}, {5, 3}, {6, 4}} {
		SetPlatformLogLevel(tc.level)
		corelog.Debugln("debug password=%s", "hidden-password")
		corelog.Infoln("info token=%s", "hidden-token")
		corelog.Warnln("warning uuid=%s", "11111111-2222-3333-4444-555555555555")
		corelog.Errorln("error https://username:secret@example.org")
		entries := drainEntries(t, e)
		if len(entries) != tc.want {
			t.Fatalf("level %d: got %v", tc.level, entries)
		}
		for _, entry := range entries {
			if entry.Level > tc.level || entry.AtMs <= 0 {
				t.Fatal(entry)
			}
			if strings.Contains(entry.Message, "hidden-") || strings.Contains(entry.Message, "11111111") || strings.Contains(entry.Message, "username:secret") {
				t.Fatalf("unmasked entry: %v", entry)
			}
		}
	}
	if e.DrainLogs() != "[]" {
		t.Fatal("drain retained logs")
	}
}

func TestDisabledLevelsDoNotFormatValues(t *testing.T) {
	_ = loggingEngine(t)
	SetPlatformLogLevel(2)
	spy := new(loggingFormatSpy)
	corelog.Debugln("%s", spy)
	corelog.Infoln("%s", spy)
	corelog.Warnln("%s", spy)
	corelog.SingLogger.Debug(spy)
	corelog.SingLogger.InfoContext(context.Background(), spy)
	corelog.SingLogger.Warn(spy)
	corelog.SingInfoToDebugLogger.Info(spy)
	SetPlatformLogLevel(-1)
	corelog.Errorln("%s", spy)
	corelog.SingLogger.ErrorContext(context.Background(), spy)
	if spy.calls != 0 {
		t.Fatalf("disabled levels formatted %d values", spy.calls)
	}
}

func TestSingLoggerKeepsLiteralPercentSigns(t *testing.T) {
	e := loggingEngine(t)
	SetPlatformLogLevel(5)
	corelog.SingLogger.Info("progress 50% ready")
	entry := drainEntries(t, e)
	if len(entry) != 1 || entry[0].Message != "progress 50% ready" {
		t.Fatal(entry)
	}
}

func TestLogLevelSurvivesReloadAndDNSUpdate(t *testing.T) {
	e := loggingEngine(t)
	for _, level := range []int32{6, -1, 3} {
		SetPlatformLogLevel(level)
		config := strings.Replace(directConfig, `"mode":"rule"`, `"mode":"rule","log-level":"info"`, 1)
		if err := e.Start(config, -1); err != nil {
			t.Fatal(err)
		}
		if corelog.Level() != platformLogLevel() {
			t.Fatal("reload replaced selected log level")
		}
		if err := e.UpdateDNS("192.0.2.1"); err != nil {
			t.Fatal(err)
		}
		if corelog.Level() != platformLogLevel() {
			t.Fatal("DNS update replaced selected log level")
		}
	}
}

func TestLogBufferBoundedAndClearedOnDisable(t *testing.T) {
	e := loggingEngine(t)
	SetPlatformLogLevel(6)
	for i := 0; i < logCapacity+3; i++ {
		e.WriteMessage(6, fmt.Sprint(i))
	}
	entries := drainEntries(t, e)
	if len(entries) != logCapacity || entries[0].Message != "3" || entries[len(entries)-1].Message != fmt.Sprint(logCapacity+2) {
		t.Fatal("ring did not retain newest entries in order")
	}
	e.WriteMessage(2, strings.Repeat("hello ", logMessageBytes))
	if got := drainEntries(t, e)[0].Message; len(got) > logMessageBytes+3 {
		t.Fatal("message unbounded")
	}
	e.WriteMessage(2, "pending")
	SetPlatformLogLevel(-1)
	if e.DrainLogs() != "[]" {
		t.Fatal("disabled buffer not cleared")
	}
}

func TestLogDeliveryStopsWithEngine(t *testing.T) {
	e := loggingEngine(t)
	SetPlatformLogLevel(3)
	_ = e.Stop()
	_ = e.DrainLogs()
	corelog.Warnln("after stop")
	if e.DrainLogs() != "[]" {
		t.Fatal("stopped engine received logs")
	}
}

func TestConcurrentLoggingAndLevelChanges(t *testing.T) {
	e := loggingEngine(t)
	var workers sync.WaitGroup
	for i := 0; i < 3; i++ {
		workers.Add(1)
		go func() {
			defer workers.Done()
			for j := 0; j < 100; j++ {
				corelog.Warnln("message %d", j)
				_ = e.DrainLogs()
			}
		}()
	}
	for i := 0; i < 100; i++ {
		SetPlatformLogLevel(int32(i%8) - 1)
	}
	workers.Wait()
	SetPlatformLogLevel(-1)
	if e.DrainLogs() != "[]" {
		t.Fatal("disabled buffer not empty")
	}
}

func TestDependencyLogsAreDiscardedBeforeFormatting(t *testing.T) {
	spy := new(loggingFormatSpy)
	stdlog.Printf("%s", spy)
	logrus.Debugf("%s", spy)
	logrus.Infof("%s", spy)
	logrus.Warnf("%s", spy)
	logrus.Errorf("%s", spy)
	slog.Log(context.Background(), slog.LevelError+100, "secret", "value", spy)
	if spy.calls != 0 {
		t.Fatalf("dependency logging formatted %d values", spy.calls)
	}
}

func TestDisabledCoreFatalStillExits(t *testing.T) {
	if os.Getenv("DESUPON_TEST_FATAL") == "1" {
		corelog.Fatalln("secret fatal message")
		return
	}
	cmd := exec.Command(os.Args[0], "-test.run=^TestDisabledCoreFatalStillExits$")
	cmd.Env = append(os.Environ(), "DESUPON_TEST_FATAL=1")
	output, err := cmd.CombinedOutput()
	exit, ok := err.(*exec.ExitError)
	if !ok || exit.ExitCode() != 1 {
		t.Fatalf("fatal logger did not exit with status 1: %v", err)
	}
	if len(output) != 0 {
		t.Fatalf("fatal logger emitted output: %s", output)
	}
}
