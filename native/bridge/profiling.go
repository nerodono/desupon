package bridge

import (
	"fmt"
	"os"
	"path/filepath"
	"runtime/pprof"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"
)

const retainedCPUProfiles = 3

var profiling struct {
	sync.Mutex
	directory string
}

// EnableProfiling records short, file-based CPU samples in profile builds only.
// It exposes no listener and never writes the runtime configuration to disk.
func EnableProfiling(basePath string) error {
	profiling.Lock()
	defer profiling.Unlock()
	directory := filepath.Join(basePath, "power_reports")
	if profiling.directory != "" {
		if profiling.directory != directory {
			return fmt.Errorf("CPU profiling is already configured")
		}
		return nil
	}
	if err := os.MkdirAll(directory, 0700); err != nil {
		return maskErr(err)
	}
	profiling.directory = directory
	go func() {
		ticker := time.NewTicker(time.Minute)
		defer ticker.Stop()
		for range ticker.C {
			coreMu.Lock()
			running := activeEngine != nil
			coreMu.Unlock()
			if running {
				// A failed optional diagnostic must never interrupt VPN traffic.
				_ = recordCPUProfile(directory)
			}
		}
	}()
	return nil
}

func recordCPUProfile(directory string) error {
	file, err := os.CreateTemp(directory, "cpu-*.tmp")
	if err != nil {
		return err
	}
	defer os.Remove(file.Name())
	if err := pprof.StartCPUProfile(file); err != nil {
		_ = file.Close()
		return err
	}
	time.Sleep(10 * time.Second)
	pprof.StopCPUProfile()
	if err := file.Close(); err != nil {
		return err
	}
	next, err := nextProfileNumber(directory)
	if err != nil {
		return err
	}
	if err := os.Rename(file.Name(), filepath.Join(directory, fmt.Sprintf("cpu-%06d.pb", next))); err != nil {
		return err
	}
	return pruneCPUProfiles(directory)
}

func profileNumber(name string) (int, bool) {
	if len(name) != len("cpu-000001.pb") || !strings.HasPrefix(name, "cpu-") || !strings.HasSuffix(name, ".pb") {
		return 0, false
	}
	n, err := strconv.Atoi(name[4:10])
	return n, err == nil && n > 0
}

func nextProfileNumber(directory string) (int, error) {
	entries, err := os.ReadDir(directory)
	if err != nil {
		return 0, err
	}
	last := 0
	for _, entry := range entries {
		if n, ok := profileNumber(entry.Name()); !entry.IsDir() && ok && n > last {
			last = n
		}
	}
	return last%999999 + 1, nil
}

func pruneCPUProfiles(directory string) error {
	entries, err := os.ReadDir(directory)
	if err != nil {
		return err
	}
	var profiles []os.FileInfo
	for _, entry := range entries {
		if _, ok := profileNumber(entry.Name()); !entry.IsDir() && ok {
			info, err := entry.Info()
			if err != nil {
				return err
			}
			profiles = append(profiles, info)
		}
	}
	sort.Slice(profiles, func(i, j int) bool { return profiles[i].ModTime().Before(profiles[j].ModTime()) })
	for len(profiles) > retainedCPUProfiles {
		if err := os.Remove(filepath.Join(directory, profiles[0].Name())); err != nil {
			return err
		}
		profiles = profiles[1:]
	}
	return nil
}
