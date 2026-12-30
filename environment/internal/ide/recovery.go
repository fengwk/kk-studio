package ide

import (
	"context"
	"errors"
	"log/slog"
	"os"
	"strings"

	"github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/uuid"
)

// The key is a directory entry, never a path supplied to a filesystem operation.
func recoveryKey(key string) (string, bool) {
	if strings.HasPrefix(key, ".") && strings.HasSuffix(key, ".prior") {
		return strings.TrimSuffix(key[1:], ".prior"), true
	}
	if strings.HasSuffix(key, ".json") {
		return strings.TrimSuffix(key, ".json"), false
	}
	return "", false
}

// Serialize compare-and-remove with snapshot publication, including rollback links.
// The original view may already be gone or belong to a previous daemon process.
func (s *Service) recovery(ctx context.Context, actor int64, q *protocol.IdeRecoveryRequest) (*protocol.IdeResult, error) {
	unavailable := NewError("recovery copy is unavailable or changed", "UNAVAILABLE")
	if actor <= 0 || q == nil {
		return nil, unavailable
	}
	s.recoveryMu.Lock()
	defer s.recoveryMu.Unlock()
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	ok := true
	out := &protocol.IdeRecoveryResponse{}
	result := &protocol.IdeResult{Ok: &ok, Recovery: out}
	if q.Key == "" {
		if q.Delete || q.Version != "" || q.Document != 0 || q.Offset != 0 {
			return nil, unavailable
		}
		entries, err := os.ReadDir(recoveryDirectory(s.cfg))
		if errors.Is(err, os.ErrNotExist) {
			return result, nil
		}
		if err != nil {
			return nil, unavailable
		}
		for _, entry := range entries {
			if err := ctx.Err(); err != nil {
				return nil, err
			}
			key := entry.Name()
			id, prior := recoveryKey(key)
			if key <= q.Cursor || !uuid.Canonical(id) {
				continue
			}
			b, err := readRecoveryBackup(s.cfg, id, s.recoveryQuota, prior)
			if err != nil {
				slog.Warn("IDE recovery skipped unreadable record", "reason", err)
				continue
			}
			if b == nil || b.ActorID != actor || b.Environment != s.cfg.Selector() || !uuid.Canonical(b.Version) {
				continue
			}
			out.Entries = append(out.Entries, &protocol.IdeRecoveryEntry{Key: key, Version: b.Version, CreatedAt: b.CreatedAt, Complete: b.Complete, Documents: int32(len(b.Documents))})
			if len(out.Entries) == 64 {
				out.Cursor = key
				break
			}
		}
		return result, nil
	}
	id, prior := recoveryKey(q.Key)
	if q.Cursor != "" || !uuid.Canonical(id) || !uuid.Canonical(q.Version) {
		return nil, unavailable
	}
	b, err := readRecoveryBackup(s.cfg, id, s.recoveryQuota, prior)
	if err != nil || b == nil || b.ActorID != actor || b.Environment != s.cfg.Selector() || b.Version != q.Version {
		return nil, unavailable
	}
	if q.Delete {
		if q.Document != 0 || q.Offset != 0 {
			return nil, unavailable
		}
		path, err := recoveryPath(s.cfg, id)
		if err != nil {
			return nil, err
		}
		if prior {
			path = recoveryPriorPath(path)
		}
		if ctx.Err() != nil || os.Remove(path) != nil {
			return nil, unavailable
		}
		return result, nil
	}
	if q.Document < 0 || int(q.Document) >= len(b.Documents) {
		return nil, unavailable
	}
	doc := b.Documents[q.Document]
	start := int(q.Offset)
	if start < 0 || start > len(doc.Text) {
		return nil, unavailable
	}
	end := start + min(len(doc.Text)-start, 256<<10)
	out.Path = doc.Path
	out.Content = []byte(doc.Text[start:end])
	out.More = end < len(doc.Text)
	return result, nil
}
