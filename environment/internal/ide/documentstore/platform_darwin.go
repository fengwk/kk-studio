package documentstore

import (
	"os"
	"syscall"
)

func identify(_ *os.File, info os.FileInfo) (fileID, error) {
	st := info.Sys().(*syscall.Stat_t)
	return fileID{uint64(st.Dev), st.Ino, st.Birthtimespec.Sec, st.Birthtimespec.Nsec}, nil
}
