package documents

import (
	"bytes"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"unicode/utf8"

	"github.com/fengwk/kk-studio/environment/internal/ide/documentstore"
)

const (
	maxFrame = 16 << 20
	maxEdits = 8192
	bom      = "\ufeff"
)

type request struct {
	id, op, path, text string
	revision           uint64
	digest             documentstore.Digest
	edits              []edit
}

type edit struct {
	Start int    `json:"start"`
	End   int    `json:"end"`
	Text  string `json:"text"`
}

type document struct {
	Path     string `json:"path"`
	Revision string `json:"revision"`
	Text     string `json:"text"`
	Dirty    bool   `json:"dirty"`
	Conflict bool   `json:"conflict"`
}

type diskSnapshot struct {
	Text   string `json:"text"`
	Digest string `json:"digest"`
}

type reply struct {
	ID       string        `json:"id"`
	OK       bool          `json:"ok"`
	Code     string        `json:"code,omitempty"`
	Document *document     `json:"document,omitempty"`
	Disk     *diskSnapshot `json:"disk,omitempty"`
	Paths    *[]string     `json:"paths,omitempty"`
}

type change struct {
	Op           string   `json:"op"`
	Document     document `json:"document"`
	BaseRevision string   `json:"baseRevision"`
	Edits        []edit   `json:"edits,omitempty"`
}

func snapshot(d documentstore.Document, conflict bool) document {
	return document{d.Path, strconv.FormatUint(d.Revision, 10), body(d.Draft), d.Dirty, conflict}
}

func body(raw []byte) string { return string(bytes.TrimPrefix(raw, []byte(bom))) }

func encode(v any) []byte {
	var buf bytes.Buffer
	enc := json.NewEncoder(&buf)
	enc.SetEscapeHTML(false)
	// All wire values are fixed structs containing JSON primitives.
	_ = enc.Encode(v)
	return bytes.TrimSuffix(buf.Bytes(), []byte{'\n'})
}

func codeFor(err error) string {
	switch {
	case errors.Is(err, documentstore.ErrUncertain):
		return "UNCERTAIN"
	case errors.Is(err, documentstore.ErrRevision):
		return "STALE"
	case errors.Is(err, documentstore.ErrDiskChanged):
		return "DISK_CHANGED"
	case errors.Is(err, documentstore.ErrLimit):
		return "LIMIT"
	case errors.Is(err, documentstore.ErrInvalidText), errors.Is(err, documentstore.ErrNotRegular), errors.Is(err, documentstore.ErrUnsafeSave):
		return "UNSUPPORTED"
	case errors.Is(err, os.ErrInvalid):
		return "INVALID"
	default:
		return "UNAVAILABLE"
	}
}

func decode(raw []byte) (request, string) {
	dec := json.NewDecoder(bytes.NewReader(raw))
	fields, valid := object(dec, 7)
	var r request
	r.id = requestID(fields["id"])
	var extra json.RawMessage
	if !valid || dec.Decode(&extra) != io.EOF || !utf8.Valid(raw) || r.id == "" || !readString(fields["op"], &r.op) {
		return r, "INVALID"
	}
	count := 3 // id, op, path
	if r.op == "list" {
		if len(fields) != 2 {
			return r, "INVALID"
		}
		return r, ""
	}
	if !readString(fields["path"], &r.path) || !filepath.IsAbs(r.path) || filepath.Clean(r.path) != r.path || strings.ContainsRune(r.path, 0) {
		return r, "INVALID"
	}
	// Host path limit (including Windows extended paths) also bounds wire overhead.
	if len(r.path) > 4*32767 {
		return r, "LIMIT"
	}
	switch r.op {
	case "open", "close", "disk":
	case "edit", "save", "revert":
		count++
		var rev string
		if !readString(fields["revision"], &rev) || rev == "" || rev[0] < '1' || rev[0] > '9' {
			return r, "INVALID"
		}
		var err error
		if r.revision, err = strconv.ParseUint(rev, 10, 64); err != nil {
			return r, "INVALID"
		}
		switch r.op {
		case "edit":
			count += 2
			if !readString(fields["text"], &r.text) || strings.ContainsRune(r.text, 0) {
				return r, "INVALID"
			}
			if len(r.text) > documentstore.MaxTextBytes {
				return r, "LIMIT"
			}
			var code string
			if r.edits, code = readEdits(fields["edits"]); code != "" {
				return r, code
			}
		case "revert":
			count++
			var digest string
			if !readString(fields["digest"], &digest) || len(digest) != hex.EncodedLen(len(r.digest)) || digest != strings.ToLower(digest) {
				return r, "INVALID"
			}
			if _, err := hex.Decode(r.digest[:], []byte(digest)); err != nil {
				return r, "INVALID"
			}
		}
	default:
		return r, "INVALID"
	}
	if len(fields) != count {
		return r, "INVALID"
	}
	return r, ""
}

