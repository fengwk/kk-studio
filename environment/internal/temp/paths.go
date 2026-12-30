package temp

import (
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strconv"
	"strings"
)

const ignoreName = ".gitignore"

func validName(name string) bool {
	return filepath.IsLocal(name) && name != "." && name != ".." && name != ignoreName &&
		!strings.HasSuffix(name, ".") && !strings.HasSuffix(name, " ") &&
		!strings.HasSuffix(strings.ToLower(name), ".part") && !strings.ContainsAny(name, "/\\:\x00")
}

func (m *Manager) relative(id, name string) string {
	return filepath.Join(".kk-studio", "temp", m.deployment, strconv.FormatInt(m.environment, 10), id, name)
}

// Open one real directory at a time. Root operations confine traversal even if
// a path is replaced between Lstat and open.
func openDirectory(parent *os.Root, name string, create bool) (*os.Root, bool, error) {
	created := false
	if create {
		err := parent.Mkdir(name, 0700)
		if err != nil && !errors.Is(err, os.ErrExist) {
			return nil, false, err
		}
		created = err == nil
	}
	info, err := parent.Lstat(name)
	if err != nil {
		return nil, created, err
	}
	if !info.IsDir() {
		return nil, created, fmt.Errorf("temp: %s is not a real directory", name)
	}
	next, err := parent.OpenRoot(name)
	if err != nil {
		return nil, created, err
	}
	actual, err := next.Stat(".")
	if err != nil || !os.SameFile(info, actual) {
		next.Close()
		return nil, created, fmt.Errorf("temp: directory %s changed while opening", name)
	}
	return next, created, nil
}

func writable(root *os.Root) error {
	info, err := root.Stat(".")
	if err != nil {
		return err
	}
	if info.Mode().Perm()&0222 == 0 {
		return fmt.Errorf("temp: directory %s is not writable: %w", root.Name(), os.ErrPermission)
	}
	return nil
}

func (m *Manager) openEnvironment(cwd string, create bool) (*os.Root, error) {
	info, err := os.Lstat(cwd)
	if err != nil {
		return nil, err
	}
	if canonical, err := filepath.EvalSymlinks(cwd); err != nil || canonical != cwd || !info.IsDir() {
		return nil, fmt.Errorf("temp: working directory %s is no longer a real path", cwd)
	}
	root, err := os.OpenRoot(cwd)
	if err != nil {
		return nil, err
	}
	actual, err := root.Stat(".")
	if err != nil || !os.SameFile(info, actual) {
		root.Close()
		return nil, fmt.Errorf("temp: working directory %s changed while opening", cwd)
	}
	for _, name := range []string{".kk-studio", "temp", m.deployment, strconv.FormatInt(m.environment, 10)} {
		if create {
			if err := writable(root); err != nil {
				root.Close()
				return nil, err
			}
		}
		next, created, err := openDirectory(root, name, create)
		root.Close()
		if err != nil {
			return nil, err
		}
		root = next
		if create && created && name == "temp" {
			if err := createIgnore(root); err != nil {
				root.Close()
				return nil, err
			}
		}
	}
	return root, nil
}

func createIgnore(root *os.Root) error {
	file, err := root.OpenFile(ignoreName, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0600)
	if errors.Is(err, os.ErrExist) {
		return nil
	}
	if err != nil {
		return err
	}
	_, err = io.WriteString(file, "*")
	return errors.Join(err, file.Close())
}

func (m *Manager) openEntry(e *entry) (*os.Root, error) {
	parent, err := m.openEnvironment(e.CWD, false)
	if err != nil {
		return nil, err
	}
	defer parent.Close()
	root, _, err := openDirectory(parent, e.ID, false)
	return root, err
}

func regular(root *os.Root, name string) (os.FileInfo, error) {
	info, err := root.Lstat(name)
	if err == nil && !info.Mode().IsRegular() {
		return nil, fmt.Errorf("temp: %s is not a regular file", name)
	}
	return info, err
}

func removeFile(root *os.Root, name string) error {
	if _, err := regular(root, name); err != nil {
		if errors.Is(err, os.ErrNotExist) {
			return nil
		}
		return err
	}
	return root.Remove(name)
}
