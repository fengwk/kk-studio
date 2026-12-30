package native

import (
	"os"
	"os/exec"
	"path/filepath"
	"slices"
	"strings"
	"testing"
)

func TestWindowsInstallerACLAndProgramSnapshot(t *testing.T) {
	root, err := filepath.Abs(filepath.Join("..", "..", "..", "scripts", "daemon"))
	if err != nil {
		t.Fatal(err)
	}
	sandbox := t.TempDir()
	powershell := filepath.Join(os.Getenv("SystemRoot"), "System32", "WindowsPowerShell", "v1.0", "powershell.exe")
	args := []string{"-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-File",
		filepath.Join(root, "tests", "install-windows-acl.ps1"), filepath.Join(root, "install.ps1"), sandbox}
	// An empty entry is still present to Windows PowerShell's Env: provider.
	// Test an unbound install with the key entirely absent in both child processes.
	env := slices.DeleteFunc(os.Environ(), func(entry string) bool {
		key, _, _ := strings.Cut(entry, "=")
		return strings.EqualFold(key, "KK_STUDIO_BIND_CODE")
	})
	cmd := exec.Command(powershell, args...)
	cmd.Env = env
	if output, err := cmd.CombinedOutput(); err != nil {
		t.Fatalf("Windows installer sandbox: %v\n%s", err, output)
	}
	card := filepath.Join(sandbox, "card")
	if err := verifyPrivateDirectory(filepath.Join(card, "go-directory")); err != nil {
		t.Fatal(err)
	}
	state := filepath.Join(card, ".work", "managed-live")
	for _, data := range []string{"initial synthetic state", "replacement synthetic state"} {
		if err := writePrivateFile(state, []byte(data)); err != nil {
			t.Fatalf("write private state in installer-created directory: %v", err)
		}
		if err := verifyPrivateFile(state); err != nil {
			t.Fatal(err)
		}
	}
	if err := verifyPrivateFile(filepath.Join(card, "lib", "nested", "program.bin")); err == nil {
		t.Fatal("inherited program ACL must not be accepted on a private state file")
	}
	t.Run("recovery from PowerShell 7", func(t *testing.T) {
		pwsh, err := exec.LookPath("pwsh.exe")
		if err != nil {
			t.Skip("PowerShell 7 is not installed")
		}
		cmd := exec.Command(pwsh, append(args, "-RecoveryHostOnly")...)
		cmd.Env = env
		if output, err := cmd.CombinedOutput(); err != nil {
			t.Fatalf("resolve Windows recovery host from pwsh: %v\n%s", err, output)
		}
	})
}
