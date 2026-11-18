//go:build tools

package tools

// gomobile bind resolves this package when generating its JNI shim. Pin it in
// the module instead of relying on the VPN core's transitive dependencies.
import _ "github.com/sagernet/gomobile/bind"
