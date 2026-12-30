package documentstore

import (
	"bytes"
	"context"
	"encoding/binary"
	"errors"
	"os"
	"path/filepath"
	"unsafe"

	"golang.org/x/sys/windows"
)

const shareDocument = windows.FILE_SHARE_READ | windows.FILE_SHARE_WRITE | windows.FILE_SHARE_DELETE
const documentSecurity = windows.OWNER_SECURITY_INFORMATION | windows.GROUP_SECURITY_INFORMATION | windows.DACL_SECURITY_INFORMATION | windows.LABEL_SECURITY_INFORMATION | windows.ATTRIBUTE_SECURITY_INFORMATION | windows.SCOPE_SECURITY_INFORMATION

func openWindows(path string, access, share, flags uint32) (*os.File, error) {
	name, err := windows.UTF16PtrFromString(windowsPath(path))
	if err != nil {
		return nil, err
	}
	h, err := windows.CreateFile(name, access, share, nil, windows.OPEN_EXISTING, flags|windows.FILE_FLAG_OPEN_REPARSE_POINT, 0)
	if err != nil {
		return nil, err
	}
	return os.NewFile(uintptr(h), path), nil
}

func security(f *os.File) (*windows.SECURITY_DESCRIPTOR, string, error) {
	sd, err := windows.GetSecurityInfo(windows.Handle(f.Fd()), windows.SE_FILE_OBJECT, documentSecurity)
	if err != nil {
		return nil, "", errors.Join(ErrUnsafeSave, err)
	}
	text := sd.String()
	if text == "" {
		return nil, "", ErrUnsafeSave
	}
	return sd, text, nil
}

func ordinaryWindows(f *os.File) error {
	h := windows.Handle(f.Fd())
	var info windows.ByHandleFileInformation
	if err := windows.GetFileInformationByHandle(h, &info); err != nil {
		return err
	}
	const ordinary = windows.FILE_ATTRIBUTE_NORMAL | windows.FILE_ATTRIBUTE_ARCHIVE
	if info.NumberOfLinks != 1 || info.FileAttributes & ^uint32(ordinary) != 0 {
		return ErrUnsafeSave
	}
	// Only the unnamed data stream is supported. Overflow also fails closed.
	var streams [256]byte
	if err := windows.GetFileInformationByHandleEx(h, windows.FileStreamInfo, &streams[0], uint32(len(streams))); err != nil {
		return errors.Join(ErrUnsafeSave, err)
	}
	const unnamed = ":\x00:\x00$\x00D\x00A\x00T\x00A\x00"
	if binary.LittleEndian.Uint32(streams[:4]) != 0 || binary.LittleEndian.Uint32(streams[4:8]) != uint32(len(unnamed)) || string(streams[24:24+len(unnamed)]) != unnamed {
		return ErrUnsafeSave
	}
	var iosb windows.IO_STATUS_BLOCK
	var ea [4]byte // FILE_EA_INFORMATION.EaSize
	if err := windows.NtQueryInformationFile(h, &iosb, &ea[0], uint32(len(ea)), windows.FileEaInformation); err != nil || binary.LittleEndian.Uint32(ea[:]) != 0 {
		return errors.Join(ErrUnsafeSave, err)
	}
	return nil
}

