package main

import (
	"io/fs"
	"strings"

	"github.com/fengwk/kk-studio/environment/internal/ide"
)

// hasPossibleIDEOrphan is a metadata-only probe for diagnostics, never a deletion predicate.
// The caller already holds the lock on the private data directory. Missing, untrusted or
// unreadable paths do not establish a candidate and do not block startup.
func hasPossibleIDEOrphan(dataDir string) bool {
	views := openIDEViewsNoFollow(dataDir)
	if views == nil {
		return false
	}
	defer views.Close()
	for {
		// Readdir returns file metadata from the directory handle. DirEntry.Info can
		// reopen a path by name rather than staying relative to this handle.
		entries, err := views.Readdir(32)
		for _, entry := range entries {
			if isPossibleIDEOrphan(entry) {
				return true
			}
		}
		if err != nil {
			return false
		}
	}
}

func isPossibleIDEOrphan(info fs.FileInfo) bool {
	id, ok := strings.CutSuffix(info.Name(), ".code-workspace")
	if !ok || !info.Mode().IsRegular() || !isPlainIDEFile(info) {
		return false
	}
	_, err := ide.ValidateViewID(id)
	return err == nil
}
