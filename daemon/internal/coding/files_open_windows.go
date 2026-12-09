package coding

import (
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