// object rejects duplicate names, including differently escaped spellings.
func object(dec *json.Decoder, maxFields int) (map[string]json.RawMessage, bool) {
	if !delim(dec, '{') {
		return nil, false
	}
	fields := make(map[string]json.RawMessage, maxFields)
	for dec.More() {
		key, err := dec.Token()
		name, ok := key.(string)
		if err != nil || !ok || fields[name] != nil || len(fields) == maxFields {
			return fields, false
		}
		var raw json.RawMessage
		if err := dec.Decode(&raw); err != nil {
			return fields, false
		}
		fields[name] = raw
	}
	return fields, delim(dec, '}')
}

func requestID(raw []byte) string {
	var id string
	if !readString(raw, &id) || id == "" || len(id) > 64 {
		return ""
	}
	for i := range len(id) {
		if id[i] >= utf8.RuneSelf {
			return ""
		}
	}
	return id
}

func delim(dec *json.Decoder, want json.Delim) bool {
	token, err := dec.Token()
	return err == nil && token == want
}

func readEdits(raw []byte) ([]edit, string) {
	dec := json.NewDecoder(bytes.NewReader(raw))
	if !delim(dec, '[') {
		return nil, "INVALID"
	}
	var edits []edit
	total := 0
	for dec.More() {
		if len(edits) == maxEdits {
			return nil, "LIMIT"
		}
		fields, ok := object(dec, 3)
		var e edit
		if !ok || len(fields) != 3 || !offset(fields["start"], &e.Start) || !offset(fields["end"], &e.End) || e.Start > e.End || !readString(fields["text"], &e.Text) || strings.ContainsRune(e.Text, 0) {
			return nil, "INVALID"
		}
		if len(edits) != 0 {
			p := edits[len(edits)-1]
			if e.Start <= p.Start || e.Start < p.End {
				return nil, "INVALID"
			}
		}
		total += len(e.Text)
		if total > documentstore.MaxTextBytes {
			return nil, "LIMIT"
		}
		edits = append(edits, e)
	}
	if !delim(dec, ']') {
		return nil, "INVALID"
	}
	return edits, ""
}

func offset(raw []byte, out *int) bool {
	return len(raw) != 0 && raw[0] >= '0' && raw[0] <= '9' && json.Unmarshal(raw, out) == nil && *out <= documentstore.MaxTextBytes
}

func readString(raw []byte, out *string) bool {
	if len(raw) == 0 || raw[0] != '"' || !utf8.Valid(raw) || json.Unmarshal(raw, out) != nil {
		return false
	}
	// encoding/json silently replaces lone surrogate escapes. Those are not
	// edits to a UTF-8 document, even if replacement yields the supplied text.
	for i := 1; i < len(raw)-1; i++ {
		if raw[i] != '\\' {
			continue
		}
		i++
		if raw[i] != 'u' {
			continue
		}
		n, _ := strconv.ParseUint(string(raw[i+1:i+5]), 16, 16)
		i += 4
		switch {
		case n >= 0xdc00 && n <= 0xdfff:
			return false
		case n >= 0xd800 && n <= 0xdbff:
			if i+6 >= len(raw) || raw[i+1] != '\\' || raw[i+2] != 'u' {
				return false
			}
			low, _ := strconv.ParseUint(string(raw[i+3:i+7]), 16, 16)
			if low < 0xdc00 || low > 0xdfff {
				return false
			}
			i += 6
		}
	}
	return true
}

// matches walks UTF-8 once while translating UTF-16 positions. A position in
// the middle of a supplementary rune is never a valid edit boundary.
func matches(base, text string, edits []edit) bool {
	pos, units, tail := 0, 0, 0
	seek := func(want int) bool {
		for units < want && pos < len(base) {
			r, size := utf8.DecodeRuneInString(base[pos:])
			pos += size
			units++
			if r > 0xffff {
				units++
			}
		}
		return units == want
	}
	for _, e := range edits {
		if !seek(e.Start) {
			return false
		}
		var ok bool
		if text, ok = strings.CutPrefix(text, base[tail:pos]); !ok {
			return false
		}
		if text, ok = strings.CutPrefix(text, e.Text); !ok || !seek(e.End) {
			return false
		}
		tail = pos
	}
	return text == base[tail:]
}

// For admission failures, scan only the identifier (without retaining a copy
// of the request body) so the bridge can match a rejected request to its call.
func rejectedID(raw []byte) string {
	var v struct {
		ID json.RawMessage `json:"id"`
	}
	if json.Unmarshal(raw, &v) != nil {
		return ""
	}
	return requestID(v.ID)
}
