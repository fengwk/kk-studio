package localjournal

import (
	"encoding/binary"
	"errors"
	"fmt"
	"hash/crc32"
	"io"
	"os"
	"path/filepath"

	"github.com/fengwk/kk-studio/environment/internal/native"
)

const EventSegmentFrames = 16
const maxEventBytes = 8 << 20

func eventPath(dir, id string, cursor uint64) string {
	return filepath.Join(dir, fmt.Sprintf("%s.events.%020d", id, (cursor-1)/EventSegmentFrames))
}

// AppendEvents syncs every frame before the corresponding metadata is published.
func (r *Record) AppendEvents(dir, id string) error {
	for r.Persisted < r.Last {
		cursor := r.Persisted + 1
		if cursor <= r.Floor {
			r.Persisted = r.Floor
			continue
		}
		data := r.Events[cursor-r.Floor-1]
		path := eventPath(dir, id, cursor)
		if _, err := os.Lstat(path); errors.Is(err, os.ErrNotExist) {
			if err = native.WritePrivateFile(path, nil); err != nil {
				return err
			}
			if err := r.checkpoint("event-created"); err != nil {
				return err
			}
		} else if err != nil {
			return err
		}
		if err := native.VerifyPrivateFile(path); err != nil {
			return err
		}
		file, err := os.OpenFile(path, os.O_WRONLY|os.O_APPEND, 0)
		if err != nil {
			return err
		}
		header := make([]byte, 16)
		binary.LittleEndian.PutUint32(header, uint32(len(data)))
		binary.LittleEndian.PutUint64(header[4:], cursor)
		binary.LittleEndian.PutUint32(header[12:], crc32.ChecksumIEEE(data))
		payload := append(header, data...)
		var n int
		n, err = file.Write(payload)
		if err == nil && n != len(payload) {
			err = io.ErrShortWrite
		}
		if err == nil {
			err = r.checkpoint("event-appended")
		}
		if err == nil {
			err = file.Sync()
		}
		if err == nil {
			err = r.checkpoint("event-synced")
		}
		err = errors.Join(err, file.Close())
		if err == nil {
			err = r.checkpoint("event-closed")
		}
		if err != nil {
			return err
		}
		r.Persisted = cursor
	}
	return nil
}

// RemoveObsolete runs after metadata publication, so removed frames are never
// advertised as available by the durable metadata.
func (r *Record) RemoveObsolete(dir, id string) error {
	for r.RemovedSegments < r.Floor/EventSegmentFrames {
		path := eventPath(dir, id, r.RemovedSegments*EventSegmentFrames+1)
		if err := os.Remove(path); err != nil && !errors.Is(err, os.ErrNotExist) {
			return err
		}
		r.RemovedSegments++
	}
	return nil
}

// LoadEvents only recovers the range promised by metadata. A damaged record
// invalidates that range; no frames on either side are stitched together.
func (r *Record) LoadEvents(dir, id string) error {
	r.Events = nil
	r.BodyBytes = 0
	for segment := r.Floor / EventSegmentFrames; segment <= (r.Last+EventSegmentFrames-1)/EventSegmentFrames && r.Floor+uint64(len(r.Events)) < r.Last; segment++ {
		path := eventPath(dir, id, segment*EventSegmentFrames+1)
		if err := native.VerifyPrivateFile(path); err != nil {
			if errors.Is(err, os.ErrNotExist) {
				r.discardEvents()
				return nil
			}
			return err
		}
		file, err := os.OpenFile(path, os.O_RDWR, 0)
		if err != nil {
			return err
		}
		var offset int64
		damaged := false
		for {
			header := make([]byte, 16)
			_, err = io.ReadFull(file, header)
			if err == io.EOF {
				err = nil
				break
			}
			if err != nil {
				damaged = true
				break
			}
			length := binary.LittleEndian.Uint32(header)
			cursor := binary.LittleEndian.Uint64(header[4:])
			if length > maxEventBytes {
				damaged = true
				break
			}
			data := make([]byte, int(length))
			_, err = io.ReadFull(file, data)
			if err != nil || crc32.ChecksumIEEE(data) != binary.LittleEndian.Uint32(header[12:]) {
				damaged = true
				break
			}
			if cursor > r.Last {
				damaged = true
				break
			}
			if cursor > r.Floor {
				if cursor != r.Floor+uint64(len(r.Events))+1 {
					damaged = true
					break
				}
				r.Events = append(r.Events, data)
				r.BodyBytes += len(data)
			}
			offset += int64(16 + length)
		}
		if damaged {
			err = file.Truncate(offset)
			if err == nil {
				err = file.Sync()
			}
		}
		err = errors.Join(err, file.Close())
		if err != nil {
			return err
		}
		if damaged && uint64(len(r.Events)) != r.Last-r.Floor {
			r.discardEvents()
			return nil
		}
	}
	if uint64(len(r.Events)) != r.Last-r.Floor {
		r.discardEvents()
	}
	r.Persisted = r.Last
	r.RemovedSegments = r.Floor / EventSegmentFrames
	return nil
}

func (r *Record) discardEvents() {
	r.Events = nil
	r.BodyBytes = 0
	r.Floor = r.Last
	r.Persisted = r.Last
	r.RemovedSegments = r.Floor / EventSegmentFrames
}

func (r *Record) checkpoint(stage string) error {
	if r.AfterWrite != nil {
		return r.AfterWrite(stage)
	}
	return nil
}
