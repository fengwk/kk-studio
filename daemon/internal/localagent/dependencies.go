package localagent

import (
	"fmt"
	"path/filepath"
	"strconv"
	"strings"
	"unicode"
	"unicode/utf8"

	p "github.com/fengwk/kk-studio/daemon/internal/protocol"
	"github.com/fengwk/kk-studio/daemon/internal/uuid"
	"google.golang.org/protobuf/proto"
)

type dependencyResolution struct {
	paths       map[string]string
	holds       map[string]func()
	unavailable map[string]bool
}

func validTempFilename(name string) bool {
	return name != "" && utf8.ValidString(name) && filepath.IsLocal(name) && name != "." && name != ".." && !strings.ContainsAny(name, "/\\:\x00") && !strings.HasSuffix(name, ".") && !strings.HasSuffix(name, " ") && !strings.HasSuffix(strings.ToLower(name), ".part") && strings.IndexFunc(name, unicode.IsControl) < 0
}

func (s *Service) resolveTempReference(cwd string, ref *p.LocalTempReference, read bool) (string, func(), bool) {
	if s.temp == nil || ref == nil || !uuid.Canonical(ref.GetEntryId()) || !validTempFilename(ref.GetFilename()) {
		return "", nil, false
	}
	var releaseRead func()
	if read {
		var err error
		releaseRead, err = s.temp.AcquireRead(ref.EntryId)
		if err != nil {
			return "", nil, false
		}
	}
	if releaseRead != nil {
		defer releaseRead()
	}
	receipt, ok := s.temp.Lookup(ref.EntryId)
	if !ok || receipt.EntryID != ref.EntryId || filepath.Base(receipt.RelativePath) != ref.Filename {
		return "", nil, false
	}
	path := filepath.Clean(filepath.Join(cwd, receipt.RelativePath))
	if !filepath.IsAbs(path) {
		return "", nil, false
	}
	workspace, ok := s.temp.WorkspaceForPath(path)
	if !ok || workspace != filepath.Clean(cwd) {
		return "", nil, false
	}
	relative, err := filepath.Rel(workspace, path)
	if err != nil || relative != filepath.Clean(receipt.RelativePath) || !filepath.IsLocal(relative) {
		return "", nil, false
	}
	releaseHold, err := s.temp.HoldExecution(ref.EntryId)
	if err != nil {
		return "", nil, false
	}
	return path, releaseHold, true
}

func (s *Service) handoffReference(path, cwd string) (*p.LocalTempReference, bool) {
	if s.temp == nil || path == "" || !filepath.IsAbs(path) || filepath.Base(path) != "history.md" {
		return nil, false
	}
	path = filepath.Clean(path)
	workspace, ok := s.temp.WorkspaceForPath(path)
	if !ok || workspace != filepath.Clean(cwd) {
		return nil, false
	}
	relative, err := filepath.Rel(workspace, path)
	if err != nil {
		return nil, false
	}
	parts := strings.Split(relative, string(filepath.Separator))
	if len(parts) != 5 || parts[0] != ".kk-studio" || parts[1] != "temp" || parts[2] == "" || !uuid.Canonical(parts[3]) || parts[4] != "history.md" {
		return nil, false
	}
	return &p.LocalTempReference{EntryId: parts[3], Filename: parts[4]}, true
}

func (s *Service) resolveReferences(cwd string, refs []*p.LocalTempReference) dependencyResolution {
	result := dependencyResolution{paths: make(map[string]string), holds: make(map[string]func()), unavailable: make(map[string]bool)}
	for _, ref := range refs {
		if ref == nil || !uuid.Canonical(ref.GetEntryId()) || !validTempFilename(ref.GetFilename()) {
			if ref != nil {
				id := ref.GetEntryId()
				if release := result.holds[id]; release != nil {
					release()
					delete(result.holds, id)
					delete(result.paths, id)
				}
				result.unavailable[id] = true
			}
			continue
		}
		if existing, ok := result.paths[ref.EntryId]; ok {
			if filepath.Base(existing) == ref.Filename {
				continue
			}
			result.holds[ref.EntryId]()
			delete(result.holds, ref.EntryId)
			delete(result.paths, ref.EntryId)
			result.unavailable[ref.EntryId] = true
			continue
		}
		path, release, ok := s.resolveTempReference(cwd, ref, true)
		if !ok {
			result.unavailable[ref.EntryId] = true
			continue
		}
		result.paths[ref.EntryId] = path
		result.holds[ref.EntryId] = release
	}
	return result
}

