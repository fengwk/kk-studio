package coding

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	jsonv2 "encoding/json/v2"
	"errors"
	"strings"
	"unicode"
	"unicode/utf8"

	"github.com/fengwk/kk-studio/environment/internal/runtime"
	"github.com/fengwk/kk-studio/environment/internal/uuid"
	"github.com/fengwk/kk-studio/environment/internal/workspace"
)

const (
	maxWorkspaceReadBytes    int64 = 512 << 10
	maxWorkspaceDetailsBytes       = 768 << 10
	maxWorkspaceDiffChanges        = 20_000
	maxWorkspacePathBytes          = 4096
)

type workspaceChangeView struct {
	Path string `json:"path"`
	Kind string `json:"kind"`
}

type workspaceStatusView struct {
	Directory         string  `json:"directory"`
	Commit            *string `json:"commit"`
	UnavailableReason *string `json:"unavailableReason"`
}

type workspaceCommitView struct {
	Commit *string `json:"commit"`
}

type workspaceReadView struct {
	Size int    `json:"size"`
	Data string `json:"data"`
}

// hostWorkspace serves only Studio's internal host.workspace capability. It never runs a shell
// command string and never exposes raw kernel/git error text, paths outside contracts, or stderr.
func (p Provider) hostWorkspace(ctx context.Context, call runtime.CapabilityCall, _ runtime.CapabilityContext) (runtime.CapabilityResult, error) {
	id := call.InvocationID
	fields, ok := decodeWorkspaceFields(call.Arguments)
	if !ok {
		return codedErrorResult(id, "INVALID_ARGUMENT", "Invalid workspace request arguments"), nil
	}
	op, ok := workspaceStringField(fields, "op")
	if !ok {
		return codedErrorResult(id, "INVALID_ARGUMENT", "Workspace operation op is required"), nil
	}
	allowed, known := workspaceAllowedKeys(op)
	if !known || !workspaceOnlyKeys(fields, allowed) {
		return codedErrorResult(id, "INVALID_ARGUMENT", "Workspace operation fields do not match op"), nil
	}
	m := p.Workspaces
	if m == nil {
		return codedErrorResult(id, "WORKSPACE_UNAVAILABLE", "Workspace manager is unavailable on this daemon"), nil
	}

	switch op {
	case "AVAILABLE":
		capability, err := m.Probe(ctx)
		if err != nil {
			return mapWorkspaceError(id, err), nil
		}
		view := struct {
			Available bool   `json:"available"`
			Reason    string `json:"reason,omitempty"`
		}{Available: capability.GitAvailable, Reason: capability.Reason}
		return workspaceDetailsResult(id, call.MaxOutputBytes, view), nil

	case "PREPARE", "INSPECT", "REBUILD":
		sessionID, threadID, ok := workspaceTargetIDs(fields)
		if !ok {
			return codedErrorResult(id, "INVALID_ARGUMENT", "Workspace sessionId and threadId must be canonical UUIDs"), nil
		}
		if op == "INSPECT" {
			status, err := m.Inspect(ctx, sessionID, threadID)
			if err != nil {
				return mapWorkspaceError(id, err), nil
			}
			view := workspaceStatusView{Directory: status.Directory}
			if status.Commit != "" && validWorkspaceCommit(status.Commit) {
				commit := status.Commit
				view.Commit = &commit
			}
			if status.Reason != "" {
				reason := status.Reason
				if !validWorkspaceReason(reason) {
					reason = "WORKSPACE_UNHEALTHY"
				}
				view.UnavailableReason = &reason
			} else if view.Commit == nil {
				reason := "WORKSPACE_UNHEALTHY"
				view.UnavailableReason = &reason
			}
			return workspaceDetailsResult(id, call.MaxOutputBytes, view), nil
		}
		if op == "PREPARE" {
			status, err := m.Prepare(ctx, sessionID, threadID)
			if err != nil {
				return mapWorkspaceError(id, err), nil
			}
			return workspaceCheckoutResult(id, call.MaxOutputBytes, status.Directory, status.Commit), nil
		}
		rebuilt, err := m.RebuildBaseline(ctx, sessionID, threadID)
		if err != nil {
			return mapWorkspaceError(id, err), nil
		}
		return workspaceCommitResult(id, call.MaxOutputBytes, rebuilt.Commit, false), nil

	case "FORK":
		sessionID, threadID, ok := workspaceTargetIDs(fields)
		commit, commitOK := workspaceStringField(fields, "commit")
		if !ok || !commitOK || !validWorkspaceCommit(commit) {
			return codedErrorResult(id, "INVALID_ARGUMENT", "FORK requires canonical sessionId, threadId and full commit"), nil
		}
		status, err := m.ForkThread(ctx, sessionID, threadID, commit)
		if err != nil {
			return mapWorkspaceError(id, err), nil
		}
		return workspaceCheckoutResult(id, call.MaxOutputBytes, status.Directory, status.Commit), nil

	case "SNAPSHOT":
		sessionID, threadID, ok := workspaceTargetIDs(fields)
		operationID, opOK := workspaceStringField(fields, "operationId")
		if !ok || !opOK || !uuid.Canonical(operationID) {
			return codedErrorResult(id, "INVALID_ARGUMENT", "SNAPSHOT requires canonical sessionId, threadId and operationId"), nil
		}
		snapshot, err := m.Snapshot(ctx, sessionID, threadID, operationID)
		if err != nil {
			return mapWorkspaceError(id, err), nil
		}
		return workspaceCommitResult(id, call.MaxOutputBytes, snapshot.Commit, false), nil

	case "MERGE_BASE":
		sessionID, ok := workspaceSessionID(fields)
		source, sourceOK := workspaceStringField(fields, "source")
		target, targetOK := workspaceStringField(fields, "target")
		if !ok || !sourceOK || !targetOK || !validWorkspaceCommit(source) || !validWorkspaceCommit(target) {
			return codedErrorResult(id, "INVALID_ARGUMENT", "MERGE_BASE requires canonical sessionId and full source/target commits"), nil
		}
		common, err := m.MergeBase(ctx, sessionID, source, target)
		if err != nil {
			return mapWorkspaceError(id, err), nil
		}
		return workspaceCommitResult(id, call.MaxOutputBytes, common, true), nil

	case "DIFF":
		sessionID, ok := workspaceSessionID(fields)
		from, fromOK := workspaceStringField(fields, "from")
		to, toOK := workspaceStringField(fields, "to")
		if !ok || !fromOK || !toOK || !validWorkspaceCommit(from) || !validWorkspaceCommit(to) {
			return codedErrorResult(id, "INVALID_ARGUMENT", "DIFF requires canonical sessionId and full from/to commits"), nil
		}
		changes, err := m.Diff(ctx, sessionID, from, to)
		if err != nil {
			return mapWorkspaceError(id, err), nil
		}
		if len(changes) > maxWorkspaceDiffChanges {
			return codedErrorResult(id, "WORKSPACE_TOO_LARGE", "Workspace diff exceeds the change count limit"), nil
		}
		views := make([]workspaceChangeView, 0, len(changes))
		for _, change := range changes {
			if !validWorkspaceChangeKind(string(change.Kind)) || !validWorkspaceRelativePath(change.Path) {
				return codedErrorResult(id, "WORKSPACE_UNAVAILABLE", "Workspace diff returned an invalid entry"), nil
			}
			views = append(views, workspaceChangeView{Path: change.Path, Kind: string(change.Kind)})
		}
		return workspaceDetailsResult(id, call.MaxOutputBytes, struct {
			Changes []workspaceChangeView `json:"changes"`
		}{Changes: views}), nil

	case "READ":
		sessionID, ok := workspaceSessionID(fields)
		commit, commitOK := workspaceStringField(fields, "commit")
		filePath, pathOK := workspaceStringField(fields, "filePath")
		maxBytesRaw, maxOK := fields["maxBytes"]
		var maxBytes int64
		if !ok || !commitOK || !pathOK || !maxOK || !validWorkspaceCommit(commit) || !validWorkspaceRelativePath(filePath) {
			return codedErrorResult(id, "INVALID_ARGUMENT", "READ arguments are incomplete or invalid"), nil
		}
		trimmed := bytes.TrimSpace(maxBytesRaw)
		if len(trimmed) == 0 || bytes.Equal(trimmed, []byte("null")) || json.Unmarshal(trimmed, &maxBytes) != nil || maxBytes <= 0 || maxBytes > maxWorkspaceReadBytes {
			return codedErrorResult(id, "INVALID_ARGUMENT", "maxBytes must be between 1 and 524288"), nil
		}
		data, err := m.ReadMaterial(ctx, sessionID, commit, filePath, maxBytes)
		if err != nil {
			return mapWorkspaceError(id, err), nil
		}
		if int64(len(data)) > maxBytes {
			return codedErrorResult(id, "WORKSPACE_TOO_LARGE", "Workspace material exceeds the read limit"), nil
		}
		return workspaceDetailsResult(id, call.MaxOutputBytes, workspaceReadView{
			Size: len(data),
			Data: base64.StdEncoding.EncodeToString(data),
		}), nil
	}
	return codedErrorResult(id, "INVALID_ARGUMENT", "Unsupported workspace operation"), nil
}