func (s *Store) replace(ctx context.Context, d record) (fileID, error) {
	parent := filepath.Dir(d.Path)
	// Keep the immediate directory from being renamed while staging. Ancestors
	// and the final name are still subject to the documented external race.
	dir, err := openWindows(parent, windows.FILE_READ_ATTRIBUTES, windows.FILE_SHARE_READ|windows.FILE_SHARE_WRITE, windows.FILE_FLAG_BACKUP_SEMANTICS)
	if err != nil {
		return fileID{}, diskConflict(err)
	}
	defer dir.Close()
	dirInfo, err := dir.Stat()
	if err != nil {
		return fileID{}, err
	}
	if !dirInfo.IsDir() {
		return fileID{}, ErrDiskChanged
	}
	var filesystem [32]uint16
	err = windows.GetVolumeInformationByHandle(windows.Handle(dir.Fd()), nil, 0, nil, nil, nil, &filesystem[0], uint32(len(filesystem)))
	if err != nil || windows.UTF16ToString(filesystem[:]) != "NTFS" {
		return fileID{}, errors.Join(ErrUnsafeSave, err)
	}
	check := func() (*os.File, *windows.SECURITY_DESCRIPTOR, string, error) {
		p, err := os.Stat(parent)
		if err != nil {
			return nil, nil, "", diskConflict(err)
		}
		if !os.SameFile(dirInfo, p) {
			return nil, nil, "", ErrDiskChanged
		}
		disk, err := s.disk(d.Path)
		if err != nil {
			return nil, nil, "", diskConflict(err)
		}
		if disk.id != d.Identity || !bytes.Equal(disk.data, d.Base) {
			return nil, nil, "", ErrDiskChanged
		}
		// Require write access independently of directory rename/delete permission.
		f, err := openWindows(d.Path, windows.GENERIC_READ|windows.FILE_WRITE_DATA, shareDocument, 0)
		if err != nil {
			return nil, nil, "", errors.Join(ErrUnsafeSave, err)
		}
		info, err := f.Stat()
		if err == nil && (!os.SameFile(disk.info, info) || disk.info.ModTime() != info.ModTime() || disk.info.Size() != info.Size()) {
			err = ErrDiskChanged
		}
		if err == nil {
			err = ordinaryWindows(f)
		}
		if err == nil {
			sd, text, secErr := security(f)
			if secErr == nil {
				return f, sd, text, nil
			}
			err = secErr
		}
		f.Close()
		return nil, nil, "", err
	}
	target, sd, acl, err := check()
	if err != nil {
		return fileID{}, err
	}
	defer target.Close()
	// Prefer native inheritance. For a different descriptor, create a new,
	// empty sibling with the target descriptor and verify it before writing.
	temp, err := createWindowsStage(parent, nil)
	if err != nil {
		return fileID{}, err
	}
	defer func() { temp.Close(); os.Remove(temp.Name()) }()
	if _, text, err := security(temp); err != nil || text != acl {
		if err := errors.Join(temp.Close(), os.Remove(temp.Name())); err != nil {
			return fileID{}, err
		}
		explicit, err := createWindowsStage(parent, sd)
		if err != nil {
			return fileID{}, err
		}
		temp = explicit
		if err := verifyWindowsStage(temp, sd, acl); err != nil {
			return fileID{}, err
		}
	}
	if _, err := temp.Write(d.Draft); err != nil {
		return fileID{}, err
	}
	if err := temp.Sync(); err != nil {
		return fileID{}, err
	}
	info, err := temp.Stat()
	if err != nil {
		return fileID{}, err
	}
	id, err := identify(temp, info)
	if err != nil {
		return fileID{}, err
	}
	current, _, latest, err := check()
	if err != nil {
		return fileID{}, err
	}
	defer current.Close()
	if acl != latest {
		return fileID{}, ErrDiskChanged
	}
	named, err := os.Lstat(temp.Name())
	if err != nil {
		return fileID{}, err
	}
	if !named.Mode().IsRegular() || !os.SameFile(info, named) {
		return fileID{}, ErrDiskChanged
	}
	// Windows can reject replacement of an open target even with share-delete.
	if err := errors.Join(current.Close(), target.Close(), temp.Close()); err != nil {
		return fileID{}, err
	}
	// Same-directory replacement, no COPY_ALLOWED fallback. Unlike ReplaceFileW,
	// this does not merge metadata or move the original aside on certain errors.
	if err := ctx.Err(); err != nil {
		return fileID{}, err
	}
	if err := publishState(temp.Name(), d.Path); err != nil {
		return fileID{}, err
	}
	published, err := s.disk(d.Path)
	// NTFS tunneling can reuse the old name's creation time after rename.
	if err != nil || published.id.Volume != id.Volume || published.id.Number != id.Number || !bytes.Equal(published.data, d.Draft) {
		return fileID{}, errors.Join(ErrUncertain, ErrDiskChanged, err)
	}
	return published.id, nil
}

// CreateFile can assign different inheritance flags even with an explicit descriptor.
// Apply a protected DACL only on the new, still empty sibling. The entire descriptor
// must match before the first byte is written, including owner, group and protection.
func verifyWindowsStage(stage *os.File, target *windows.SECURITY_DESCRIPTOR, expected string) error {
	_, actual, err := security(stage)
	if err != nil || actual == expected {
		return err
	}
	flags, _, err := target.Control()
	if err != nil || flags&windows.SE_DACL_PROTECTED == 0 {
		return errors.Join(ErrUnsafeSave, err)
	}
	acl, _, err := target.DACL()
	if err != nil || acl == nil {
		return errors.Join(ErrUnsafeSave, err)
	}
	const info = windows.DACL_SECURITY_INFORMATION | windows.PROTECTED_DACL_SECURITY_INFORMATION
	if err := windows.SetSecurityInfo(windows.Handle(stage.Fd()), windows.SE_FILE_OBJECT, info, nil, nil, acl, nil); err != nil {
		return errors.Join(ErrUnsafeSave, err)
	}
	if _, actual, err := security(stage); err != nil || actual != expected {
		return errors.Join(ErrUnsafeSave, err)
	}
	return nil
}

func createWindowsStage(parent string, sd *windows.SECURITY_DESCRIPTOR) (*os.File, error) {
	name, err := stageName()
	if err != nil {
		return nil, err
	}
	path := filepath.Join(parent, name)
	p, err := windows.UTF16PtrFromString(windowsPath(path))
	if err != nil {
		return nil, err
	}
	var sa *windows.SecurityAttributes
	access := uint32(windows.GENERIC_READ | windows.GENERIC_WRITE)
	if sd != nil {
		flags, _, err := sd.Control()
		if err != nil {
			return nil, errors.Join(ErrUnsafeSave, err)
		}
		if flags&windows.SE_DACL_PROTECTED != 0 {
			access |= windows.WRITE_DAC
		}
		sa = &windows.SecurityAttributes{Length: uint32(unsafe.Sizeof(windows.SecurityAttributes{})), SecurityDescriptor: sd}
	}
	h, err := windows.CreateFile(p, access, shareDocument, sa, windows.CREATE_NEW, windows.FILE_ATTRIBUTE_NORMAL, 0)
	if err != nil {
		return nil, err
	}
	return os.NewFile(uintptr(h), path), nil
}
