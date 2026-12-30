//go:build (!linux && !darwin && !windows) || android || ios

package card

import (
	"errors"
	"os"
)

// Go also matches the linux tag on Android and the darwin tag on iOS.
var errCardStorageUnsupported = errors.New("environment card storage is unsupported on this platform")

func makePrivateDirectory(string) error { return errCardStorageUnsupported }

func openCardFileForRead(string) (*os.File, error) { return nil, errCardStorageUnsupported }

func verifyPrivate(string, bool) error { return errCardStorageUnsupported }

func publishDirectory(string, string) error { return errCardStorageUnsupported }
