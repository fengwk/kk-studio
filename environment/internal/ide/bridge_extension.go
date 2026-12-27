package ide

import (
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"io"
	"os"
	"path/filepath"
	"sort"
)

const (
	bridgeExtensionName = "kk-studio-ide-bridge"
	bridgeDigestFile    = ".kk-studio-digest"
)

type bridgeFile struct {
	relative string
	data     []byte
}

func readBridgeExtension(source string) ([]bridgeFile, string, error) {
	info, err := os.Stat(source)
	if err != nil || !info.IsDir() {
		return nil, "", NewError("bundled ide bridge extension is missing", "UNAVAILABLE")
	}
	var files []string
	err = filepath.WalkDir(source, func(path string, entry os.DirEntry, walkErr error) error {
		if walkErr != nil {
			return walkErr
		}
		if entry.Type()&os.ModeSymlink != 0 {
			return errors.New("symlink")
		}
		if entry.Type().IsRegular() {
			files = append(files, path)
		}
		return nil
	})
	if err != nil {
		return nil, "", NewError("bundled ide bridge extension is unavailable", "UNAVAILABLE")
	}
	sort.Strings(files)
	hash := sha256.New()
	bundle := make([]bridgeFile, 0, len(files))
	for _, path := range files {
		relative, err := filepath.Rel(source, path)
		if err != nil {
			return nil, "", NewError("bundled ide bridge extension is unavailable", "UNAVAILABLE")
		}
		_, _ = io.WriteString(hash, relative)
		data, readErr := os.ReadFile(path)
		if readErr != nil {
			return nil, "", NewError("bundled ide bridge extension is unavailable", "UNAVAILABLE")
		}
		_, _ = hash.Write(data)
		bundle = append(bundle, bridgeFile{relative, data})
	}
	return bundle, hex.EncodeToString(hash.Sum(nil)), nil
}

func installBridgeExtension(distributionDir, extensionsDir string) error {
	source := filepath.Join(distributionDir, "ide-extension")
	// Stage the same bytes used for the digest, without reopening source paths.
	files, digest, err := readBridgeExtension(source)
	if err != nil {
		return err
	}
	target := filepath.Join(extensionsDir, bridgeExtensionName)
	marker := filepath.Join(target, bridgeDigestFile)
	if data, readErr := os.ReadFile(marker); readErr == nil && string(data) == digest {
		return nil
	}
	staging, err := os.MkdirTemp(extensionsDir, bridgeStagingPrefix)
	if err != nil {
		return NewError("code-server storage is unavailable", "UNAVAILABLE")
	}
	defer os.RemoveAll(staging)
	for _, file := range files {
		destination := filepath.Join(staging, file.relative)
		if err := os.MkdirAll(filepath.Dir(destination), 0o700); err != nil {
			return NewError("code-server storage is unavailable", "UNAVAILABLE")
		}
		if err := os.WriteFile(destination, file.data, 0o600); err != nil {
			return NewError("code-server storage is unavailable", "UNAVAILABLE")
		}
	}
	if err := os.WriteFile(filepath.Join(staging, bridgeDigestFile), []byte(digest), 0o600); err != nil {
		return NewError("code-server storage is unavailable", "UNAVAILABLE")
	}
	if err := os.RemoveAll(target); err != nil {
		return NewError("code-server storage is unavailable", "UNAVAILABLE")
	}
	if err := os.Rename(staging, target); err != nil {
		return NewError("code-server storage is unavailable", "UNAVAILABLE")
	}
	return nil
}
