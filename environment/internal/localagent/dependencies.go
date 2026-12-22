package localagent

import (
	"errors"
	"fmt"
	"log/slog"
	"slices"
	"strconv"
	"strings"

	p "github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/temp"
)

type inputs map[string]temp.ExecutionInput

func (s *Service) resolveReferences(cwd string, refs []*p.LocalTempReference) inputs {
	if s.temp == nil || len(refs) == 0 {
		return nil
	}
	names := make(map[string]string, len(refs))
	for _, ref := range refs {
		id, name := ref.GetEntryId(), ref.GetFilename()
		if old, exists := names[id]; exists && old != name {
			names[id] = "" // Conflicting names invalidate the ID for this block.
		} else {
			names[id] = name
		}
	}
	resolved := make(inputs, len(names))
	for id, name := range names {
		if name == "" {
			continue
		}
		if input, err := s.temp.AcquireExecutionInput(cwd, id, name); err == nil {
			resolved[id] = input
		}
	}
	return resolved
}

func (in inputs) add(input temp.ExecutionInput) {
	id := input.Entry.EntryID
	if _, ok := in[id]; ok {
		input.Release()
		return
	}
	in[id] = input
}

func (in inputs) keys() []temp.ExecutionEntry {
	var keys []temp.ExecutionEntry
	for _, input := range in {
		keys = append(keys, input.Entry)
	}
	slices.SortFunc(keys, func(a, b temp.ExecutionEntry) int { return strings.Compare(a.EntryID, b.EntryID) })
	return keys
}

func (in inputs) releases() []func() {
	var releases []func()
	for _, input := range in {
		releases = append(releases, input.Release)
	}
	return releases
}

func appendReferenceBlock(text, title string, refs []*p.LocalTempReference, resolved inputs) string {
	if len(refs) == 0 {
		return text
	}
	lines := []string{"", title + ":"}
	for _, ref := range refs {
		if ref == nil {
			lines = append(lines, "- [unavailable]")
			continue
		}
		name := strconv.Quote(ref.GetFilename())
		if input, ok := resolved[ref.GetEntryId()]; ok {
			lines = append(lines, "- "+name+": "+strconv.Quote(input.Path))
		} else {
			lines = append(lines, "- "+name+" [unavailable]")
		}
	}
	return text + strings.Join(lines, "\n")
}

var errHandoffUnavailable = errors.New("required handoff history unavailable")

func (s *Service) resolvePlanInputs(plan *p.LocalTurnPlan) (Plan, inputs, error) {
	launch := Plan{Runtime: plan.Runtime, Cwd: plan.Cwd, Input: plan.Input, NativeSessionID: plan.NativeSessionId, Model: plan.Model, Effort: plan.Effort, NativeAgent: plan.NativeAgent, LaunchArgs: slices.Clone(plan.LaunchArgs), AppendSystemPrompt: plan.GetAppendSystemPrompt()}
	direct := plan.NativeSessionId == "" && plan.HandoffFile != ""
	fresh := plan.FreshSessionPrefix
	if direct {
		fresh = plan.FreshSessionPrefix
	}
	held := make(inputs)
	var history temp.ExecutionInput
	if (direct || fresh != "") && plan.HandoffFile != "" {
		var err error
		if s.temp != nil {
			history, err = s.temp.AcquireHandoff(plan.Cwd, plan.HandoffFile)
		}
		if s.temp == nil || err != nil {
			if direct {
				return Plan{}, nil, errHandoffUnavailable
			}
			fresh = "" // The saved native session can still be resumed, without fallback.
		} else {
			held.add(history)
		}
	}
	if fresh != "" || history.Path != "" {
		refs := s.resolveReferences(plan.Cwd, plan.GetHandoffTempEntries())
		fresh = appendReferenceBlock(fresh, "Handoff attachments", plan.GetHandoffTempEntries(), refs)
		for _, input := range refs {
			held.add(input)
		}
		if history.Path != "" {
			fresh += "\n\nHandoff history file: " + strconv.Quote(history.Path)
		}
	}
	refs := s.resolveReferences(plan.Cwd, plan.GetTempEntries())
	launch.Input = appendReferenceBlock(launch.Input, "Attachments", plan.GetTempEntries(), refs)
	for _, input := range refs {
		held.add(input)
	}
	if direct {
		launch.Input = fresh + "\n\n" + launch.Input
	} else {
		if plan.FreshSessionPrefix != "" {
			launch.Input = plan.FreshSessionPrefix + "\n\n" + launch.Input
		}
		if fresh != "" {
			launch.FreshSessionInput = fresh + "\n\n" + launch.Input
		}
	}
	return launch, held, nil
}

func releaseAll(releases []func()) {
	for _, release := range releases {
		release()
	}
}

func (s *Service) installHolds(turnID, owner string, releases []func()) {
	if len(releases) == 0 {
		return
	}
	if s.tempHolds[turnID] == nil {
		s.tempHolds[turnID] = make(map[string][]func())
	}
	s.tempHolds[turnID][owner] = releases
}

func (s *Service) releaseOwnerLocked(turnID, owner string) {
	releaseAll(s.tempHolds[turnID][owner])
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

func (s *Service) recoverHolds() (err error) {
	defer func() {
		if err != nil {
			for id := range s.tempHolds {
				s.releaseHoldsLocked(id)
			}
		}
	}()
	for id, r := range s.records {
		changed := false
		restore := func(owner string, keys []temp.ExecutionEntry) []temp.ExecutionEntry {
			var keep []temp.ExecutionEntry
			var releases []func()
			for _, key := range keys {
				release, ok := s.temp.RestoreExecutionHold(key)
				if !ok {
					changed = true
					slog.Warn("Local Temp hold not restorable from manifest; dropped", "turnId", id, "owner", owner, "entryId", key.EntryID)
					continue
				}
				keep = append(keep, key)
				releases = append(releases, release)
			}
			s.installHolds(id, owner, releases)
			return keep
		}
		if s.temp == nil && r.HasHolds() {
			return fmt.Errorf("local turn %s: Temp manager missing for journaled holds", id)
		}
		r.HeldTempEntries = restore("start", r.HeldTempEntries)
		for requestID, req := range r.Requests {
			req.HeldTempEntries = restore("steer:"+requestID, req.HeldTempEntries)
			r.Requests[requestID] = req
		}
		if changed && !s.save(id, r) {
			return s.failed
		}
	}
	return nil
}
