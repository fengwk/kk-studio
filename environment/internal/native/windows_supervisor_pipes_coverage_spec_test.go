//go:build windows

package native

import (
	"errors"
	"os"
	"strconv"
	"testing"

	"golang.org/x/sys/windows"
)

type failingWindowsPipeAPI struct {
	nativeWindowsPipeAPI
	createCount int
	failCreate  int
	setErr      error
	wrapFile    bool
	files       []*os.File
	pairs       [][2]windows.Handle
	closed      map[windows.Handle]int
	closeErr    error
}

func (api *failingWindowsPipeAPI) CreatePipe(readHandle, writeHandle *windows.Handle, attributes *windows.SecurityAttributes, size uint32) error {
	api.createCount++
	if api.createCount == api.failCreate {
		return errors.New("injected pipe creation failure")
	}
	if err := api.nativeWindowsPipeAPI.CreatePipe(readHandle, writeHandle, attributes, size); err != nil {
		return err
	}
	api.pairs = append(api.pairs, [2]windows.Handle{*readHandle, *writeHandle})
	return nil
}

func (api *failingWindowsPipeAPI) CloseHandle(handle windows.Handle) error {
	if api.closed == nil {
		api.closed = make(map[windows.Handle]int)
	}
	api.closed[handle]++
	if api.closed[handle] > 1 {
		return errors.New("duplicate handle close")
	}
	err := api.nativeWindowsPipeAPI.CloseHandle(handle)
	api.closeErr = errors.Join(api.closeErr, err)
	return err
}

func (api *failingWindowsPipeAPI) SetHandleInformation(handle windows.Handle, mask, flags uint32) error {
	if api.setErr != nil {
		return api.setErr
	}
	return api.nativeWindowsPipeAPI.SetHandleInformation(handle, mask, flags)
}

func (api *failingWindowsPipeAPI) NewFile(handle uintptr, name string) *os.File {
	if !api.wrapFile {
		return nil
	}
	file := api.nativeWindowsPipeAPI.NewFile(handle, name)
	if file != nil {
		api.files = append(api.files, file)
	}
	return file
}

// TestWindowsHelperPipes_PartialCreationFailures checks each startup failure closes previously acquired handles.
func TestWindowsHelperPipes_PartialCreationFailures(t *testing.T) {
	for failAt := 1; failAt <= 4; failAt++ {
		t.Run(strconv.Itoa(failAt), func(t *testing.T) {
			api := &failingWindowsPipeAPI{failCreate: failAt, wrapFile: true}
			pipes, err := createWindowsHelperPipesWithAPI(api)
			if pipes != nil || err == nil || api.closeErr != nil {
				t.Fatalf("pipe creation result = %#v, %v, close error = %v", pipes, err, api.closeErr)
			}
			if len(api.files) != failAt-1 || len(api.closed) != failAt-1 {
				t.Fatalf("wrapped parents = %d, closed children = %d, want %d each", len(api.files), len(api.closed), failAt-1)
			}
			for i, file := range api.files {
				if windows.Handle(file.Fd()) != windows.InvalidHandle {
					t.Fatalf("parent %d remains open", i)
				}
				child := api.pairs[i][0]
				if i >= 2 { // Output pipes inherit the write end.
					child = api.pairs[i][1]
				}
				if api.closed[child] != 1 {
					t.Fatalf("pipe %d: child closed %d times", i, api.closed[child])
				}
			}
		})
	}
}

// TestWindowsPipe_ClosesBothHandlesAfterConfigurationOrWrappingFailure checks both pre-publication cleanup paths.
func TestWindowsPipe_ClosesBothHandlesAfterConfigurationOrWrappingFailure(t *testing.T) {
	for _, test := range []struct {
		name string
		api  *failingWindowsPipeAPI
	}{
		{name: "handle configuration", api: &failingWindowsPipeAPI{setErr: errors.New("injected handle configuration failure")}},
		{name: "file wrapping", api: &failingWindowsPipeAPI{}},
	} {
		t.Run(test.name, func(t *testing.T) {
			file, child, err := windowsPipeWithAPI(true, test.api)
			if file != nil || child != 0 || err == nil {
				t.Fatalf("pipe result = %v, %d, %v", file, child, err)
			}
			if len(test.api.pairs) != 1 || len(test.api.closed) != 2 || test.api.closeErr != nil {
				t.Fatalf("created %v, closed %v, error %v", test.api.pairs, test.api.closed, test.api.closeErr)
			}
			for _, handle := range test.api.pairs[0] {
				if test.api.closed[handle] != 1 {
					t.Fatalf("handle %v closed %d times", handle, test.api.closed[handle])
				}
			}
		})
	}
}
