package skillstore

import (
	"bytes"
	"embed"
	"errors"
	"io/fs"
	"os"
	"path/filepath"

	"github.com/fengwk/kk-studio/environment/internal/skillset"
)

//go:embed kk-cli
var builtinFiles embed.FS

// BuiltinPath is the value of KK_CLI_SKILL for shell-enabled executions.
func (s *Store) BuiltinPath() string { return s.builtin.Path }

// Open owns the card exclusively. Recreate the read-only files from this binary
// before admitting calls, outside the synchronized package inventory.
func (s *Store) installBuiltin() error {
	root, err := os.OpenRoot(s.card)
	if err != nil {
		return err
	}
	defer root.Close()
	const dir = "builtin"
	if err := root.Mkdir(dir, 0o700); err != nil && !errors.Is(err, os.ErrExist) {
		return err
	}
	info, err := root.Lstat(dir)
	if err != nil {
		return err
	}
	if !info.IsDir() {
		return errors.New("builtin is not a real directory")
	}
	if err := root.RemoveAll(filepath.Join(dir, "kk-cli")); err != nil {
		return err
	}
	err = fs.WalkDir(builtinFiles, "kk-cli", func(name string, d fs.DirEntry, err error) error {
		if err != nil {
			return err
		}
		target := filepath.Join(dir, filepath.FromSlash(name))
		if d.IsDir() {
			return root.Mkdir(target, 0700)
		}
		body, err := builtinFiles.ReadFile(name)
		if err != nil {
			return err
		}
		return writeFile(root, target, 0400, bytes.NewReader(body))
	})
	if err != nil {
		return err
	}
	file, err := skillset.ReadSkill(root, filepath.Join(dir, "kk-cli"))
	if err != nil {
		return err
	}
	s.builtin = Item{Name: file.Name, Description: file.Description, Path: file.Location}
	return nil
}
