package executionipc

import (
	"os"
	"path/filepath"
	"reflect"
	"testing"
)

func TestEnvironmentPrependsExecutablePathAndOverrides(t *testing.T) {
	addr := "127.0.0.1:43210"
	handle, _, err := new(Registry).Issue(t.Context(), Identity{ExecutionID: 9007199254740993, ControlID: 9007199254740994, CWD: testCWD(t)})
	if err != nil {
		t.Fatal(err)
	}
	basePath := filepath.Join("existing", "path")
	dir := filepath.Join(t.TempDir(), "bin")
	got, err := Environment(addr, handle, filepath.Join(dir, "kk-cli"), basePath)
	if err != nil {
		t.Fatal(err)
	}
	want := []string{
		AddressEnv + "=" + addr,
		HandleEnv + "=" + handle,
		"PATH=" + dir + string(os.PathListSeparator) + basePath,
	}
	if !reflect.DeepEqual(got, want) {
		t.Fatal("execution environment overrides do not match")
	}
}
