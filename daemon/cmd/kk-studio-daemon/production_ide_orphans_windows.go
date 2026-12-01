package main

import (
	"os"
	"syscall"
	"unsafe"

	"golang.org/x/sys/windows"
)

func openIDEViewsNoFollow(dataDir string) *os.File {
	const share = windows.FILE_SHARE_READ | windows.FILE_SHARE_WRITE | windows.FILE_SHARE_DELETE
	path, err := windows.UTF16PtrFromString(dataDir)
	if err != nil {
		return nil
	}
	parent, err := windows.CreateFile(path, windows.FILE_GENERIC_READ|windows.FILE_TRAVERSE, share, nil,
		windows.OPEN_EXISTING, windows.FILE_FLAG_BACKUP_SEMANTICS|windows.FILE_FLAG_OPEN_REPARSE_POINT, 0)
	if err != nil {
		return nil
	}
	if !isPlainIDEDirectory(parent) {
		_ = windows.CloseHandle(parent)
		return nil
	}
	for _, name := range []string{"ide", "views"} {
		// Open one component relative to the already checked handle. OPEN_REPARSE_POINT
		// alone would not prevent following an intermediate component in a full path.
		objectName, err := windows.NewNTUnicodeString(name)
		if err != nil {
			_ = windows.CloseHandle(parent)
			return nil
		}
		attrs := windows.OBJECT_ATTRIBUTES{RootDirectory: parent, ObjectName: objectName, Attributes: windows.OBJ_CASE_INSENSITIVE}
		attrs.Length = uint32(unsafe.Sizeof(attrs))
		var child windows.Handle
		var status windows.IO_STATUS_BLOCK
		err = windows.NtCreateFile(&child, windows.FILE_GENERIC_READ|windows.FILE_TRAVERSE, &attrs, &status, nil, 0,
			share, windows.FILE_OPEN, windows.FILE_DIRECTORY_FILE|windows.FILE_OPEN_REPARSE_POINT|windows.FILE_SYNCHRONOUS_IO_NONALERT, 0, 0)
		_ = windows.CloseHandle(parent)
		if err != nil {
			return nil
		}
		if !isPlainIDEDirectory(child) {
			_ = windows.CloseHandle(child)
			return nil
		}
		parent = child
	}
	return os.NewFile(uintptr(parent), "ide/views")
}

func isPlainIDEDirectory(handle windows.Handle) bool {
	var info windows.ByHandleFileInformation
	return windows.GetFileInformationByHandle(handle, &info) == nil &&
		info.FileAttributes&(windows.FILE_ATTRIBUTE_DIRECTORY|windows.FILE_ATTRIBUTE_REPARSE_POINT) == windows.FILE_ATTRIBUTE_DIRECTORY
}

func isPlainIDEFile(info os.FileInfo) bool {
	attrs, ok := info.Sys().(*syscall.Win32FileAttributeData)
	return ok && attrs.FileAttributes&windows.FILE_ATTRIBUTE_REPARSE_POINT == 0
}
