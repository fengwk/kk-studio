package transport

import (
	"os"
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/native"

	"go.uber.org/goleak"
)

func TestMain(m *testing.M) {
	if len(os.Args) > 1 && os.Args[1] == "__native-helper" {
		os.Exit(native.HelperMain(os.Args[2:]))
	}
	goleak.VerifyTestMain(m)
}
