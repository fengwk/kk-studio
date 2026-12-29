//go:build darwin || windows

package documentstore

// Do not replace a file on platforms where this implementation cannot yet
// verify that replacement preserves its access control metadata.
func (*Store) replace(record) (fileID, error) { return fileID{}, ErrUnsafeSave }
