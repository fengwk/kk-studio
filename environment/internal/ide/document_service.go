package ide

import (
	"context"
	"encoding/json"
	jsonv2 "encoding/json/v2"
	"errors"
	"io/fs"
	"os"
	"path/filepath"
	"runtime"
	"strings"

	"github.com/fengwk/kk-studio/environment/internal/ide/documents"
	"github.com/fengwk/kk-studio/environment/internal/ide/documentstore"
	"github.com/fengwk/kk-studio/environment/internal/native"
)

const documentMaxTextBytes = 2 << 20
const documentMaxStateBytes = 64 << 20

type documentService struct {
	hub      *documents.Hub
	dataDir  string
	realData string
}

func newDocumentService(dataDir, ideDir string) (*documentService, error) {
	if dataDir == "" {
		// Startup-only callers without a data directory must not create relative state.
		return nil, nil
	}
	if !filepath.IsAbs(dataDir) {
		return nil, fs.ErrInvalid
	}
	if err := native.EnsurePrivateDirectory(ideDir); err != nil {
		return nil, err
	}
	state := filepath.Join(ideDir, "documents")
	if err := prepareDocumentStateDirectory(state); err != nil {
		return nil, err
	}
	realData, err := filepath.EvalSymlinks(dataDir)
	if err != nil {
		return nil, err
	}
	store, err := documentstore.New(state, documentstore.Limits{MaxTextBytes: documentMaxTextBytes, MaxStateBytes: documentMaxStateBytes})
	if err != nil {
		return nil, err
	}
	return &documentService{hub: documents.New(store), dataDir: filepath.Clean(dataDir), realData: realData}, nil
}

// documentViewLocked applies the actual Service registry and lease, not the identity in a JSON frame.
func (s *Service) documentViewLocked(viewID string, epoch int64) *viewRecord {
	view := s.views[viewID]
	if s.closed || !view.acceptsBindingAccess(epoch) || !s.scheduler.Now().Before(view.bindingExpiresAt) {
		return nil
	}
	session := s.manager.Session()
	if session == nil || session.Generation != view.sessionGeneration {
		return nil
	}
	return view
}

func (s *Service) admitDocuments(parent context.Context, viewID string, epoch int64) (context.Context, *activeIdeStream) {
	s.mu.Lock()
	defer s.mu.Unlock()
	view := s.documentViewLocked(viewID, epoch)
	if view == nil || parent.Err() != nil {
		return nil, nil
	}
	ctx, cancel := context.WithCancel(parent)
	stream := &activeIdeStream{viewID: viewID, epoch: epoch, documents: true, cancel: cancel, done: make(chan struct{})}
	s.trackViewStreamLocked(view, stream)
	s.operations.Add(1)
	return ctx, stream
}

func (s *Service) documentsAuthorized(ctx context.Context, stream *activeIdeStream) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	return ctx.Err() == nil && s.documentViewLocked(stream.viewID, stream.epoch) != nil
}

func documentFailure(id, code string) []byte {
	if len(id) > 64 || strings.IndexFunc(id, func(r rune) bool { return r > 127 }) >= 0 {
		id = ""
	}
	result, _ := json.Marshal(struct {
		ID   string `json:"id"`
		OK   bool   `json:"ok"`
		Code string `json:"code"`
	}{ID: id, Code: code})
	return result
}

func (d *documentService) request(ctx context.Context, client *documents.Client, data []byte) []byte {
	// Parse the envelope without changing numeric offsets or the supplied text.
	// Reject duplicate names before authorizing a path.
	var fields map[string]json.RawMessage
	if jsonv2.Unmarshal(data, &fields) != nil || fields == nil {
		return documentFailure("", "INVALID")
	}
	var id, operation, path string
	for _, field := range []struct {
		name string
		dest *string
	}{{"id", &id}, {"op", &operation}, {"path", &path}} {
		for name := range fields {
			if name != field.name && strings.EqualFold(name, field.name) {
				return documentFailure(id, "INVALID")
			}
		}
		if raw := fields[field.name]; raw != nil && json.Unmarshal(raw, field.dest) != nil {
			return documentFailure(id, "INVALID")
		}
	}
	if path != "" {
		canonical, code := d.documentPath(path)
		if code != "" {
			return documentFailure(id, code)
		}
		if path != canonical {
			if operation != "open" {
				return documentFailure(id, "INVALID")
			}
			fields["path"], _ = json.Marshal(canonical)
			data, _ = json.Marshal(fields)
		}
	}
	if ctx.Err() != nil {
		return nil
	}
	reply := client.Request(ctx, data)
	// Unlike a Document reply, a disk snapshot has no path to check at egress.
	if operation == "disk" && path != "" {
		if _, code := d.documentPath(path); code != "" {
			return documentFailure(id, code)
		}
	}
	return reply
}

