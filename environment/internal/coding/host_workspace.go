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

	"github.com/fengwk/kk-studio/environment/internal/id"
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

var workspaceInspectReasons = map[string]bool{
	"NOT_PREPARED":                  true,
	"REPOSITORY_CORRUPT":            true,
	"REPOSITORY_UNAVAILABLE":        true,
	"UNSAFE_GIT_CONFIG":             true,
	"UNSAFE_METADATA":               true,
	"WORKTREE_OWNERSHIP_UNVERIFIED": true,
	"WORKTREE_GIT_FILE_MISSING":     true,
	"WORKTREE_GIT_METADATA_UNSAFE":  true,
	"THREAD_BRANCH_MISMATCH":        true,
	"THREAD_BRANCH_MISSING":         true,
}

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

// hostWorkspace serves only Studio's internal host.workspace capability. Every error result carries
// a fixed message and a stable code; kernel/git stderr and file paths are never returned.
func (p Provider) hostWorkspace(ctx context.Context, call runtime.CapabilityCall, _ runtime.CapabilityContext) (runtime.CapabilityResult, error) {
	id := call.InvocationID
	if len(call.Arguments) > 64<<10 {
		return workspaceInvalidArgs(id), nil
	}
	fields, ok := decodeUniqueObject(call.Arguments)
	if !ok {
		return workspaceInvalidArgs(id), nil
	}
	op, ok := workspaceStringField(fields, "op")
	if !ok {
		return workspaceInvalidArgs(id), nil
	}
	allowed, known := workspaceAllowedKeys(op)
	if !known || !workspaceExactKeys(fields, allowed) {
		return workspaceInvalidArgs(id), nil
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
		return workspaceDetailsResult(id, call.MaxOutputBytes, struct {
			Available bool `json:"available"`
		}{Available: capability.GitAvailable}), nil

	case "PREPARE", "INSPECT":
		sessionID, threadID, ok := workspaceTargetIDs(fields)
		if !ok {
			return workspaceInvalidArgs(id), nil
		}
		if op == "INSPECT" {
			status, err := m.Inspect(ctx, sessionID, threadID)
			if err != nil {
				return mapWorkspaceError(id, err), nil
			}
			if status.Directory == "" {
				return codedErrorResult(id, "WORKSPACE_UNAVAILABLE", "Workspace inspection failed"), nil
			}
			view := workspaceStatusView{Directory: status.Directory}
			if status.Reason == "" {
				if !status.Healthy || !validWorkspaceCommit(status.Commit) {
					return codedErrorResult(id, "WORKSPACE_UNAVAILABLE", "Workspace inspection failed"), nil
				}
				commit := status.Commit
				view.Commit = &commit
			} else {
				if !workspaceInspectReasons[status.Reason] {
					return codedErrorResult(id, "WORKSPACE_UNAVAILABLE", "Workspace inspection returned an unknown state"), nil
				}
				reason := status.Reason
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

	case "REBUILD":
		sessionID, threadID, ok := workspaceTargetIDs(fields)
		ticket, ticketOK := workspaceStringField(fields, "ticket")
		if !ok || !ticketOK || !uuid.Canonical(ticket) {
			return workspaceInvalidArgs(id), nil
		}
		rebuilt, err := m.RebuildBaseline(ctx, sessionID, threadID, ticket)
		if err != nil {
			return mapWorkspaceError(id, err), nil
		}
		return workspaceRequiredCommitResult(id, call.MaxOutputBytes, rebuilt.Commit), nil

	case "ARM_REBUILD":
		sessionID, threadID, ok := workspaceTargetIDs(fields)
		if !ok {
			return workspaceInvalidArgs(id), nil
		}
		ticket, err := m.ArmRebuild(sessionID, threadID)
		if err != nil {
			return mapWorkspaceError(id, err), nil
		}
		return workspaceDetailsResult(id, call.MaxOutputBytes, struct {
			Ticket string `json:"ticket"`
		}{Ticket: ticket}), nil

	case "DELETE_MANAGED":
		sessionID, threadID, ok := workspaceTargetIDs(fields)
		last := string(fields["lastSession"])
		if !ok || (last != "true" && last != "false") {
			return workspaceInvalidArgs(id), nil
		}
		if err := m.DeleteManaged(ctx, sessionID, threadID, last == "true"); err != nil {
			return codedErrorResult(id, "WORKSPACE_CLEANUP_UNCONFIRMED", "Managed cleanup not confirmed; retain request for recheck"), nil
		}
		return workspaceDetailsResult(id, call.MaxOutputBytes, struct{}{}), nil

	case "FENCE_REBUILD":
		sessionID, threadID, ok := workspaceTargetIDs(fields)
		if !ok {
			return workspaceInvalidArgs(id), nil
		}
		if err := m.FenceRebuild(sessionID, threadID); err != nil {
			return mapWorkspaceError(id, err), nil
		}
		return workspaceDetailsResult(id, call.MaxOutputBytes, struct{}{}), nil

	case "FORK":
		sessionID, threadID, ok := workspaceTargetIDs(fields)
		commit, commitOK := workspaceStringField(fields, "commit")
		if !ok || !commitOK || !validWorkspaceCommit(commit) {
			return workspaceInvalidArgs(id), nil
		}
		status, err := m.ForkThread(ctx, sessionID, threadID, commit)
		if err != nil {
			return mapWorkspaceError(id, err), nil
		}
		return workspaceCheckoutResult(id, call.MaxOutputBytes, status.Directory, status.Commit), nil

	case "SNAPSHOT", "CAPTURE_READ_ONLY":
		sessionID, threadID, ok := workspaceTargetIDs(fields)
		operationID, opOK := workspaceStringField(fields, "operationId")
		if !ok || !opOK || !uuid.Canonical(operationID) {
			return workspaceInvalidArgs(id), nil
		}
		capture := m.Snapshot
		if op == "CAPTURE_READ_ONLY" {
			capture = m.CaptureReadOnly
		}
		snapshot, err := capture(ctx, sessionID, threadID, operationID)
		if err != nil {
			return mapWorkspaceError(id, err), nil
		}
		return workspaceRequiredCommitResult(id, call.MaxOutputBytes, snapshot.Commit), nil

	case "MERGE_BASE":
		sessionID, ok := workspaceSessionID(fields)
		source, sourceOK := workspaceStringField(fields, "source")
		target, targetOK := workspaceStringField(fields, "target")
		if !ok || !sourceOK || !targetOK || !validWorkspaceCommit(source) || !validWorkspaceCommit(target) {
			return workspaceInvalidArgs(id), nil
		}
		common, err := m.MergeBase(ctx, sessionID, source, target)
		if err != nil {
			return mapWorkspaceError(id, err), nil
		}
		if common == "" {
			return workspaceDetailsResult(id, call.MaxOutputBytes, workspaceCommitView{Commit: nil}), nil
		}
		if !validWorkspaceCommit(common) {
			return codedErrorResult(id, "WORKSPACE_UNAVAILABLE", "Workspace merge-base returned an invalid commit"), nil
		}
		value := common
		return workspaceDetailsResult(id, call.MaxOutputBytes, workspaceCommitView{Commit: &value}), nil

	case "DIFF":
		sessionID, ok := workspaceSessionID(fields)
		from, fromOK := workspaceStringField(fields, "from")
		to, toOK := workspaceStringField(fields, "to")
		if !ok || !fromOK || !toOK || !validWorkspaceCommit(from) || !validWorkspaceCommit(to) {
			return workspaceInvalidArgs(id), nil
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
		maxBytes, maxOK := workspaceMaxBytesField(fields)
		if !ok || !commitOK || !pathOK || !maxOK || !validWorkspaceCommit(commit) || !validWorkspaceRelativePath(filePath) {
			return workspaceInvalidArgs(id), nil
		}
		data, err := m.ReadMaterial(ctx, sessionID, commit, filePath, maxBytes)
		if err != nil {
			// After strict path/maxBytes pre-validation, ErrInvalidArgument from ReadMaterial is
			// missing/non-blob material (missing commit is ErrCommitUnavailable, checked separately).
			if errors.Is(err, workspace.ErrInvalidArgument) {
				return codedErrorResult(id, "WORKSPACE_MATERIAL_UNAVAILABLE", "Workspace material is unavailable at this commit"), nil
			}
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
	return workspaceInvalidArgs(id), nil
}

func workspaceInvalidArgs(id string) runtime.CapabilityResult {
	return codedErrorResult(id, "INVALID_ARGUMENT", "Invalid workspace request arguments")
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

func workspaceRequiredCommitResult(id string, budget int64, commit string) runtime.CapabilityResult {
	if commit == "" {
		return codedErrorResult(id, "WORKSPACE_COMMIT_UNAVAILABLE", "Workspace commit is unavailable")
	}
	if !validWorkspaceCommit(commit) {
		return codedErrorResult(id, "WORKSPACE_UNAVAILABLE", "Workspace returned an invalid commit")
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

// Precedence matters: unsafe content/config and missing commits must never be swallowed into
// ErrWorkspaceUnhealthy (which is multi-wrapped around inner repository-check errors by the kernel).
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
	case errors.Is(err, workspace.ErrUnsafeContent), errors.Is(err, workspace.ErrSensitivePath), errors.Is(err, workspace.ErrUnsafeGitConfig):
		return codedErrorResult(id, "WORKSPACE_UNSAFE_CONTENT", "Workspace content or Git configuration is not safe")
	case errors.Is(err, workspace.ErrDirectoryConflict):
		return codedErrorResult(id, "WORKSPACE_CONFLICT", "Workspace target conflicts with existing state")
	case errors.Is(err, workspace.ErrMaterialTooLarge):
		return codedErrorResult(id, "WORKSPACE_TOO_LARGE", "Workspace material exceeds the read limit")
	case errors.Is(err, workspace.ErrGitUnavailable):
		return codedErrorResult(id, "WORKSPACE_GIT_UNAVAILABLE", "Git is unavailable on this daemon")
	case errors.Is(err, workspace.ErrRepositoryCorrupt):
		return codedErrorResult(id, "WORKSPACE_REPOSITORY_CORRUPT", "Managed Git repository metadata is corrupt")
	case errors.Is(err, workspace.ErrWorkspaceUnhealthy):
		return codedErrorResult(id, "WORKSPACE_UNHEALTHY", "Managed workspace is unhealthy")
	case errors.Is(err, workspace.ErrRebuildTicket):
		return codedErrorResult(id, "WORKSPACE_REBUILD_TICKET", "Workspace rebuild ticket is invalid, revoked or already used")
	default:
		return codedErrorResult(id, "WORKSPACE_UNAVAILABLE", "Workspace operation failed on this daemon")
	}
}

func decodeUniqueObject(wire json.RawMessage) (map[string]json.RawMessage, bool) {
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
	case "DELETE_MANAGED":
		return []string{"op", "sessionId", "threadId", "lastSession"}, true
	case "PREPARE", "INSPECT", "ARM_REBUILD", "FENCE_REBUILD":
		return []string{"op", "sessionId", "threadId"}, true
	case "REBUILD":
		return []string{"op", "sessionId", "threadId", "ticket"}, true
	case "FORK":
		return []string{"op", "sessionId", "threadId", "commit"}, true
	case "SNAPSHOT", "CAPTURE_READ_ONLY":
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

func workspaceExactKeys(fields map[string]json.RawMessage, allowed []string) bool {
	if len(fields) != len(allowed) {
		return false
	}
	for _, key := range allowed {
		if _, ok := fields[key]; !ok {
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

func workspaceMaxBytesField(fields map[string]json.RawMessage) (int64, bool) {
	raw, ok := fields["maxBytes"]
	trimmed := bytes.TrimSpace(raw)
	if !ok || len(trimmed) == 0 || bytes.Equal(trimmed, []byte("null")) {
		return 0, false
	}
	var value int64
	if json.Unmarshal(trimmed, &value) != nil || value <= 0 || value > maxWorkspaceReadBytes {
		return 0, false
	}
	return value, true
}

func workspaceSessionID(fields map[string]json.RawMessage) (int64, bool) {
	return workspaceIDField(fields, "sessionId")
}

func workspaceTargetIDs(fields map[string]json.RawMessage) (int64, int64, bool) {
	sessionID, sessionOK := workspaceSessionID(fields)
	threadID, threadOK := workspaceIDField(fields, "threadId")
	return sessionID, threadID, sessionOK && threadOK
}

func workspaceIDField(fields map[string]json.RawMessage, key string) (int64, bool) {
	value, ok := workspaceStringField(fields, key)
	n, err := id.Parse(value)
	return n, ok && err == nil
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

func validWorkspaceChangeKind(kind string) bool {
	switch kind {
	case "ADDED", "MODIFIED", "DELETED", "TYPE_CHANGED":
		return true
	default:
		return false
	}
}

// Keep byte-for-byte semantics aligned with Java EnvironmentHostWorkspaceAdapter.validRelativePath.
func validWorkspaceRelativePath(path string) bool {
	if path == "" || len(path) > maxWorkspacePathBytes || !utf8.ValidString(path) ||
		strings.HasPrefix(path, "/") || strings.ContainsRune(path, '\\') || strings.ContainsRune(path, ':') ||
		strings.IndexFunc(path, unicode.IsControl) >= 0 {
		return false
	}
	parts := strings.Split(path, "/")
	for _, part := range parts {
		if part == "" || part == "." || part == ".." {
			return false
		}
	}
	if parts[0] == ".git" || sensitiveWorkspacePath(parts) {
		return false
	}
	return true
}

func sensitiveWorkspacePath(parts []string) bool {
	for _, part := range parts[:len(parts)-1] {
		switch strings.ToLower(part) {
		case ".ssh", ".aws", ".gnupg":
			return true
		}
	}
	base := strings.ToLower(parts[len(parts)-1])
	if base == ".env" || strings.HasPrefix(base, ".env.") {
		return true
	}
	switch base {
	case ".netrc", ".npmrc", ".pypirc", "credentials", "credentials.json",
		"id_rsa", "id_dsa", "id_ecdsa", "id_ed25519":
		return true
	}
	for _, ext := range []string{".pem", ".key", ".p12", ".pfx"} {
		if strings.HasSuffix(base, ext) {
			return true
		}
	}
	return false
}
