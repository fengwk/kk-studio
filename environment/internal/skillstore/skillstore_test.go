package skillstore

import (
	"archive/zip"
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"reflect"
	"runtime"
	"strings"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/protocol"
)

const (
	firstID  = 9007199254740993
	secondID = 9223372036854775807
)

type entry struct {
	name, content, comment string
	mode                   os.FileMode
}

func skillMD(name, description string) entry {
	return entry{name: "SKILL.md", content: "---\nname: " + name + "\ndescription: " + description + "\n---\n"}
}

func pack(t *testing.T, id int64, name string, entries ...entry) (*protocol.SkillPackage, []byte) {
	t.Helper()
	description := "New"
	if len(entries) > 0 {
		_, rest, ok := strings.Cut(entries[0].content, "description: ")
		if ok {
			description, _, _ = strings.Cut(rest, "\n")
		}
	}
	files := []entry{{name: "manifest.json", content: fmt.Sprintf(`{"name":%q,"description":"Package","skills":[{"name":%q,"description":%q,"path":"skills/0/SKILL.md"}]}`, name, name, description)}}
	for _, item := range entries {
		item.name = "skills/0/" + item.name
		files = append(files, item)
	}
	return zipPackage(t, id, name, files...)
}

func zipPackage(t *testing.T, id int64, name string, entries ...entry) (*protocol.SkillPackage, []byte) {
	t.Helper()
	var buffer bytes.Buffer
	writer := zip.NewWriter(&buffer)
	for _, entry := range entries {
		header := &zip.FileHeader{Name: entry.name, Comment: entry.comment, Method: zip.Deflate}
		if entry.mode != 0 {
			header.SetMode(entry.mode)
		}
		file, err := writer.CreateHeader(header)
		if err != nil {
			t.Fatal(err)
		}
		if _, err := file.Write([]byte(entry.content)); err != nil {
			t.Fatal(err)
		}
	}
	if err := writer.Close(); err != nil {
		t.Fatal(err)
	}
	digest := sha256.Sum256(buffer.Bytes())
	return &protocol.SkillPackage{Id: id, Sha256: hex.EncodeToString(digest[:]), Size: int64(buffer.Len()), Name: name}, buffer.Bytes()
}

func openStore(t *testing.T) (*Store, string) {
	t.Helper()
	card := t.TempDir()
	store, err := Open(card)
	if err != nil {
		t.Fatal(err)
	}
	return store, filepath.Join(card, "skills")
}

func install(t *testing.T, store *Store, id int64, name string, entries ...entry) *protocol.SkillPackage {
	t.Helper()
	pkg, archive := pack(t, id, name, entries...)
	if err := store.Install(t.Context(), pkg, archive); err != nil {
		t.Fatal(err)
	}
	return pkg
}

func assertNames(t *testing.T, directory string, want ...string) {
	t.Helper()
	entries, err := os.ReadDir(directory)
	if err != nil {
		t.Fatal(err)
	}
	names := []string{}
	for _, entry := range entries {
		names = append(names, entry.Name())
	}
	if fmt.Sprint(names) != fmt.Sprint(want) {
		t.Fatalf("%s contains %v, want %v", directory, names, want)
	}
}

func assertInstalled(t *testing.T, store *Store, want ...*protocol.SkillPackage) {
	t.Helper()
	got, err := store.Installed()
	if err != nil || fmt.Sprint(got) != fmt.Sprint(want) {
		t.Fatalf("installed = %v, %v; want %v", got, err, want)
	}
}