// publicFrame filters persisted paths that may no longer be public (for example,
// a renamed directory now replaced by a link to private state). Never forward the
// body of a reply or notification about such a document.
func (d *documentService) publicFrame(data []byte) []byte {
	var message struct {
		ID       string    `json:"id"`
		Paths    *[]string `json:"paths"`
		Document *struct {
			Path string `json:"path"`
		} `json:"document"`
	}
	if json.Unmarshal(data, &message) != nil {
		return nil
	}
	if message.Document != nil {
		if _, code := d.documentPath(message.Document.Path); code != "" {
			if message.ID == "" {
				return nil
			}
			return documentFailure(message.ID, code)
		}
	}
	if message.Paths != nil {
		paths := make([]string, 0, len(*message.Paths))
		for _, path := range *message.Paths {
			if _, code := d.documentPath(path); code == "" {
				paths = append(paths, path)
			}
		}
		if len(paths) != len(*message.Paths) {
			data, _ = json.Marshal(struct {
				ID    string   `json:"id"`
				OK    bool     `json:"ok"`
				Paths []string `json:"paths"`
			}{message.ID, true, paths})
		}
	}
	return data
}

func (d *documentService) documentPath(path string) (string, string) {
	if !filepath.IsAbs(path) || strings.ContainsRune(path, 0) {
		return "", "INVALID"
	}
	path = filepath.Clean(path)
	if d.privateDocumentPath(path) {
		return "", "UNAVAILABLE"
	}
	canonical, err := resolveDocumentPath(path)
	if err != nil || d.privateDocumentPath(canonical) {
		return "", "UNAVAILABLE"
	}
	return canonical, ""
}

// Resolve aliases in the existing prefix. A removed file may still have a shared
// draft at its former canonical path, but a dangling symlink is not that draft.
func resolveDocumentPath(path string) (string, error) {
	canonical, err := filepath.EvalSymlinks(path)
	if !errors.Is(err, fs.ErrNotExist) {
		return canonical, err
	}
	if _, statErr := os.Lstat(path); !errors.Is(statErr, fs.ErrNotExist) {
		return "", err
	}
	parent := filepath.Dir(path)
	if parent == path {
		return "", err
	}
	canonical, err = resolveDocumentPath(parent)
	if err != nil {
		return "", err
	}
	return filepath.Join(canonical, filepath.Base(path)), nil
}

func (d *documentService) privateDocumentPath(path string) bool {
	if runtime.GOOS == "windows" && (strings.HasPrefix(path, `\\?\`) || strings.HasPrefix(path, `\\.\`) ||
		strings.Contains(path[len(filepath.VolumeName(path)):], ":")) {
		return true
	}
	if runtime.GOOS == "darwin" || runtime.GOOS == "windows" {
		path = strings.ToLower(path)
	}
	for _, root := range []string{d.dataDir, d.realData} {
		if runtime.GOOS == "darwin" || runtime.GOOS == "windows" {
			root = strings.ToLower(root)
		}
		if !pathWithin(root, path) {
			continue
		}
		rel, _ := filepath.Rel(root, path)
		parts := strings.Split(rel, string(filepath.Separator))
		// The Daemon's actual managed thread worktrees hold user files; the
		// bare repository, markers and other state beside them are private.
		if len(parts) < 5 || parts[0] != "workspaces" || parts[2] != "threads" {
			return true
		}
		if _, err := parseBridgeEpoch(parts[1]); err != nil {
			return true
		}
		if _, err := parseBridgeEpoch(parts[3]); err != nil {
			return true
		}
		return privateDocumentComponents(parts[4:], true)
	}
	return privateDocumentComponents(strings.Split(path, string(filepath.Separator)), false)
}

func privateDocumentComponents(parts []string, managed bool) bool {
	for _, part := range parts {
		if runtime.GOOS == "windows" {
			part = strings.TrimRight(part, " .")
		}
		if strings.EqualFold(part, ".kk-studio") || strings.EqualFold(part, ".kk-studio-git-control") ||
			managed && strings.EqualFold(part, ".git") {
			return true
		}
	}
	return false
}
