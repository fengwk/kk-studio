package capability

import "testing"

func TestVersionReadsEmbeddedRegistry(t *testing.T) {
	for _, name := range []string{
		"agent.context", "file", "exec", "ide", "local-agent", "lsp", "mcp",
	} {
		if version := Version(name); version <= 0 {
			t.Errorf("Version(%q) = %d, want a positive version", name, version)
		}
	}
}

func TestLocalExecutionFeatureVersions(t *testing.T) {
	for name, want := range map[string]int32{"local-agent": 9, "lsp": 5, "host.workspace": 5, "agent.context": 6, "file": 6, "ide": 7, "mcp": 5, "process.exec": 5} {
		if got := Version(name); got != want {
			t.Errorf("Version(%q) = %d, want %d", name, got, want)
		}
	}
}

func TestVersionPanicsForUnregisteredCapability(t *testing.T) {
	defer func() {
		if recover() == nil {
			t.Fatal("Version did not panic for an unregistered capability")
		}
	}()
	Version("unknown")
}
