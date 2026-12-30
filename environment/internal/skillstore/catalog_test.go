package skillstore

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestPackageCatalog(t *testing.T) {
	store, dir := openStore(t)
	const manifest = `{"name":"tools","description":"Tools","skills":[{"name":"build","description":"Build","path":"skills/0/SKILL.md"},{"name":"test","description":"Test","path":"skills/1/SKILL.md"}]}`
	first := skillMD("build", "Build")
	first.name = "skills/0/SKILL.md"
	second := skillMD("test", "Test")
	second.name = "skills/1/SKILL.md"
	pkg, archive := zipPackage(t, 2, "tools", entry{name: manifestName, content: manifest}, first, second)
	if err := store.Install(t.Context(), pkg, archive); err != nil {
		t.Fatal(err)
	}
	summaries, err := store.List("")
	if err != nil || len(summaries) != 2 || summaries[1] != (Item{Name: "tools", Description: "Tools"}) {
		t.Fatalf("summaries: %v %v", summaries, err)
	}
	items, err := store.List("tools")
	if err != nil || len(items) != 2 || items[0].Name != "build" || items[1] != (Item{Name: "test", Description: "Test", Path: filepath.Join(dir, "2", "skills", "1", "SKILL.md")}) {
		t.Fatalf("items: %v %v", items, err)
	}
	for _, bad := range []string{strings.Replace(manifest, "Test", "Bad", 1), strings.Replace(manifest, "skills/1", "../1", 1), strings.Replace(manifest, "test", "build", 1), strings.Replace(manifest, `"tools"`, `"tools","name":"tools"`, 1), `{"name":"tools","description":"Tools","skills":[{"name":"build","description":"Build","path":"skills/0/SKILL.md"}]}`} {
		replacement, data := zipPackage(t, 2, "tools", entry{name: manifestName, content: bad}, first, second)
		if err := store.Install(t.Context(), replacement, data); err == nil {
			t.Fatalf("accepted %s", bad)
		}
		assertInstalled(t, store, pkg)
	}
	if _, err := store.Retain(nil); err != nil {
		t.Fatal(err)
	}
	for _, path := range []string{store.BuiltinPath(), filepath.Join(filepath.Dir(store.BuiltinPath()), "references", "merge.md")} {
		info, err := os.Stat(path)
		if err != nil || !info.Mode().IsRegular() || info.Mode().Perm()&0222 != 0 {
			t.Fatalf("builtin: %v %v", info, err)
		}
	}
}