func cloneTempReferences(refs []*p.LocalTempReference) []*p.LocalTempReference {
	cloned := make([]*p.LocalTempReference, len(refs))
	for i, ref := range refs {
		if ref != nil {
			cloned[i] = proto.Clone(ref).(*p.LocalTempReference)
		}
	}
	return cloned
}

func appendReferenceBlock(text, title string, refs []*p.LocalTempReference, resolved dependencyResolution) string {
	if len(refs) == 0 {
		return text
	}
	var lines []string
	lines = append(lines, "", title+":")
	for _, ref := range refs {
		if ref == nil {
			lines = append(lines, "- [unavailable]")
			continue
		}
		path, ok := resolved.paths[ref.EntryId]
		if !ok || resolved.unavailable[ref.EntryId] || filepath.Base(path) != ref.Filename {
			lines = append(lines, "- "+strconv.Quote(ref.Filename)+" [unavailable]")
			continue
		}
		lines = append(lines, "- "+strconv.Quote(ref.Filename)+": "+strconv.Quote(path))
	}
	return text + strings.Join(lines, "\n")
}

func appendHandoffFile(text, path string) string {
	if path == "" {
		return text
	}
	return text + "\n\nHandoff history file: " + strconv.Quote(path)
}

func (s *Service) resolvePlanInputs(plan *p.LocalTurnPlan) (Plan, map[string]func(), []*p.LocalTempReference) {
	launch := Plan{Runtime: plan.Runtime, Cwd: plan.Cwd, Input: plan.Input, NativeSessionID: plan.NativeSessionId, Model: plan.Model, Effort: plan.Effort, NativeAgent: plan.NativeAgent, LaunchArgs: plan.LaunchArgs}
	resolved := s.resolveReferences(plan.Cwd, plan.GetTempEntries())
	launch.Input = appendReferenceBlock(launch.Input, "Attachments", plan.GetTempEntries(), resolved)
	handoffResolved := dependencyResolution{paths: resolved.paths, holds: make(map[string]func()), unavailable: make(map[string]bool)}
	fresh := plan.FreshSessionContext
	direct := plan.NativeSessionId == "" && plan.HandoffFile != ""
	if direct {
		fresh = plan.InjectedContext
	}
	if direct || fresh != "" {
		filePath := ""
		historyRef, valid := s.handoffReference(plan.HandoffFile, plan.Cwd)
		if plan.HandoffFile != "" && !valid {
			fresh = ""
		}
		if valid {
			path, release, ok := s.resolveTempReference(plan.Cwd, historyRef, true)
			if !ok || path != filepath.Clean(plan.HandoffFile) {
				if release != nil {
					release()
				}
				fresh = ""
			} else {
				filePath = path
				if _, duplicate := resolved.holds[historyRef.EntryId]; duplicate {
					release()
				} else {
					handoffResolved.holds[historyRef.EntryId] = release
				}
			}
		}
		if filePath != "" || fresh != "" {
			handoffRefs := s.resolveReferences(plan.Cwd, plan.GetHandoffTempEntries())
			for id, path := range handoffRefs.paths {
				if _, duplicate := resolved.holds[id]; duplicate {
					handoffRefs.holds[id]()
					continue
				}
				resolved.paths[id] = path
				resolved.holds[id] = handoffRefs.holds[id]
			}
			for id, unavailable := range handoffRefs.unavailable {
				resolved.unavailable[id] = unavailable
			}
			fresh = appendReferenceBlock(fresh, "Handoff attachments", plan.GetHandoffTempEntries(), dependencyResolution{paths: resolved.paths, unavailable: resolved.unavailable})
			fresh = appendHandoffFile(fresh, filePath)
		}
	}
	if direct {
		// A fresh session must not receive a prompt with a missing required handoff.
		// The host fails before creating a process scope in this case.
		if fresh != "" {
			launch.Input = fresh + "\n\n" + launch.Input
		} else {
			launch.Input = ""
		}
	} else {
		if plan.InjectedContext != "" {
			launch.Input = plan.InjectedContext + "\n\n" + launch.Input
		}
		launch.FreshSessionInput = fresh
	}
	for id, release := range handoffResolved.holds {
		resolved.holds[id] = release
	}
	held := make([]*p.LocalTempReference, 0, len(resolved.holds))
	for id := range resolved.holds {
		receipt, ok := s.temp.Lookup(id)
		if !ok {
			continue
		}
		held = append(held, &p.LocalTempReference{EntryId: id, Filename: filepath.Base(receipt.RelativePath)})
	}
	return launch, resolved.holds, held
}

