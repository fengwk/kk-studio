//go:build windows

package coding

import (
	"path/filepath"
	"strings"

	"golang.org/x/sys/windows"
)

func pickerRoots(path string) ([]string, error) {
	drives, err := windows.GetLogicalDrives()
	if err != nil {
		return nil, err
	}
	var roots []string
	for drive := 0; drive < 26; drive++ {
		if drives&(1<<drive) != 0 {
			roots = append(roots, string(rune('A'+drive))+":/")
		}
	}
	if volume := filepath.ToSlash(filepath.VolumeName(path)); strings.HasPrefix(volume, "//") {
		roots = append(roots, volume+"/")
	}
	return roots, nil
}
