package executionipc

import (
	"errors"
	"os"
	"path/filepath"
	"strings"
)

const (
	AddressEnv = "KK_IPC_ADDR"
	HandleEnv  = "KK_EXECUTION_HANDLE"
)

// Environment returns overrides for the launch environment, using the child's base PATH.
// executable is the absolute path to kk-cli (not the invoking shell's path).
func Environment(addr, handle, executable, basePath string) ([]string, error) {
	if !validAddress(addr) || !validHandle(handle) {
		return nil, ErrExecutionRequired
	}
	dir := filepath.Dir(executable)
	if !filepath.IsAbs(executable) || strings.ContainsRune(dir, os.PathListSeparator) {
		return nil, errors.New("kk-cli must have an absolute executable path usable in PATH")
	}
	path := dir
	if basePath != "" {
		path += string(os.PathListSeparator) + basePath
	}
	return []string{AddressEnv + "=" + addr, HandleEnv + "=" + handle, "PATH=" + path}, nil
}
