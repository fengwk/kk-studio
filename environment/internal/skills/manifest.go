package skills

import (
	"bytes"
	"encoding/json"
	"errors"
	"io"
	"os"
	"path/filepath"
	"slices"
	"strings"
)

// ManifestEntry is one managed skill source record in skills.json.
type ManifestEntry struct {
	Name        string `json:"name"`
	Directory   string `json:"directory"`
	Repository  string `json:"repository"`
	Ref         string `json:"ref"`
	Path        string `json:"path"`
	Commit      string `json:"commit"`
	ContentHash string `json:"contentHash"`
}

type Manifest struct {
	Skills []ManifestEntry `json:"skills"`
}

type manifestState struct {
	exists  bool
	raw     []byte
	entries []ManifestEntry
	issues  []Item
	problem bool
}

func readManifestRaw(card *cardRoot) ([]byte, bool, error) {
	info, err := card.root.Lstat(manifestFileName)
	if errors.Is(err, os.ErrNotExist) {
		return nil, false, nil
	}
	if err != nil {
		return nil, false, internalError("could not inspect skills.json", err)
	}
	if !info.Mode().IsRegular() || info.Mode()&os.ModeSymlink != 0 {
		return nil, false, fail("MANIFEST_INVALID", 409, "skills.json is not a regular file")
	}
	if info.Size() > maxManifestBytes {
		return nil, false, fail("MANIFEST_INVALID", 409, "skills.json exceeds %d bytes", maxManifestBytes)
	}
	handle, err := card.root.OpenFile(manifestFileName, os.O_RDONLY, 0)
	if err != nil {
		return nil, false, internalError("could not read skills.json", err)
	}
	defer handle.Close()
	stat, err := handle.Stat()
	if err != nil {
		return nil, false, internalError("could not read skills.json", err)
	}
	if !stat.Mode().IsRegular() || stat.Size() != info.Size() {
		return nil, false, fail("MANIFEST_INVALID", 409, "skills.json changed during read")
	}
	data, err := io.ReadAll(io.LimitReader(handle, maxManifestBytes+1))
	if err != nil {
		return nil, false, internalError("could not read skills.json", err)
	}
	if len(data) > maxManifestBytes {
		return nil, false, fail("MANIFEST_INVALID", 409, "skills.json exceeds %d bytes", maxManifestBytes)
	}
	return data, true, nil
}

func readManifest(card *cardRoot) (*manifestState, error) {
	raw, exists, err := readManifestRaw(card)
	if err != nil {
		return nil, err
	}
	state := &manifestState{exists: exists, raw: raw}
	if !exists {
		return state, nil
	}
	if !json.Valid(raw) {
		return nil, fail("MANIFEST_INVALID", 409, "skills.json is not valid JSON")
	}
	decoder := json.NewDecoder(bytes.NewReader(raw))
	decoder.DisallowUnknownFields()
	var top struct {
		Skills *[]json.RawMessage `json:"skills"`
	}
	if err := decoder.Decode(&top); err != nil || top.Skills == nil {
		return nil, fail("MANIFEST_INVALID", 409, "skills.json has an invalid structure")
	}
	var extra any
	if err := decoder.Decode(&extra); !errors.Is(err, io.EOF) {
		return nil, fail("MANIFEST_INVALID", 409, "skills.json must contain one JSON object")
	}
	if len(*top.Skills) > maxSkills {
		return nil, fail("MANIFEST_INVALID", 409, "skills.json contains too many entries")
	}
	seenNames := map[string]int{}
	seenDirs := map[string]int{}
	duplicateIndex := map[int]bool{}
	for _, rawEntry := range *top.Skills {
		entry, ok := decodeManifestEntry(rawEntry)
		if !ok {
			state.problem = true
			state.issues = append(state.issues, invalidManifestItem(rawEntry))
			continue
		}
		if index, duplicate := seenNames[entry.Name]; duplicate {
			duplicateIndex[index] = true
			duplicateIndex[len(state.entries)] = true
		}
		if index, duplicate := seenDirs[entry.Directory]; duplicate {
			duplicateIndex[index] = true
			duplicateIndex[len(state.entries)] = true
		}
		seenNames[entry.Name] = len(state.entries)
		seenDirs[entry.Directory] = len(state.entries)
		state.entries = append(state.entries, entry)
	}
	if len(duplicateIndex) > 0 {
		state.problem = true
		filtered := state.entries[:0]
		for index, entry := range state.entries {
			if duplicateIndex[index] {
				state.issues = append(state.issues, itemFromManifestEntry(entry, statusInvalid))
				continue
			}
			filtered = append(filtered, entry)
		}
		state.entries = filtered
	}
	if len(state.issues) > 0 {
		state.problem = true
	}
	return state, nil
}

func decodeManifestEntry(raw json.RawMessage) (ManifestEntry, bool) {
	decoder := json.NewDecoder(bytes.NewReader(raw))
	decoder.DisallowUnknownFields()
	var entry ManifestEntry
	if err := decoder.Decode(&entry); err != nil {
		return ManifestEntry{}, false
	}
	var extra any
	if err := decoder.Decode(&extra); !errors.Is(err, io.EOF) {
		return ManifestEntry{}, false
	}
	if !validManifestEntry(entry) {
		return ManifestEntry{}, false
	}
	return entry, true
}

