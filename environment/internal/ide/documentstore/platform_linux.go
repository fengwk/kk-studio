package documentstore

import (
	"bytes"
	"crypto/rand"
	"encoding/hex"
	"errors"
	"os"
	"path/filepath"
	"syscall"

	"golang.org/x/sys/unix"
)

func identify(f *os.File, info os.FileInfo) (fileID, error) {
	st := info.Sys().(*syscall.Stat_t)
	id := fileID{Volume: uint64(st.Dev), Number: st.Ino}
	var birth unix.Statx_t
	err := unix.Statx(int(f.Fd()), "", unix.AT_EMPTY_PATH, unix.STATX_BTIME, &birth)
	if err == nil && birth.Mask&unix.STATX_BTIME != 0 {
		id.BirthSeconds, id.BirthNanos = birth.Btime.Sec, int64(birth.Btime.Nsec)
	}
	return id, nil
}

// The root pins the parent during staging. The final check and rename are
// separate syscalls: no portable compare-and-rename exists against outsiders.
func (s *Store) replace(d record) (fileID, error) {
	parent, name := filepath.Split(d.Path)
	parent = filepath.Clean(parent)
	root, err := os.OpenRoot(parent)
	if err != nil {
		return fileID{}, diskConflict(err)
	}
	defer root.Close()
	dirInfo, err := root.Stat(".")
	if err != nil {
		return fileID{}, err
	}
	check := func() (diskFile, *os.File, error) {
		canonical, err := filepath.EvalSymlinks(d.Path)
		if err != nil {
			return diskFile{}, nil, diskConflict(err)
		}
		currentDir, err := os.Stat(parent)
		if err != nil {
			return diskFile{}, nil, diskConflict(err)
		}
		if canonical != d.Path || !os.SameFile(dirInfo, currentDir) {
			return diskFile{}, nil, ErrDiskChanged
		}
		disk, err := s.readFile(func() (os.FileInfo, error) { return root.Lstat(name) }, func() (*os.File, error) {
			return root.OpenFile(name, os.O_RDONLY|readFlags, 0)
		})
		if err != nil {
			return diskFile{}, nil, diskConflict(err)
		}
		if disk.id != d.Identity || !bytes.Equal(disk.data, d.Base) {
			return diskFile{}, nil, ErrDiskChanged
		}
		if disk.info.Mode().Perm()&0222 == 0 || disk.info.Mode()&(os.ModeSetuid|os.ModeSetgid|os.ModeSticky) != 0 || disk.info.Sys().(*syscall.Stat_t).Nlink != 1 {
			return diskFile{}, nil, ErrUnsafeSave
		}
		// Rename permission does not imply permission to write the target.
		f, err := root.OpenFile(name, os.O_WRONLY|readFlags, 0)
		if err != nil {
			return diskFile{}, nil, err
		}
		info, err := f.Stat()
		if err == nil && (!os.SameFile(info, disk.info) || !sameMetadata(info, disk.info) || info.ModTime() != disk.info.ModTime() || info.Size() != disk.info.Size()) {
			err = ErrDiskChanged
		}
		if err == nil {
			err = plainMetadata(f)
		}
		if err != nil {
			f.Close()
			return diskFile{}, nil, err
		}
		return disk, f, nil
	}
	original, target, err := check()
	if err != nil {
		return fileID{}, err
	}
	defer target.Close() // pin the original inode until the operation returns
	var nonce [16]byte
	if _, err := rand.Read(nonce[:]); err != nil {
		return fileID{}, err
	}
	temp := ".kk-document-" + hex.EncodeToString(nonce[:])
	f, err := root.OpenFile(temp, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0600)
	if err != nil {
		return fileID{}, err
	}
	defer root.Remove(temp)
	defer f.Close()
	if _, err := f.Write(d.Draft); err != nil {
		return fileID{}, err
	}
	st := original.info.Sys().(*syscall.Stat_t)
	info, err := f.Stat()
	if err != nil {
		return fileID{}, err
	}
	owner := info.Sys().(*syscall.Stat_t)
	if owner.Uid != st.Uid || owner.Gid != st.Gid {
		if err := f.Chown(int(st.Uid), int(st.Gid)); err != nil {
			return fileID{}, errors.Join(ErrUnsafeSave, err)
		}
	}
	if err := f.Chmod(original.info.Mode().Perm()); err != nil {
		return fileID{}, err
	}
	if err := plainMetadata(f); err != nil {
		return fileID{}, err
	}
	if err := f.Sync(); err != nil {
		return fileID{}, err
	}
	staged, err := f.Stat()
	if err != nil {
		return fileID{}, err
	}
	id, err := identify(f, staged)
	if err != nil {
		return fileID{}, err
	}
	latest, current, err := check()
	if err != nil {
		return fileID{}, err
	}
	current.Close()
	if !sameMetadata(staged, latest.info) {
		return fileID{}, ErrDiskChanged
	}
	named, err := root.Lstat(temp)
	if err != nil {
		return fileID{}, err
	}
	if !named.Mode().IsRegular() || !os.SameFile(named, staged) || !sameMetadata(named, staged) {
		return fileID{}, ErrDiskChanged
	}
	if err := root.Rename(temp, name); err != nil {
		return fileID{}, err
	}
	dir, err := root.Open(".")
	if err != nil {
		return fileID{}, errors.Join(ErrUncertain, err)
	}
	if err = errors.Join(dir.Sync(), dir.Close()); err != nil {
		return fileID{}, errors.Join(ErrUncertain, err)
	}
	published, err := s.disk(d.Path)
	if err != nil || published.id != id || !bytes.Equal(published.data, d.Draft) {
		return fileID{}, errors.Join(ErrUncertain, ErrDiskChanged, err)
	}
	return id, nil
}

func sameMetadata(a, b os.FileInfo) bool {
	x, y := a.Sys().(*syscall.Stat_t), b.Sys().(*syscall.Stat_t)
	return a.Mode() == b.Mode() && x.Uid == y.Uid && x.Gid == y.Gid && x.Nlink == y.Nlink
}

func plainMetadata(f *os.File) error {
	n, err := unix.Flistxattr(int(f.Fd()), nil)
	if err != nil || n != 0 {
		return errors.Join(ErrUnsafeSave, err)
	}
	return nil
}