func TestInstallReplacesTheWholeDirectory(t *testing.T) {
	store, skills := openStore(t)
	assertInstalled(t, store)
	install(t, store, firstID, "review", skillMD("review", "Old"), entry{name: "old.txt", content: "old"})
	if err := os.WriteFile(filepath.Join(skills, "9007199254740993", "generated.log"), []byte("run"), 0o600); err != nil {
		t.Fatal(err)
	}
	pkg := install(t, store, firstID, "review", skillMD("review", "New"),
		entry{name: "scripts/run.sh", content: "#!/bin/sh\n", comment: "x"}, entry{name: "scripts/data.txt", content: "data"})

	assertNames(t, skills, "9007199254740993")
	assertNames(t, filepath.Join(skills, "9007199254740993"), ".kk-studio-skill.json", "manifest.json", "skills")
	assertInstalled(t, store, pkg)
	file, err := store.Read(firstID)
	if err != nil || file.Skills[0].Description != "New" || file.Skills[0].Path != filepath.Join(skills, "9007199254740993", "skills", "0", "SKILL.md") {
		t.Fatalf("Read = %+v, %v", file, err)
	}
	if runtime.GOOS != "windows" {
		for name, executable := range map[string]bool{"run.sh": true, "data.txt": false} {
			info, err := os.Stat(filepath.Join(skills, "9007199254740993", "skills", "0", "scripts", name))
			if err != nil || (info.Mode()&0o100 != 0) != executable {
				t.Errorf("%s mode = %v, %v; want executable %v", name, info.Mode(), err, executable)
			}
		}
	}
}

// Every rejected package leaves the previous version in place and no temporary directory.
func TestInstallFailureKeepsThePreviousVersion(t *testing.T) {
	md := skillMD("review", "New")
	many := []entry{md}
	for index := range maxEntries {
		many = append(many, entry{name: fmt.Sprintf("file-%d", index)})
	}
	for _, tc := range []struct {
		name    string
		entries []entry
		change  func(*protocol.SkillPackage, []byte)
		want    string
	}{
		{name: "digest", entries: []entry{md}, change: func(_ *protocol.SkillPackage, archive []byte) { archive[40] ^= 1 }, want: CodeDigestMismatch},
		{name: "size", entries: []entry{md}, change: func(pkg *protocol.SkillPackage, _ []byte) { pkg.Size++ }, want: CodeDigestMismatch},
		{name: "zero directory id", entries: []entry{md}, change: func(pkg *protocol.SkillPackage, _ []byte) { pkg.Id = 0 }, want: CodeInvalidPackage},
		{name: "negative directory id", entries: []entry{md}, change: func(pkg *protocol.SkillPackage, _ []byte) { pkg.Id = -1 }, want: CodeInvalidPackage},
		{name: "archive limit", entries: []entry{md}, change: func(pkg *protocol.SkillPackage, _ []byte) { pkg.Size = MaxArchiveBytes + 1 }, want: CodeInvalidPackage},
		{name: "parent path", entries: []entry{md, {name: "../escape"}}, want: CodeInvalidPackage},
		{name: "absolute path", entries: []entry{md, {name: "/escape"}}, want: CodeInvalidPackage},
		{name: "backslash", entries: []entry{md, {name: `a\b`}}, want: CodeInvalidPackage},
		{name: "drive", entries: []entry{md, {name: "C:/escape"}}, want: CodeInvalidPackage},
		{name: "symlink", entries: []entry{md, {name: "link", content: "/etc/passwd", mode: os.ModeSymlink | 0o777}}, want: CodeInvalidPackage},
		{name: "directory entry", entries: []entry{md, {name: "empty/"}}, want: CodeInvalidPackage},
		{name: "unknown comment", entries: []entry{md, {name: "a", comment: "y"}}, want: CodeInvalidPackage},
		{name: "duplicate", entries: []entry{md, {name: "a"}, {name: "a"}}, want: CodeInvalidPackage},
		{name: "case conflict", entries: []entry{md, {name: "Dir/a"}, {name: "dir/b"}}, want: CodeInvalidPackage},
		{name: "file under file", entries: []entry{md, {name: "a"}, {name: "a/b"}}, want: CodeInvalidPackage},
		{name: "file over directory", entries: []entry{md, {name: "a/b"}, {name: "a"}}, want: CodeInvalidPackage},
		{name: "reserved record", entries: []entry{md, {name: ".KK-studio-skill.json"}}, want: CodeInvalidPackage},
		{name: "skill entry limit", entries: many[:maxSkillEntries+1], want: CodePackageTooLarge},
		{name: "entry limit", entries: many, want: CodePackageTooLarge},
		{name: "unpacked limit", entries: []entry{md, {name: "big", content: strings.Repeat("\x00", maxSkillBytes)}}, want: CodePackageTooLarge},
		{name: "no SKILL.md", entries: []entry{{name: "nested/SKILL.md", content: md.content}}, want: CodeInvalidSkill},
		{name: "invalid SKILL.md", entries: []entry{{name: "SKILL.md", content: "no front matter"}}, want: CodeInvalidSkill},
		{name: "other name", entries: []entry{skillMD("other", "New")}, want: CodeNameMismatch},
	} {
		t.Run(tc.name, func(t *testing.T) {
			store, skills := openStore(t)
			previous := install(t, store, firstID, "review", skillMD("review", "Old"))
			pkg, archive := pack(t, firstID, "review", tc.entries...)
			if tc.change != nil {
				tc.change(pkg, archive)
			}
			if err := store.Install(t.Context(), pkg, archive); err == nil || Code(err) != tc.want {
				t.Fatalf("Install = %v, want code %s", err, tc.want)
			}
			assertNames(t, skills, "9007199254740993")
			assertInstalled(t, store, previous)
			if file, err := store.Read(firstID); err != nil || file.Skills[0].Description != "Old" {
				t.Fatalf("previous version = %+v, %v", file, err)
			}
		})
	}
}

