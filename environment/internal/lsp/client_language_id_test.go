package lsp

import "testing"

func TestLanguageID_StandardIdentifiersAndFallback(t *testing.T) {
	for extension, want := range map[string]string{".rs": "rust", ".tsx": "typescriptreact", ".c": "c", ".cpp": "cpp", ".yaml": "yaml", ".json": "json", ".unknown": "custom-server"} {
		if got := languageID(extension, "custom-server"); got != want {
			t.Errorf("languageID(%q) = %q, want %q", extension, got, want)
		}
	}
}