func workspaceCheckoutResult(id string, budget int64, directory, commit string) runtime.CapabilityResult {
	if directory == "" || !validWorkspaceCommit(commit) {
		return codedErrorResult(id, "WORKSPACE_COMMIT_UNAVAILABLE", "Workspace checkout commit is unavailable")
	}
	return workspaceDetailsResult(id, budget, struct {
		Directory string `json:"directory"`
		Commit    string `json:"commit"`
	}{Directory: directory, Commit: commit})
}

func workspaceCommitResult(id string, budget int64, commit string, allowEmpty bool) runtime.CapabilityResult {
	if commit == "" {
		if allowEmpty {
			return workspaceDetailsResult(id, budget, workspaceCommitView{Commit: nil})
		}
		return codedErrorResult(id, "WORKSPACE_COMMIT_UNAVAILABLE", "Workspace commit is unavailable")
	}
	if !validWorkspaceCommit(commit) {
		return codedErrorResult(id, "WORKSPACE_COMMIT_UNAVAILABLE", "Workspace commit is unavailable")
	}
	value := commit
	return workspaceDetailsResult(id, budget, workspaceCommitView{Commit: &value})
}

func workspaceDetailsResult(id string, budget int64, view any) runtime.CapabilityResult {
	details := mustJSON(view)
	if len(details) > maxWorkspaceDetailsBytes || (budget > 0 && int64(len(details)) > budget) {
		return codedErrorResult(id, "WORKSPACE_TOO_LARGE", "Workspace result exceeds the size limit")
	}
	return runtime.CapabilityResult{CallID: id, Details: details}
}

