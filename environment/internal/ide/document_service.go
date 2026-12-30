package ide

import (
	"bytes"
	"context"
	"encoding/json"
	"io/fs"
	"path/filepath"

	"github.com/fengwk/kk-studio/environment/internal/ide/documents"
	"github.com/fengwk/kk-studio/environment/internal/ide/documentstore"
	"github.com/fengwk/kk-studio/environment/internal/native"
)

const documentMaxStateBytes = 64 << 20

type documentService struct {
	hub   *documents.Hub
	store *documentstore.Store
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
	store, err := documentstore.New(state, documentstore.Limits{
		MaxTextBytes: documentstore.MaxTextBytes, MaxStateBytes: documentMaxStateBytes,
	}, dataDir)
	if err != nil {
		return nil, err
	}
	return &documentService{hub: documents.New(store), store: store}, nil
}

// recoveryDraft consumes proof from the bound host only for local recovery, not as a document session.
func (d *documentService) recoveryDraft(path string, revision uint64) ([]byte, bool) {
	if d == nil || !d.store.AllowsPath(path) {
		return nil, false
	}
	draft, err := d.store.Read(path)
	if err != nil || draft.Path != path || draft.Revision != revision || !draft.Dirty {
		return nil, false
	}
	return bytes.TrimPrefix(draft.Draft, []byte("\ufeff")), true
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

// A queued announcement might outlive a filesystem rename. Use the Store's own
// policy to avoid forwarding paths or drafts now covered by private storage.
func (d *documentService) publicFrame(data []byte) []byte {
	var message struct {
		ID       string   `json:"id"`
		Paths    []string `json:"paths"`
		Document *struct {
			Path string `json:"path"`
		} `json:"document"`
	}
	if json.Unmarshal(data, &message) != nil {
		return nil
	}
	if message.Document != nil && !d.store.AllowsPath(message.Document.Path) {
		if message.ID == "" {
			return nil
		}
		data, _ = json.Marshal(struct {
			ID   string `json:"id"`
			OK   bool   `json:"ok"`
			Code string `json:"code"`
		}{ID: message.ID, Code: "UNAVAILABLE"})
	}
	if len(message.Paths) != 0 {
		paths := message.Paths[:0]
		for _, path := range message.Paths {
			if d.store.AllowsPath(path) {
				paths = append(paths, path)
			}
		}
		if len(paths) != len(message.Paths) {
			data, _ = json.Marshal(struct {
				ID    string   `json:"id"`
				OK    bool     `json:"ok"`
				Paths []string `json:"paths"`
			}{message.ID, true, paths})
		}
	}
	return data
}
