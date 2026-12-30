package card

import (
	"path/filepath"
	"testing"

	"golang.org/x/sys/windows"
)

func TestOpenCardWithInstallerDirectoryACLs(t *testing.T) {
	store := newTestStore(t)
	dir := createTestCard(t, store, testEnvironmentID, "Installer card")
	user, err := windows.GetCurrentProcessToken().GetTokenUser()
	if err != nil {
		t.Fatal(err)
	}
	sid := user.User.Sid.String()
	// Match New-PrivateAcl -Directory. Leave the private metadata/token DACLs intact.
	sd, err := windows.SecurityDescriptorFromString("O:" + sid + "D:P(A;OICI;FA;;;" + sid + ")")
	if err != nil {
		t.Fatal(err)
	}
	dacl, _, err := sd.DACL()
	if err != nil {
		t.Fatal(err)
	}
	for _, path := range []string{filepath.Dir(store.directory), store.directory, dir} {
		if err := windows.SetNamedSecurityInfo(path, windows.SE_FILE_OBJECT,
			windows.DACL_SECURITY_INFORMATION|windows.PROTECTED_DACL_SECURITY_INFORMATION, nil, nil, dacl, nil); err != nil {
			t.Fatal(err)
		}
	}
	card, err := store.Open(testDeploymentID + "." + testEnvironmentID)
	if err != nil {
		t.Fatalf("open card beneath installer ACLs: %v", err)
	}
	if err := card.Close(); err != nil {
		t.Fatal(err)
	}
}