func (s *Service) mergeHoldsLocked(turnID, owner string, holds map[string]func()) {
	owners := s.tempHolds[turnID]
	if owners == nil {
		owners = make(map[string]map[string]func())
		s.tempHolds[turnID] = owners
	}
	current := owners[owner]
	if current == nil {
		current = make(map[string]func())
		owners[owner] = current
	}
	for id, release := range holds {
		current[id] = release
	}
}

func (s *Service) releaseOwnerLocked(turnID, owner string) {
	for _, release := range s.tempHolds[turnID][owner] {
		release()
	}
	delete(s.tempHolds[turnID], owner)
	if len(s.tempHolds[turnID]) == 0 {
		delete(s.tempHolds, turnID)
	}
}

func (s *Service) releaseHoldsLocked(turnID string) {
	for owner := range s.tempHolds[turnID] {
		s.releaseOwnerLocked(turnID, owner)
	}
}

func (s *Service) recoverHolds() error {
	for turnID, record := range s.records {
		if record.Exit != nil && record.Exit.Confirmed {
			continue
		}
		startRefs := record.HeldTempEntries
		if err := s.recoverOwnerHolds(turnID, "start", record.Cwd, startRefs); err != nil {
			s.releaseHoldsLocked(turnID)
			return err
		}
		if !record.TempHoldsRecorded && record.Plan != nil {
			legacyRefs := append(cloneTempReferences(record.Plan.GetTempEntries()), record.Plan.GetHandoffTempEntries()...)
			if record.Plan.GetHandoffFile() != "" {
				if ref, ok := s.handoffReference(record.Plan.HandoffFile, record.Cwd); ok {
					legacyRefs = append(legacyRefs, ref)
				}
			}
			if err := s.recoverOwnerHolds(turnID, "start", record.Cwd, legacyRefs); err != nil {
				s.releaseHoldsLocked(turnID)
				return err
			}
		}
		for requestID, request := range record.Requests {
			if request.Error != "" && request.Error != "DELIVERY_UNKNOWN" {
				continue
			}
			if err := s.recoverOwnerHolds(turnID, "steer:"+requestID, record.Cwd, request.TempEntries); err != nil {
				s.releaseHoldsLocked(turnID)
				return err
			}
		}
	}
	return nil
}

func (s *Service) recoverOwnerHolds(turnID, owner, cwd string, refs []*p.LocalTempReference) error {
	if len(refs) == 0 {
		return nil
	}
	if cwd == "" {
		return fmt.Errorf("local execution Temp hold has no frozen workspace for turn %s", turnID)
	}
	holds := make(map[string]func())
	for _, ref := range refs {
		if ref == nil || holds[ref.GetEntryId()] != nil {
			continue
		}
		_, release, ok := s.resolveTempReference(cwd, ref, false)
		if !ok {
			for _, release := range holds {
				release()
			}
			return fmt.Errorf("cannot recover local execution Temp hold for turn %s", turnID)
		}
		holds[ref.EntryId] = release
	}
	s.mergeHoldsLocked(turnID, owner, holds)
	return nil
}
