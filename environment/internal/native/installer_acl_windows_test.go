package native

import (
	"os"
	"os/exec"
	"path/filepath"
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
	cmd := exec.Command(powershell, args...)
	cmd.Env = append(os.Environ(), "KK_STUDIO_BIND_CODE=")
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
		cmd.Env = append(os.Environ(), "KK_STUDIO_BIND_CODE=")
		if output, err := cmd.CombinedOutput(); err != nil {
			t.Fatalf("resolve Windows recovery host from pwsh: %v\n%s", err, output)
		}
	})
}
