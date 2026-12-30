package update

import (
	"os"
	"os/exec"
	"path/filepath"
	"testing"
)

// The platform CI runs go test on macOS; use the sandboxed installer tests there
// as well as in the Linux Node quality job. No launch agent is registered.
func TestDarwinInstallerSandbox(t *testing.T) {
	root := filepath.Join("..", "..", "..")
	cmd := exec.Command("node", "--test", "--test-name-pattern=unloaded LaunchAgent|stopped LaunchAgent|exact-version live marker|abandoned prepared transaction", "scripts/daemon/tests/install-transaction.test.mjs")
	cmd.Dir = root
	cmd.Env = append(os.Environ(), "TEST_INSTALLER_HOST_OS=Darwin")
	if output, err := cmd.CombinedOutput(); err != nil {
		t.Fatalf("macOS installer sandbox: %v\n%s", err, output)
	}
}
