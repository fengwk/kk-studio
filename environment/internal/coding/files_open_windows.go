package coding

import (
	"errors"
	"os"
	"syscall"
)

const mutationOpenFlags = syscall.FILE_FLAG_OPEN_REPARSE_POINT

func mutationLstat(path string) (os.FileInfo, error) {
	// os.Lstat can defer loading the file ID until SameFile, when the name may
	// already refer to a different file. Stat a no-follow handle to capture the ID now.
	file, err := os.OpenFile(path, os.O_RDONLY|mutationOpenFlags, 0)
	if err != nil {
		return nil, err
	}
	defer file.Close()
	return file.Stat()
}

const readOpenFlags = syscall.FILE_FLAG_OVERLAPPED

// ReadDir calls GetFileInformationByHandleEx synchronously and can hang
// on an overlapped directory handle (restic/restic#21791).
const readDirOpenFlags = 0

func statReadPath(path string) (os.FileInfo, error) {
	// os.Stat can defer obtaining the file ID until SameFile. Capture it now
	// from a handle so the later comparison cannot resolve the path again.
	file, err := os.OpenFile(path, os.O_RDONLY|readOpenFlags, 0)
	if err != nil {
		return nil, err
	}
	info, err := file.Stat()
	return info, errors.Join(err, file.Close())
}