// The declared size cannot be used to write more than the limit.
func TestInstallRejectsUnderstatedEntrySize(t *testing.T) {
	store, skills := openStore(t)
	pkg, archive := pack(t, firstID, "review", skillMD("review", "New"), entry{name: "data", content: strings.Repeat("a", 5000)})
	directory := bytes.LastIndex(archive, []byte("PK\x01\x02"))
	copy(archive[directory+24:directory+28], []byte{1, 0, 0, 0})
	digest := sha256.Sum256(archive)
	pkg.Sha256 = hex.EncodeToString(digest[:])
	if err := store.Install(t.Context(), pkg, archive); err == nil || Code(err) != CodeInvalidPackage {
		t.Fatalf("Install = %v, want %s", err, CodeInvalidPackage)
	}
	assertNames(t, skills)
}

func TestCanceledInstallLeavesNothing(t *testing.T) {
	store, skills := openStore(t)
	ctx, cancel := context.WithCancel(t.Context())
	cancel()
	pkg, archive := pack(t, firstID, "review", skillMD("review", "New"))
	if err := store.Install(ctx, pkg, archive); !errors.Is(err, context.Canceled) {
		t.Fatalf("Install = %v, want canceled", err)
	}
	assertNames(t, skills)
}

func TestInstalledOrdersNumericIDsAndIgnoresAliases(t *testing.T) {
	store, skills := openStore(t)
	large := install(t, store, firstID, "large", skillMD("large", "Large"))
	middle := install(t, store, 10, "middle", skillMD("middle", "Middle"))
	small := install(t, store, 2, "small", skillMD("small", "Small"))
	for _, alias := range []string{"010", "11111111-1111-4111-8111-111111111111"} {
		install(t, store, 11, "alias", skillMD("alias", "Alias"))
		if err := os.Rename(filepath.Join(skills, "11"), filepath.Join(skills, alias)); err != nil {
			t.Fatal(err)
		}
	}
	assertInstalled(t, store, small, middle, large)
}

