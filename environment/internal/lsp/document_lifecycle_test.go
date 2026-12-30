package lsp

import (
	"context"
	"os"
	"path/filepath"
	"testing"
	"time"
)

// Sync exercises only document notification behavior; production queries use
// syncDocumentLocked as part of their own context-bound send transaction.
func (c *Client) Sync(path string) error {
	ctx, cancel := context.WithTimeout(context.Background(), time.Second)
	defer cancel()
	if err := c.acquireSend(ctx); err != nil {
		return err
	}
	defer c.releaseSend()
	abs, err := filepath.Abs(path)
	if err != nil {
		return err
	}
	return c.syncDocumentLocked(ctx, abs, false)
}

// Verifies content-based document versions and language identifiers.
func TestDocumentSyncVersionsAndLanguageID(t *testing.T) {
	path := filepath.Join(t.TempDir(), "sample.unknown")
	if err := os.WriteFile(path, []byte("first\n"), 0600); err != nil {
		t.Fatal(err)
	}
	supervisor := &fakeSupervisor{}
	client, err := Launch(context.Background(), ServerConfig{ID: "custom", Command: []string{"fake"}}, t.TempDir(), "/fake", supervisor, nil)
	if err != nil {
		t.Fatal(err)
	}
	if err = client.Initialize(context.Background(), time.Second); err != nil {
		t.Fatal(err)
	}
	if err = client.Sync(path); err != nil {
		t.Fatal(err)
	}
	if err = client.Sync(filepath.Join(filepath.Dir(path), "missing.go")); err == nil || err.Error() != "LSP request failed: the source file could not be read" {
		t.Fatalf("missing source sync = %v", err)
	}
	binaryPath := filepath.Join(filepath.Dir(path), "binary.go")
	if err = os.WriteFile(binaryPath, []byte{0x00}, 0600); err != nil {
		t.Fatal(err)
	}
	if err = client.Sync(binaryPath); err == nil || err.Error() != "LSP request failed: the source file is not valid text" {
		t.Fatalf("binary source sync = %v", err)
	}
	abs, _ := filepath.Abs(path)
	if doc := client.documents[abs]; doc.version != 1 || doc.text != "first\n" {
		t.Fatalf("opened document = %#v", doc)
	}
	if err = client.Sync(path); err != nil {
		t.Fatal(err)
	}
	if doc := client.documents[abs]; doc.version != 1 {
		t.Fatalf("unchanged document advanced to version %d", doc.version)
	}
	if err = os.WriteFile(path, []byte("second\n"), 0600); err != nil {
		t.Fatal(err)
	}
	if err = client.Sync(path); err != nil {
		t.Fatal(err)
	}
	if doc := client.documents[abs]; doc.version != 2 || doc.text != "second\n" {
		t.Fatalf("changed document = %#v", doc)
	}
	for _, tc := range []struct{ ext, want string }{{".ts", "typescript"}, {".tsx", "typescriptreact"}, {".jsx", "javascriptreact"}, {".java", "java"}, {".pyi", "python"}, {".h", "c"}, {".hpp", "cpp"}, {".unknown", "custom"}} {
		if got := languageID(tc.ext, "custom"); got != tc.want {
			t.Errorf("languageID(%q) = %q, want %q", tc.ext, got, tc.want)
		}
	}
	if err = client.Stop(time.Millisecond); err != nil {
		t.Fatal(err)
	}
}

// Verifies an unchanged document does not emit didChange or didSave.
func TestDocument_UnchangedContentSendsNoNotifications(t *testing.T) {
	path := filepath.Join(t.TempDir(), "sample.go")
	if err := os.WriteFile(path, []byte("package source\n"), 0600); err != nil {
		t.Fatal(err)
	}
	supervisor := &fakeSupervisor{}
	client, err := Launch(context.Background(), ServerConfig{ID: "go", Command: []string{"fake"}}, t.TempDir(), "/fake", supervisor, nil)
	if err != nil {
		t.Fatal(err)
	}
	if err := client.Initialize(context.Background(), time.Second); err != nil {
		t.Fatal(err)
	}
	if err := client.Sync(path); err != nil {
		t.Fatal(err)
	}
	for len(supervisor.process.requests) > 0 {
		<-supervisor.process.requests
	}
	if err := client.Sync(path); err != nil {
		t.Fatal(err)
	}
	select {
	case method := <-supervisor.process.requests:
		if method == "textDocument/didChange" || method == "textDocument/didSave" {
			t.Fatalf("unchanged document emitted %s", method)
		}
	default:
	}
	if err := client.Stop(time.Millisecond); err != nil {
		t.Fatal(err)
	}
}

// Verifies both JDT URI and local class-file decompilation paths.
func TestProtocol_JavaDecompile(t *testing.T) {
	root := t.TempDir()
	classFile := filepath.Join(root, "Example.class")
	if err := os.WriteFile(classFile, []byte{0xca, 0xfe}, 0600); err != nil {
		t.Fatal(err)
	}
	supervisor := &fakeSupervisor{}
	client, err := Launch(context.Background(), ServerConfig{ID: "java", Command: []string{"/opt/jdtls/bin/jdtls"}}, root, "/opt/jdtls/bin/jdtls", supervisor, nil)
	if err != nil {
		t.Fatal(err)
	}
	if err = client.Initialize(context.Background(), time.Second); err != nil {
		t.Fatal(err)
	}
	for _, target := range []string{"See jdt://contents/java.base/java/lang/String.class in output", classFile, pathURI(classFile)} {
		parsed, err := parseClassTarget(target)
		if err != nil {
			t.Fatal(err)
		}
		got, err := client.JavaDecompile(context.Background(), parsed)
		if err != nil || got != "class contents" {
			t.Errorf("JavaDecompile(%q) = %q, %v", target, got, err)
		}
	}
	for _, target := range []string{"relative.class", "file://", filepath.Join(root, "missing.class"), root} {
		if _, err := parseClassTarget(target); err == nil {
			t.Errorf("JavaDecompile(%q) unexpectedly succeeded", target)
		}
	}
	if err = client.Stop(time.Millisecond); err != nil {
		t.Fatal(err)
	}
}
