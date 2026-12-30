//go:build !windows

package ide

import "github.com/fengwk/kk-studio/environment/internal/native"

func prepareDocumentStateDirectory(path string) error {
	return native.EnsurePrivateDirectory(path)
}