func TestRetainDeletesEverythingElse(t *testing.T) {
	store, skills := openStore(t)
	kept := install(t, store, firstID, "kept", skillMD("kept", "Kept"))
	install(t, store, secondID, "removed", skillMD("removed", "Removed"))
	outside := filepath.Join(t.TempDir(), "outside")
	if err := os.WriteFile(outside, []byte("keep"), 0o600); err != nil {
		t.Fatal(err)
	}
	want := []string{"9007199254740993"}
	for path, body := range map[string]string{filepath.Join("9223372036854775807", "generated", "out.log"): "run", filepath.Join("manual", "SKILL.md"): "x"} {
		if err := os.MkdirAll(filepath.Dir(filepath.Join(skills, path)), 0o700); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(filepath.Join(skills, path), []byte(body), 0o600); err != nil {
			t.Fatal(err)
		}
	}
	if err := os.Symlink(outside, filepath.Join(skills, "9223372036854775807", "link")); err != nil && runtime.GOOS != "windows" {
		t.Fatal(err)
	}
	if failed, err := store.Retain(map[int64]struct{}{firstID: {}}); err != nil || failed != 0 {
		t.Fatalf("Retain = %d, %v", failed, err)
	}
	assertNames(t, skills, want...)
	assertInstalled(t, store, kept)
	if _, err := os.Stat(outside); err != nil {
		t.Fatalf("removal followed a link: %v", err)
	}
	if _, err := store.Read(secondID); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("removed skill Read = %v", err)
	}
}

func TestOpenDeletesInterruptedInstallations(t *testing.T) {
	store, skills := openStore(t)
	pkg := install(t, store, firstID, "review", skillMD("review", "Kept"))
	if err := os.MkdirAll(filepath.Join(skills, ".tmp-interrupted", "scripts"), 0o700); err != nil {
		t.Fatal(err)
	}
	store, err := Open(filepath.Dir(skills))
	if err != nil {
		t.Fatal(err)
	}
	assertNames(t, skills, "9007199254740993")
	assertInstalled(t, store, pkg)
}

// Build a complete staged directory with the same installer that writes the live one.
func prepareReplacement(t *testing.T, store *Store, skills string) (live, stage, old string) {
	t.Helper()
	install(t, store, firstID, "review", skillMD("review", "Old"))
	install(t, store, secondID, "review", skillMD("review", "New"))
	stage = filepath.Join(skills, ".tmp-new")
	if err := os.Rename(filepath.Join(skills, fmt.Sprint(secondID)), stage); err != nil {
		t.Fatal(err)
	}
	return filepath.Join(skills, fmt.Sprint(firstID)), stage, filepath.Join(skills, ".tmp-old")
}

func TestOpenAfterInterruptedReplacement(t *testing.T) {
	for _, phase := range []string{"between renames", "after publication"} {
		t.Run(phase, func(t *testing.T) {
			store, skills := openStore(t)
			live, stage, old := prepareReplacement(t, store, skills)
			if err := os.Rename(live, old); err != nil {
				t.Fatal(err)
			}
			if phase == "after publication" {
				if err := os.Rename(stage, live); err != nil {
					t.Fatal(err)
				}
			}
			store, err := Open(filepath.Dir(skills))
			if err != nil {
				t.Fatal(err)
			}
			pkg, archive := pack(t, firstID, "review", skillMD("review", "New"))
			if phase == "between renames" {
				assertNames(t, skills)
				assertInstalled(t, store)
				if _, err := store.Read(firstID); !errors.Is(err, os.ErrNotExist) {
					t.Fatalf("Read before reinstall = %v", err)
				}
				if err := store.Install(t.Context(), pkg, archive); err != nil {
					t.Fatal(err)
				}
			}
			assertNames(t, skills, fmt.Sprint(firstID))
			assertInstalled(t, store, pkg)
			if file, err := store.Read(firstID); err != nil || file.Name != "review" || file.Skills[0].Description != "New" {
				t.Fatalf("Read = %+v, %v", file, err)
			}
		})
	}
}

