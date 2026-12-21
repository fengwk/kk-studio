package skills

import (
	"context"
	"errors"
	"io"
	"os"
	"path/filepath"
	"slices"
	"strconv"
	"strings"

	"github.com/fengwk/kk-studio/environment/internal/skillset"
	"github.com/fengwk/kk-studio/environment/internal/uuid"
)

func newWorkDir(card *cardRoot) (workRel, workAbs string, cleanup func(), err error) {
	if err := ensureRealDir(card.root, localPath(workSkillsDirName), 0o700); err != nil {
		return "", "", nil, err
	}
	workRel = workSkillsDirName + "/" + uuid.New()
	if err := card.root.Mkdir(localPath(workRel), 0o700); err != nil {
		return "", "", nil, internalError("could not create skill operation directory", err)
	}
	workAbs = filepath.Join(card.path, localPath(workRel))
	cleanup = func() {
		_ = card.root.RemoveAll(localPath(workRel))
	}
	return workRel, workAbs, cleanup, nil
}

func sortResultItems(items []Item) {
	slices.SortFunc(items, func(a, b Item) int {
		if cmp := strings.Compare(a.Name, b.Name); cmp != 0 {
			return cmp
		}
		if cmp := strings.Compare(a.Status, b.Status); cmp != 0 {
			return cmp
		}
		if cmp := strings.Compare(a.Path, b.Path); cmp != 0 {
			return cmp
		}
		if cmp := strings.Compare(a.Repository, b.Repository); cmp != 0 {
			return cmp
		}
		return strings.Compare(a.Commit, b.Commit)
	})
}

func findCandidate(source *sourceRepo, path, name string) *candidate {
	for _, current := range source.candidates {
		if current.path == path && current.name == name {
			return current
		}
	}
	return nil
}

func findEntry(entries []ManifestEntry, name string) (ManifestEntry, bool) {
	for _, entry := range entries {
		if entry.Name == name {
			return entry, true
		}
	}
	return ManifestEntry{}, false
}

func selectCandidates(candidates []*candidate, names, patterns []string) ([]*candidate, error) {
	byName := make(map[string]*candidate, len(candidates))
	for _, candidate := range candidates {
		byName[candidate.name] = candidate
	}
	selected := make(map[string]*candidate)
	if len(names) == 0 && len(patterns) == 0 {
		for _, candidate := range candidates {
			selected[candidate.name] = candidate
		}
	}
	for _, name := range names {
		candidate, ok := byName[name]
		if !ok {
			return nil, fail("SKILL_NOT_FOUND", 404, "skill %q was not found in the source", name)
		}
		selected[candidate.name] = candidate
	}
	for _, candidate := range candidates {
		for _, pattern := range patterns {
			if matchPattern(pattern, candidate.name) {
				selected[candidate.name] = candidate
				break
			}
		}
	}
	result := make([]*candidate, 0, len(selected))
	for _, candidate := range selected {
		result = append(result, candidate)
	}
	slices.SortFunc(result, func(a, b *candidate) int { return strings.Compare(a.path, b.path) })
	return result, nil
}

