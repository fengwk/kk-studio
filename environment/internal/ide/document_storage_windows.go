package ide

import (
	"github.com/fengwk/kk-studio/environment/internal/native"
	"golang.org/x/sys/windows"
)

func prepareDocumentStateDirectory(path string) error {
	if err := native.EnsurePrivateDirectory(path); err != nil {
		return err
	}
	user, err := windows.GetCurrentProcessToken().GetTokenUser()
	if err != nil {
		return err
	}
	// Store stages and renames files inside this directory; new files must
	// inherit the private DACL rather than the process default DACL.
	sd, err := windows.SecurityDescriptorFromString("D:P(A;OICI;FA;;;" + user.User.Sid.String() + ")")
	if err != nil {
		return err
	}
	dacl, _, err := sd.DACL()
	if err != nil {
		return err
	}
	return windows.SetNamedSecurityInfo(path, windows.SE_FILE_OBJECT,
		windows.DACL_SECURITY_INFORMATION|windows.PROTECTED_DACL_SECURITY_INFORMATION, nil, nil, dacl, nil)
}
