package lsp

import (
	"errors"
	"fmt"
	"os"
	"path/filepath"

	"github.com/fengwk/kk-studio/environment/internal/native"
)

// CleanupLeftovers removes interrupted managed package installs and uninstalls.
// The caller must hold the card's daemon.lock and not have started any service.
func CleanupLeftovers(dataDir string) error {
	dataDir = filepath.Clean(dataDir)
	if !filepath.IsAbs(dataDir) || filepath.Dir(dataDir) == dataDir {
		return errors.New("LSP cleanup requires an absolute card directory")
	}
	root, err := os.OpenRoot(filepath.Dir(dataDir))
	if err != nil {
		return err
	}
	defer root.Close()
	// Start at the verified card store and pin each real directory before descending.
	for _, name := range []string{filepath.Base(dataDir), "lsp"} {
		info, err := root.Lstat(name)
		if errors.Is(err, os.ErrNotExist) {
			return nil
		}
		if err != nil {
			return err
		}
		if info.Mode().Type() != os.ModeDir {
			return fmt.Errorf("%s is not a real directory", filepath.Join(root.Name(), name))
		}
		child, err := root.OpenRoot(name)
		if err != nil {
			return err
		}
		defer child.Close()
		opened, err := child.Stat(".")
		if err != nil {
			return err
		}
		if !os.SameFile(info, opened) {
			return fmt.Errorf("%s changed while opening", child.Name())
		}
		root = child
	}
	_, installErr := native.RemoveLeftoverDirectories(root, installPrefix, nil)
	_, uninstallErr := native.RemoveLeftoverDirectories(root, uninstallPrefix, nil)
	return errors.Join(installErr, uninstallErr)
}