// ScanCard serializes context discovery with publication and recovers an
// interrupted swap before the first turn, even if nobody opened the UI.
func ScanCard(ctx context.Context, root string) ([]skillset.File, error) {
	card, err := openCard(root)
	if Code(err) == "CARD_NOT_FOUND" {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	defer card.close()
	var files []skillset.File
	err = withCardLock(ctx, card, func() error {
		var scanErr error
		files, scanErr = skillset.Scan(filepath.Join(card.path, skillsDirName))
		return scanErr
	})
	return files, err
}

func executeList(ctx context.Context, card *cardRoot) (Result, error) {
	var result Result
	err := withCardLock(ctx, card, func() error {
		state, err := readManifest(card)
		if err != nil {
			return err
		}
		items := make([]Item, 0, len(state.entries)+len(state.issues))
		managedDirs := make(map[string]struct{}, len(state.entries))
		seenNames := make(map[string]struct{}, len(state.entries))
		for _, entry := range state.entries {
			managedDirs[entry.Directory] = struct{}{}
			seenNames[entry.Name] = struct{}{}
			items = append(items, inspectManagedEntry(card, entry))
		}
		items = append(items, state.issues...)
		local, err := scanLocalSkills(card, managedDirs, seenNames)
		if err != nil {
			return err
		}
		items = append(items, local...)
		sortResultItems(items)
		result = Result{Items: items}
		return nil
	})
	return result, err
}

func scanLocalSkills(card *cardRoot, managedDirs, knownNames map[string]struct{}) ([]Item, error) {
	seenNames := make(map[string]struct{}, len(knownNames))
	for name := range knownNames {
		seenNames[name] = struct{}{}
	}
	info, err := card.root.Lstat(localPath(skillsDirName))
	if errors.Is(err, os.ErrNotExist) {
		return nil, nil
	}
	if err != nil {
		return nil, internalError("could not inspect skills directory", err)
	}
	if !info.IsDir() || info.Mode()&os.ModeSymlink != 0 {
		return nil, fail("CARD_INVALID", 409, "skills path is not a real directory")
	}
	dir, err := card.root.Open(localPath(skillsDirName))
	if err != nil {
		return nil, internalError("could not open skills directory", err)
	}
	entries, readErr := dir.ReadDir(maxSkillEntries + 1)
	closeErr := dir.Close()
	if readErr != nil && !errors.Is(readErr, io.EOF) {
		return nil, internalError("could not read skills directory", readErr)
	}
	if closeErr != nil {
		return nil, internalError("could not close skills directory", closeErr)
	}
	if len(entries) > maxSkillEntries {
		return nil, fail("LIMIT_EXCEEDED", 413, "skills directory exceeds %d entries", maxSkillEntries)
	}
	slices.SortFunc(entries, func(a, b os.DirEntry) int { return strings.Compare(a.Name(), b.Name()) })
	items := make([]Item, 0)
	invalid := func(name string) {
		items = append(items, Item{Name: name, Status: StatusInvalid})
	}
	validCount := 0
	for _, entry := range entries {
		name := entry.Name()
		if ignoredForHash(name) {
			continue
		}
		dirRel := localPath(skillsDirName + "/" + name)
		entryInfo, err := card.root.Lstat(dirRel)
		if err != nil {
			return nil, internalError("could not inspect skill directory entry", err)
		}
		if entryInfo.Mode()&os.ModeSymlink != 0 || !entryInfo.IsDir() {
			invalid(name)
			continue
		}
		if _, managed := managedDirs[name]; managed {
			continue
		}
		if validateComponent(name) != nil {
			invalid(name)
			continue
		}
		data, present, err := readSkillFile(card.root, localPath(skillsDirName+"/"+name+"/SKILL.md"))
		if errors.Is(err, os.ErrNotExist) || (!present && err == nil) {
			continue
		}
		if err != nil {
			invalid(name)
			continue
		}
		file, err := skillset.Parse(data)
		if err != nil {
			invalid(name)
			continue
		}
		skillName, description := file.Name, file.Description
		if _, duplicate := seenNames[skillName]; duplicate {
			items = append(items, Item{Name: skillName, Description: description, Status: StatusInvalid})
			continue
		}
		validCount++
		if validCount > maxSkills {
			return nil, fail("LIMIT_EXCEEDED", 413, "skills directory exceeds %d valid skills", maxSkills)
		}
		seenNames[skillName] = struct{}{}
		items = append(items, Item{Name: skillName, Description: description, Status: StatusLocal})
	}
	return items, nil
}

func executeDiscover(ctx context.Context, card *cardRoot, req Request) (Result, error) {
	repository, err := normalizeRepository(req.Repository)
	if err != nil {
		return Result{}, err
	}
	ctx, cancel := context.WithTimeout(ctx, previewTimeout)
	defer cancel()
	_, workAbs, cleanup, err := newWorkDir(card)
	if err != nil {
		return Result{}, err
	}
	defer cleanup()
	source, err := fetchSource(ctx, repository, req.Ref, "", filepath.Join(workAbs, "repo"))
	if err != nil {
		return Result{}, err
	}
	selected, err := selectCandidates(source.candidates, req.Names, req.Patterns)
	if err != nil {
		return Result{}, err
	}
	items := make([]Item, 0, len(selected))
	for _, candidate := range selected {
		items = append(items, Item{
			Name:        candidate.name,
			Description: candidate.description,
			Repository:  source.repository,
			Ref:         source.ref,
			Path:        candidate.path,
			Commit:      source.commit,
			Status:      StatusAvailable,
		})
	}
	return Result{Items: items}, nil
}

func executeCheck(ctx context.Context, card *cardRoot, req Request) (Result, error) {
	ctx, cancel := context.WithTimeout(ctx, previewTimeout)
	defer cancel()
	var entries []ManifestEntry
	var entryItems []Item
	var issueItems []Item
	err := withCardLock(ctx, card, func() error {
		state, err := readManifest(card)
		if err != nil {
			return err
		}
		byName := make(map[string]ManifestEntry, len(state.entries))
		for _, entry := range state.entries {
			byName[entry.Name] = entry
		}
		if len(req.Names) == 0 {
			for _, entry := range state.entries {
				entries = append(entries, entry)
				entryItems = append(entryItems, inspectManagedEntry(card, entry))
			}
			issueItems = append(issueItems, state.issues...)
			return nil
		}
		for _, name := range req.Names {
			if entry, ok := byName[name]; ok {
				entries = append(entries, entry)
				entryItems = append(entryItems, inspectManagedEntry(card, entry))
				continue
			}
			found := false
			for _, issue := range state.issues {
				if issue.Name == name {
					issueItems = append(issueItems, issue)
					found = true
					break
				}
			}
			if !found {
				return fail("SKILL_NOT_FOUND", 404, "managed skill %q was not found", name)
			}
		}
		return nil
	})
	if err != nil {
		return Result{}, err
	}

	workRel, workAbs, cleanup, err := newWorkDir(card)
	if err != nil {
		return Result{}, err
	}
	defer cleanup()

	type group struct {
		repository string
		ref        string
		targets    []int
	}
	groups := make(map[string]*group)
	order := make([]string, 0)
	for index := range entries {
		if entryItems[index].Status != StatusInstalled {
			continue
		}
		key := entries[index].Repository + "\x00" + entries[index].Ref
		g := groups[key]
		if g == nil {
			g = &group{repository: entries[index].Repository, ref: entries[index].Ref}
			groups[key] = g
			order = append(order, key)
		}
		g.targets = append(g.targets, index)
	}
	for sourceIndex, key := range order {
		g := groups[key]
		source, err := fetchSource(ctx, g.repository, g.ref, "", filepath.Join(workAbs, "repo-"+strconv.Itoa(sourceIndex)))
		if err != nil {
			return Result{}, err
		}
		for _, index := range g.targets {
			entry := entries[index]
			candidate := findCandidate(source, entry.Path, entry.Name)
			if candidate == nil {
				return Result{}, fail("SOURCE_CHANGED", 409, "skill %q is not present at the target commit", entry.Name)
			}
			stageRel := workRel + "/stage-" + strconv.Itoa(index)
			hash, err := extractCandidate(card, source, candidate, stageRel)
			if err != nil {
				return Result{}, err
			}
			_ = card.root.RemoveAll(localPath(stageRel))
			entryItems[index].TargetCommit = source.commit
			if source.commit == entry.Commit && hash == entry.ContentHash {
				entryItems[index].Status = StatusCurrent
			} else {
				entryItems[index].Status = StatusUpdate
			}
		}
	}
	items := append(append([]Item(nil), entryItems...), issueItems...)
	sortResultItems(items)
	return Result{Items: items}, nil
}

func executeAdd(ctx context.Context, card *cardRoot, req Request) (Result, error) {
	repository, err := normalizeRepository(req.Repository)
	if err != nil {
		return Result{}, err
	}
	if err := withCardLock(ctx, card, func() error {
		state, err := readManifest(card)
		if err != nil {
			return err
		}
		if state.problem {
			return fail("MANIFEST_INVALID", 409, "skills.json contains invalid entries")
		}
		return nil
	}); err != nil {
		return Result{}, err
	}
	ctx, cancel := context.WithTimeout(ctx, writeTimeout)
	defer cancel()
	workRel, workAbs, cleanup, err := newWorkDir(card)
	if err != nil {
		return Result{}, err
	}
	defer cleanup()
	source, err := fetchSource(ctx, repository, req.Ref, req.Commit, filepath.Join(workAbs, "repo"))
	if err != nil {
		return Result{}, err
	}
	selected, err := selectCandidates(source.candidates, req.Names, req.Patterns)
	if err != nil {
		return Result{}, err
	}
	if len(selected) == 0 {
		return Result{}, fail("SKILL_NOT_FOUND", 404, "no skills matched the request")
	}
	if len(selected) > maxAddSkills {
		return Result{}, fail("LIMIT_EXCEEDED", 413, "a single operation can install at most %d skills", maxAddSkills)
	}
	type staged struct {
		candidate *candidate
		stageRel  string
		hash      string
	}
	stagedSkills := make([]staged, 0, len(selected))
	for index, candidate := range selected {
		stageRel := workRel + "/stage-" + strconv.Itoa(index)
		hash, err := extractCandidate(card, source, candidate, stageRel)
		if err != nil {
			return Result{}, err
		}
		stagedSkills = append(stagedSkills, staged{candidate: candidate, stageRel: stageRel, hash: hash})
	}
	var result Result
	err = withCardLock(ctx, card, func() error {
		state, err := readManifest(card)
		if err != nil {
			return err
		}
		if state.problem {
			return fail("MANIFEST_INVALID", 409, "skills.json contains invalid entries")
		}
		existingNames := make(map[string]struct{}, len(state.entries))
		existingDirs := make(map[string]struct{}, len(state.entries))
		for _, entry := range state.entries {
			existingNames[entry.Name] = struct{}{}
			existingDirs[entry.Directory] = struct{}{}
		}
		localItems, err := scanLocalSkills(card, existingDirs, existingNames)
		if err != nil {
			return err
		}
		localCount := 0
		for _, item := range localItems {
			if item.Status == StatusLocal {
				localCount++
				existingNames[item.Name] = struct{}{}
			}
		}
		for _, item := range stagedSkills {
			if _, conflict := existingNames[item.candidate.name]; conflict {
				return fail("SKILL_EXISTS", 409, "a skill named %q already exists in this environment", item.candidate.name)
			}
		}
		if len(state.entries)+localCount+len(stagedSkills) > maxSkills {
			return fail("LIMIT_EXCEEDED", 413, "this environment would exceed %d active skills", maxSkills)
		}
		for _, item := range stagedSkills {
			directory := ""
			for attempt := 0; attempt < 8; attempt++ {
				candidateDir := newSkillDirectoryName()
				if _, used := existingDirs[candidateDir]; used {
					continue
				}
				if _, err := card.root.Lstat(localPath(skillsDirName + "/" + candidateDir)); err == nil {
					continue
				} else if !errors.Is(err, os.ErrNotExist) {
					return internalError("could not inspect skill directory", err)
				}
				directory = candidateDir
				break
			}
			if directory == "" {
				return fail("INTERNAL", 500, "could not allocate a skill directory")
			}
			existingDirs[directory] = struct{}{}
			entry := ManifestEntry{
				Name:        item.candidate.name,
				Directory:   directory,
				Repository:  source.repository,
				Ref:         source.ref,
				Path:        item.candidate.path,
				Commit:      source.commit,
				ContentHash: item.hash,
			}
			current, err := readManifest(card)
			if err != nil {
				return err
			}
			after := append(append([]ManifestEntry(nil), current.entries...), entry)
			if err := commitSkill(card, commitRequest{
				operation:   "add",
				directory:   directory,
				stageRel:    item.stageRel,
				hasOld:      false,
				hasNew:      true,
				newHash:     item.hash,
				after:       after,
				beforeRaw:   current.raw,
				beforeExist: current.exists,
			}); err != nil {
				return err
			}
			existingNames[entry.Name] = struct{}{}
			result.Items = append(result.Items, Item{
				Name:        entry.Name,
				Description: item.candidate.description,
				Repository:  entry.Repository,
				Ref:         entry.Ref,
				Path:        entry.Path,
				Commit:      entry.Commit,
				ContentHash: entry.ContentHash,
				Status:      StatusInstalled,
			})
		}
		return nil
	})
	if err != nil {
		return Result{}, err
	}
	sortResultItems(result.Items)
	return result, nil
}

func sameManifestEntry(a, b ManifestEntry) bool {
	return a.Name == b.Name && a.Directory == b.Directory && a.Repository == b.Repository &&
		a.Ref == b.Ref && a.Path == b.Path && a.Commit == b.Commit && a.ContentHash == b.ContentHash
}

func refMatches(input, manifestRef string) bool {
	if input == manifestRef {
		return true
	}
	return manifestRef == "refs/heads/"+input || manifestRef == "refs/tags/"+input
}

func executeUpdate(ctx context.Context, card *cardRoot, req Request) (Result, error) {
	name := req.Names[0]
	expectedHash := req.Expected[name]
	var snapshot ManifestEntry
	err := withCardLock(ctx, card, func() error {
		state, err := readManifest(card)
		if err != nil {
			return err
		}
		if state.problem {
			return fail("MANIFEST_INVALID", 409, "skills.json contains invalid entries")
		}
		var found bool
		snapshot, found = findEntry(state.entries, name)
		if !found {
			return fail("SKILL_NOT_FOUND", 404, "managed skill %q was not found", name)
		}
		if req.Repository != "" {
			repository, err := normalizeRepository(req.Repository)
			if err != nil {
				return err
			}
			if repository != snapshot.Repository {
				return fail("CONFLICT", 409, "repository does not match the installed source")
			}
		}
		if req.Ref != "" && !refMatches(req.Ref, snapshot.Ref) {
			return fail("CONFLICT", 409, "ref does not match the installed source")
		}
		if expectedHash != snapshot.ContentHash {
			return fail("EXPECTED_MISMATCH", 409, "the installed skill content hash does not match expected")
		}
		disk := inspectManagedEntry(card, snapshot)
		switch disk.Status {
		case StatusMissing:
			return fail("SKILL_MISSING", 409, "the installed skill directory is missing")
		case StatusModified:
			return fail("SKILL_MODIFIED", 409, "the installed skill has local modifications")
		case StatusInstalled:
			return nil
		default:
			return fail("SKILL_INVALID", 409, "the installed skill is invalid")
		}
	})
	if err != nil {
		return Result{}, err
	}
	ctx, cancel := context.WithTimeout(ctx, writeTimeout)
	defer cancel()
	workRel, workAbs, cleanup, err := newWorkDir(card)
	if err != nil {
		return Result{}, err
	}
	defer cleanup()
	source, err := fetchSource(ctx, snapshot.Repository, snapshot.Ref, req.Commit, filepath.Join(workAbs, "repo"))
	if err != nil {
		return Result{}, err
	}
	candidate := findCandidate(source, snapshot.Path, snapshot.Name)
	if candidate == nil {
		return Result{}, fail("SOURCE_CHANGED", 409, "skill %q at %s is not present at the target commit", snapshot.Name, snapshot.Path)
	}
	stageRel := workRel + "/stage"
	newHash, err := extractCandidate(card, source, candidate, stageRel)
	if err != nil {
		return Result{}, err
	}
	if req.Commit == snapshot.Commit && newHash == snapshot.ContentHash {
		return Result{Items: []Item{{
			Name:        snapshot.Name,
			Description: candidate.description,
			Repository:  snapshot.Repository,
			Ref:         snapshot.Ref,
			Path:        snapshot.Path,
			Commit:      snapshot.Commit,
			ContentHash: snapshot.ContentHash,
			Status:      StatusCurrent,
		}}}, nil
	}
	var result Result
	err = withCardLock(ctx, card, func() error {
		state, err := readManifest(card)
		if err != nil {
			return err
		}
		if state.problem {
			return fail("MANIFEST_INVALID", 409, "skills.json contains invalid entries")
		}
		current, found := findEntry(state.entries, name)
		if !found {
			return fail("SKILL_NOT_FOUND", 404, "managed skill %q was not found", name)
		}
		if !sameManifestEntry(current, snapshot) {
			return fail("EXPECTED_MISMATCH", 409, "the installed skill changed during update")
		}
		if expectedHash != current.ContentHash {
			return fail("EXPECTED_MISMATCH", 409, "the installed skill content hash does not match expected")
		}
		disk := inspectManagedEntry(card, current)
		if disk.Status != StatusInstalled {
			return fail("CONFLICT", 409, "the installed skill changed during update")
		}
		updated := current
		updated.Commit = req.Commit
		updated.ContentHash = newHash
		after := make([]ManifestEntry, 0, len(state.entries))
		for _, entry := range state.entries {
			if entry.Name == name {
				after = append(after, updated)
			} else {
				after = append(after, entry)
			}
		}
		request := commitRequest{
			operation:   "update",
			directory:   current.Directory,
			stageRel:    stageRel,
			oldHash:     current.ContentHash,
			newHash:     newHash,
			after:       after,
			beforeRaw:   state.raw,
			beforeExist: state.exists,
		}
		if newHash != current.ContentHash {
			request.hasOld = true
			request.hasNew = true
		}
		if err := commitSkill(card, request); err != nil {
			return err
		}
		result = Result{Items: []Item{{
			Name:        updated.Name,
			Description: candidate.description,
			Repository:  updated.Repository,
			Ref:         updated.Ref,
			Path:        updated.Path,
			Commit:      updated.Commit,
			ContentHash: updated.ContentHash,
			Status:      StatusInstalled,
		}}}
		return nil
	})
	if err != nil {
		return Result{}, err
	}
	return result, nil
}

func executeRemove(ctx context.Context, card *cardRoot, req Request) (Result, error) {
	var result Result
	err := withCardLock(ctx, card, func() error {
		state, err := readManifest(card)
		if err != nil {
			return err
		}
		if state.problem {
			return fail("MANIFEST_INVALID", 409, "skills.json contains invalid entries")
		}
		byName := make(map[string]ManifestEntry, len(state.entries))
		for _, entry := range state.entries {
			byName[entry.Name] = entry
		}
		type target struct {
			entry ManifestEntry
			old   bool
		}
		targets := make([]target, 0, len(req.Names))
		for _, name := range req.Names {
			entry, ok := byName[name]
			if !ok {
				return fail("SKILL_NOT_FOUND", 404, "managed skill %q was not found", name)
			}
			if req.Expected[name] != entry.ContentHash {
				return fail("EXPECTED_MISMATCH", 409, "the installed skill content hash does not match expected")
			}
			disk := inspectManagedEntry(card, entry)
			switch disk.Status {
			case StatusMissing:
				targets = append(targets, target{entry: entry, old: false})
			case StatusInstalled:
				targets = append(targets, target{entry: entry, old: true})
			case StatusModified:
				return fail("SKILL_MODIFIED", 409, "the installed skill has local modifications")
			default:
				return fail("SKILL_INVALID", 409, "the installed skill is invalid")
			}
		}
		for _, item := range targets {
			current, err := readManifest(card)
			if err != nil {
				return err
			}
			after := make([]ManifestEntry, 0, len(current.entries))
			found := false
			for _, entry := range current.entries {
				if entry.Name == item.entry.Name {
					if !sameManifestEntry(entry, item.entry) {
						return fail("EXPECTED_MISMATCH", 409, "the installed skill changed during removal")
					}
					found = true
					continue
				}
				after = append(after, entry)
			}
			if !found {
				return fail("SKILL_NOT_FOUND", 404, "managed skill %q was not found", item.entry.Name)
			}
			if err := commitSkill(card, commitRequest{
				operation:   "remove",
				directory:   item.entry.Directory,
				hasOld:      item.old,
				oldHash:     item.entry.ContentHash,
				hasNew:      false,
				after:       after,
				beforeRaw:   current.raw,
				beforeExist: current.exists,
			}); err != nil {
				return err
			}
			result.Items = append(result.Items, Item{
				Name:        item.entry.Name,
				Repository:  item.entry.Repository,
				Ref:         item.entry.Ref,
				Path:        item.entry.Path,
				Commit:      item.entry.Commit,
				ContentHash: item.entry.ContentHash,
				Status:      StatusRemoved,
			})
		}
		return nil
	})
	if err != nil {
		return Result{}, err
	}
	sortResultItems(result.Items)
	return result, nil
}
