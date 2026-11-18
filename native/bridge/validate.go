package bridge

import (
	"encoding/base64"
	"errors"

	"github.com/gofrs/uuid/v5"
)

// Mihomo initializes a few protocols lazily. Validate secrets that otherwise
// fail only on the first dial before replacing a working Android tunnel.
func validateProxy(raw map[string]any) error {
	kind, _ := raw["type"].(string)
	if kind == "tuic" {
		if value, ok := raw["uuid"].(string); ok {
			if _, err := uuid.FromString(value); err != nil {
				return errors.New("TUIC requires a valid UUID")
			}
		}
	}
	if kind == "wireguard" {
		check := func(m map[string]any, key string, required bool) error {
			v, _ := m[key].(string)
			if v == "" && !required {
				return nil
			}
			b, err := base64.StdEncoding.DecodeString(v)
			if err != nil || len(b) != 32 {
				return errors.New("WireGuard requires a 32-byte " + key)
			}
			return nil
		}
		if err := check(raw, "private-key", true); err != nil {
			return err
		}
		if err := check(raw, "public-key", false); err != nil {
			return err
		}
		if err := check(raw, "pre-shared-key", false); err != nil {
			return err
		}
		for _, peer := range objects(raw["peers"]) {
			if err := check(peer, "public-key", true); err != nil {
				return err
			}
			if err := check(peer, "pre-shared-key", false); err != nil {
				return err
			}
		}
	}
	return nil
}