func mapWorkspaceError(id string, err error) runtime.CapabilityResult {
	switch {
	case errors.Is(err, context.Canceled):
		return codedErrorResult(id, "CANCELLED", "Workspace operation was cancelled")
	case errors.Is(err, context.DeadlineExceeded):
		return codedErrorResult(id, "TIMEOUT", "Workspace operation timed out")
	case errors.Is(err, workspace.ErrInvalidArgument):
		return codedErrorResult(id, "INVALID_ARGUMENT", "Workspace argument is invalid")
	case errors.Is(err, workspace.ErrCommitUnavailable):
		return codedErrorResult(id, "WORKSPACE_COMMIT_UNAVAILABLE", "Workspace commit is unavailable")
	case errors.Is(err, workspace.ErrGitUnavailable):
		return codedErrorResult(id, "WORKSPACE_GIT_UNAVAILABLE", "Git is unavailable on this daemon")
	case errors.Is(err, workspace.ErrWorkspaceUnhealthy), errors.Is(err, workspace.ErrRepositoryCorrupt):
		return codedErrorResult(id, "WORKSPACE_UNHEALTHY", "Managed workspace is unhealthy")
	case errors.Is(err, workspace.ErrDirectoryConflict):
		return codedErrorResult(id, "WORKSPACE_CONFLICT", "Workspace target conflicts with existing state")
	case errors.Is(err, workspace.ErrUnsafeContent), errors.Is(err, workspace.ErrNestedRepository),
		errors.Is(err, workspace.ErrSensitivePath), errors.Is(err, workspace.ErrUnsafeGitConfig):
		return codedErrorResult(id, "WORKSPACE_UNSAFE_CONTENT", "Workspace content cannot be processed safely")
	case errors.Is(err, workspace.ErrMaterialTooLarge):
		return codedErrorResult(id, "WORKSPACE_TOO_LARGE", "Workspace material exceeds the read limit")
	default:
		return codedErrorResult(id, "WORKSPACE_UNAVAILABLE", "Workspace operation failed on this daemon")
	}
}