func validManifestEntry(entry ManifestEntry) bool {
	if validateSkillName(entry.Name) != nil || validateDirectoryName(entry.Directory) != nil {
		return false
	}
	canonical, err := normalizeRepository(entry.Repository)
	if err != nil || canonical != entry.Repository {
		return false
	}
	if validateFullRef(entry.Ref) != nil {
		return false
	}
	if validateSourcePath(entry.Path) != nil {
		return false
	}
	if !validCommit(entry.Commit) || !validContentHash(entry.ContentHash) {
		return false
	}
	return true
}

func invalidManifestItem(raw json.RawMessage) Item {
	var fields map[string]json.RawMessage
	_ = json.Unmarshal(raw, &fields)
	item := Item{Status: statusInvalid}
	readString := func(key string) string {
		var value string
		if rawValue, ok := fields[key]; ok && json.Unmarshal(rawValue, &value) == nil {
			return value
		}
		return ""
	}
	item.Name = readString("name")
	if item.Name == "" {
		item.Name = readString("directory")
	}
	if item.Name == "" {
		item.Name = "invalid"
	}
	item.Repository = readString("repository")
	item.Ref = readString("ref")
	item.Path = readString("path")
	item.Commit = readString("commit")
	item.ContentHash = readString("contentHash")
	return item
}

func itemFromManifestEntry(entry ManifestEntry, status string) Item {
	return Item{
		Name:        entry.Name,
		Repository:  entry.Repository,
		Ref:         entry.Ref,
		Path:        entry.Path,
		Commit:      entry.Commit,
		ContentHash: entry.ContentHash,
		Status:      status,
	}
}

func encodeManifest(entries []ManifestEntry) ([]byte, error) {
	sorted := append([]ManifestEntry(nil), entries...)
	slices.SortFunc(sorted, func(a, b ManifestEntry) int {
		if cmp := strings.Compare(a.Name, b.Name); cmp != 0 {
			return cmp
		}
		return strings.Compare(a.Directory, b.Directory)
	})
	if sorted == nil {
		sorted = []ManifestEntry{}
	}
	data, err := json.MarshalIndent(Manifest{Skills: sorted}, "", "  ")
	if err != nil {
		return nil, err
	}
	return append(data, '\n'), nil
}

// writeManifestAtomic publishes a new manifest using a same-filesystem rename.
func writeManifestAtomic(card *cardRoot, data []byte) error {
	if err := ensureRealDir(card.root, localPath(txnDirName), 0o700); err != nil {
		return err
	}
	tmp := localPath(txnDirName + "/manifest.tmp-" + newSkillDirectoryName())
	handle, err := card.root.OpenFile(tmp, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0o600)
	if err != nil {
		return internalError("could not create temporary manifest", err)
	}
	if _, err := handle.Write(data); err != nil {
		_ = handle.Close()
		_ = card.root.Remove(tmp)
		return internalError("could not write temporary manifest", err)
	}
	if err := handle.Sync(); err != nil {
		_ = handle.Close()
		_ = card.root.Remove(tmp)
		return internalError("could not sync temporary manifest", err)
	}
	if err := handle.Close(); err != nil {
		_ = card.root.Remove(tmp)
		return internalError("could not close temporary manifest", err)
	}
	if err := card.root.Rename(tmp, manifestFileName); err != nil {
		_ = card.root.Remove(tmp)
		return internalError("could not publish manifest", err)
	}
	syncRoot(card.root)
	return nil
}

func syncRoot(root *os.Root) {
	handle, err := root.Open(".")
	if err != nil {
		return
	}
	_ = handle.Sync()
	_ = handle.Close()
}

// diskStatus inspects one managed skill directory against its manifest entry.
func inspectManagedEntry(card *cardRoot, entry ManifestEntry) Item {
	item := itemFromManifestEntry(entry, statusInstalled)
	dirRel := localPath(skillsDirName + "/" + entry.Directory)
	info, err := card.root.Lstat(dirRel)
	if errors.Is(err, os.ErrNotExist) {
		item.Status = statusMissing
		return item
	}
	if err != nil || !info.IsDir() || info.Mode()&os.ModeSymlink != 0 {
		item.Status = statusInvalid
		return item
	}
	data, present, err := readSkillFile(card.root, localPath(skillsDirName+"/"+entry.Directory+"/SKILL.md"))
	if errors.Is(err, os.ErrNotExist) || (!present && err == nil) {
		item.Status = statusMissing
		return item
	}
	if err != nil {
		item.Status = statusInvalid
		return item
	}
	name, description, err := parseSkillMetadata(data)
	if err != nil {
		item.Status = statusInvalid
		return item
	}
	item.Description = description
	if name != entry.Name {
		item.Status = statusInvalid
		return item
	}
	hash, _, err := hashDirectoryPath(filepath.Join(card.path, dirRel))
	if err != nil {
		if errors.Is(err, errSkillLimit) {
			item.Status = statusInvalid
			return item
		}
		item.Status = statusInvalid
		return item
	}
	if hash != entry.ContentHash {
		item.Status = statusModified
		return item
	}
	item.Status = statusInstalled
	return item
}
