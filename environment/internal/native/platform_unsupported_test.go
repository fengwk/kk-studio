package native

import (
	"os"
	"os/exec"
	"testing"
)

// Platforms without a Daemon release still compile; their operations fail at run time.
func TestUnsupportedPlatformCompiles(t *testing.T) {
	build := exec.Command("go", "build", ".", "../update")
	build.Env = append(os.Environ(), "GOOS=freebsd", "GOARCH=amd64", "CGO_ENABLED=0")
	if output, err := build.CombinedOutput(); err != nil {
		t.Fatalf("freebsd build: %v\n%s", err, output)
	}
}