func decodeWorkspaceFields(wire json.RawMessage) (map[string]json.RawMessage, bool) {
	if len(wire) == 0 || len(wire) > 64<<10 {
		return nil, false
	}
	var fields map[string]json.RawMessage
	if jsonv2.Unmarshal(wire, &fields) != nil || fields == nil {
		return nil, false
	}
	return fields, true
}

func workspaceAllowedKeys(op string) ([]string, bool) {
	switch op {
	case "AVAILABLE":
		return []string{"op"}, true
	case "PREPARE", "INSPECT", "REBUILD":
		return []string{"op", "sessionId", "threadId"}, true
	case "FORK":
		return []string{"op", "sessionId", "threadId", "commit"}, true
	case "SNAPSHOT":
		return []string{"op", "sessionId", "threadId", "operationId"}, true
	case "MERGE_BASE":
		return []string{"op", "sessionId", "source", "target"}, true
	case "DIFF":
		return []string{"op", "sessionId", "from", "to"}, true
	case "READ":
		return []string{"op", "sessionId", "commit", "filePath", "maxBytes"}, true
	default:
		return nil, false
	}
}

func workspaceOnlyKeys(fields map[string]json.RawMessage, allowed []string) bool {
	for key := range fields {
		found := false
		for _, candidate := range allowed {
			if key == candidate {
				found = true
				break
			}
		}
		if !found {
			return false
		}
	}
	return true
}

func workspaceStringField(fields map[string]json.RawMessage, key string) (string, bool) {
	raw, ok := fields[key]
	trimmed := bytes.TrimSpace(raw)
	if !ok || len(trimmed) == 0 || trimmed[0] != '"' {
		return "", false
	}
	var value string
	if json.Unmarshal(trimmed, &value) != nil || strings.ContainsRune(value, 0) {
		return "", false
	}
	return value, true
}

func workspaceSessionID(fields map[string]json.RawMessage) (string, bool) {
	sessionID, ok := workspaceStringField(fields, "sessionId")
	return sessionID, ok && uuid.Canonical(sessionID)
}

func workspaceTargetIDs(fields map[string]json.RawMessage) (string, string, bool) {
	sessionID, sessionOK := workspaceSessionID(fields)
	threadID, threadOK := workspaceStringField(fields, "threadId")
	return sessionID, threadID, sessionOK && threadOK && uuid.Canonical(threadID)
}

func validWorkspaceCommit(commit string) bool {
	if len(commit) != 40 && len(commit) != 64 {
		return false
	}
	for _, ch := range commit {
		if !((ch >= '0' && ch <= '9') || (ch >= 'a' && ch <= 'f')) {
			return false
		}
	}
	return true
}

func validWorkspaceReason(reason string) bool {
	if len(reason) < 1 || len(reason) > 64 {
		return false
	}
	for _, ch := range reason {
		if !((ch >= 'A' && ch <= 'Z') || (ch >= '0' && ch <= '9') || ch == '_') {
			return false
		}
	}
	return true
}

func validWorkspaceChangeKind(kind string) bool {
	switch kind {
	case "ADDED", "MODIFIED", "DELETED", "TYPE_CHANGED":
		return true
	default:
		return false
	}
}

func validWorkspaceRelativePath(path string) bool {
	return path != "" && len(path) <= maxWorkspacePathBytes && utf8.ValidString(path) &&
		!strings.HasPrefix(path, "/") && !strings.HasPrefix(path, "\\") &&
		!strings.ContainsRune(path, 0) && strings.IndexFunc(path, unicode.IsControl) < 0
}
