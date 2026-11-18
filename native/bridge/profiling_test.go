package bridge

import (
	"fmt"
	"os"
	"path/filepath"
	"testing"
	"time"
)

func TestCPUProfileRetention(t *testing.T) {
	dir := t.TempDir()
	for i := 1; i <= 5; i++ {
		path := filepath.Join(dir, fmt.Sprintf("cpu-%06d.pb", i))
		if err := os.WriteFile(path, []byte("profile"), 0600); err != nil {
			t.Fatal(err)
		}
		at := time.Unix(int64(i), 0)
		if err := os.Chtimes(path, at, at); err != nil {
			t.Fatal(err)
		}
	}
	for _, name := range []string{"cpu-000000.pb", "cpu-active.tmp", "other.pb"} {
		if err := os.WriteFile(filepath.Join(dir, name), nil, 0600); err != nil {
			t.Fatal(err)
		}
	}
	if err := pruneCPUProfiles(dir); err != nil {
		t.Fatal(err)
	}
	for i := 1; i <= 5; i++ {
		_, err := os.Stat(filepath.Join(dir, fmt.Sprintf("cpu-%06d.pb", i)))
		if i <= 2 && !os.IsNotExist(err) || i > 2 && err != nil {
			t.Fatalf("profile %d: %v", i, err)
		}
	}
	next, err := nextProfileNumber(dir)
	if err != nil || next != 6 {
		t.Fatalf("next = %d, error = %v", next, err)
	}
	for _, name := range []string{"cpu-000000.pb", "cpu-active.tmp", "other.pb"} {
		if _, err := os.Stat(filepath.Join(dir, name)); err != nil {
			t.Fatalf("unrelated file removed: %s", name)
		}
	}
}