func TestIncompleteInstallationIsNotReported(t *testing.T) {
	for name, damage := range map[string]func(directory string) error{
		"no record": func(directory string) error { return os.Remove(filepath.Join(directory, recordName)) },
		"invalid record": func(directory string) error {
			return os.WriteFile(filepath.Join(directory, recordName), []byte("{}"), 0o600)
		},
		"no SKILL.md": func(directory string) error { return os.Remove(filepath.Join(directory, "skills", "0", "SKILL.md")) },
		"renamed skill": func(directory string) error {
			return os.WriteFile(filepath.Join(directory, "skills", "0", "SKILL.md"), []byte(skillMD("other", "Other").content), 0o600)
		},
	} {
		t.Run(name, func(t *testing.T) {
			store, skills := openStore(t)
			install(t, store, firstID, "review", skillMD("review", "Review"))
			if err := damage(filepath.Join(skills, "9007199254740993")); err != nil {
				t.Fatal(err)
			}
			assertInstalled(t, store)
			if _, err := store.Read(firstID); err == nil {
				t.Fatal("incomplete skill was readable")
			}
		})
	}
}

func TestLockIsExclusiveAndCancelable(t *testing.T) {
	store, _ := openStore(t)
	release, err := store.Lock(t.Context())
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(t.Context(), 20*time.Millisecond)
	defer cancel()
	if _, err := store.Lock(ctx); !errors.Is(err, context.DeadlineExceeded) {
		t.Fatalf("second Lock = %v, want deadline", err)
	}
	release()
	release, err = store.Lock(t.Context())
	if err != nil {
		t.Fatal(err)
	}
	release()
}

// synctest.Wait does not consider RWMutex waits durable. Observe Read itself
// by entry PC, not a signal before the call. This test runs non-parallel and
// has one reader. The snapshot proves entry, not the precise wait instruction.
func readInProgress() bool {
	entry := reflect.ValueOf((*Store).Read).Pointer()
	records := make([]runtime.StackRecord, runtime.NumGoroutine()+1)
	n, ok := runtime.GoroutineProfile(records)
	if !ok {
		return false
	}
	for i := range records[:n] {
		frames := runtime.CallersFrames(records[i].Stack())
		for {
			frame, more := frames.Next()
			if frame.Entry == entry {
				return true
			}
			if !more {
				break
			}
		}
	}
	return false
}

func TestReadDuringReplacement(t *testing.T) {
	store, skills := openStore(t)
	live, stage, old := prepareReplacement(t, store, skills)
	store.swap.Lock()
	if err := os.Rename(live, old); err != nil {
		store.swap.Unlock()
		t.Fatal(err)
	}
	finished := make(chan struct{})
	var readErr error
	defer func() {
		store.swap.Unlock()
		<-finished
		if readErr != nil {
			t.Error(readErr)
		}
	}()
	go func() {
		defer close(finished)
		file, err := store.Read(firstID)
		if err != nil || file.Name != "review" || file.Skills[0].Description != "New" || file.Skills[0].Path != filepath.Join(live, "skills", "0", "SKILL.md") {
			readErr = fmt.Errorf("Read during replacement = %+v, %v", file, err)
		}
	}()
	deadline := time.NewTimer(5 * time.Second)
	defer deadline.Stop()
	for !readInProgress() {
		select {
		case <-finished:
			t.Fatal("Read returned before publication")
		case <-deadline.C:
			t.Fatal("could not observe Store.Read during replacement")
		default:
			runtime.Gosched()
		}
	}
	if err := os.Rename(stage, live); err != nil {
		t.Fatal(err)
	}
}

func TestReadDuringRepeatedInstalls(t *testing.T) {
	store, _ := openStore(t)
	install(t, store, firstID, "review", skillMD("review", "Initial"))
	done := make(chan error, 1)
	stop := make(chan struct{})
	go func() {
		for {
			if _, err := store.Read(firstID); err != nil {
				done <- err
				return
			}
			select {
			case <-stop:
				done <- nil
				return
			default:
			}
		}
	}()
	defer func() {
		close(stop)
		if err := <-done; err != nil {
			t.Errorf("Read during replacement: %v", err)
		}
	}()
	for index := range 50 {
		install(t, store, firstID, "review", skillMD("review", fmt.Sprintf("Version %d", index)))
	}
}
