package lsp

import (
	"context"
	"errors"
	"fmt"
	"net/url"
	"os"
	"path/filepath"
	"regexp"
	"runtime"
	"sort"
	"strings"
	"unicode/utf8"

	"github.com/fengwk/kk-studio/environment/internal/textcodec"
)

// syncDocumentLocked reads and sends one document while holding the session send gate.
func (c *Client) syncDocumentLocked(ctx context.Context, abs string, allowMissing bool) error {
	if ctx.Err() != nil {
		return contextFailure(ctx)
	}
	data, err := os.ReadFile(abs)
	if err != nil {
		if errors.Is(err, os.ErrNotExist) {
			if closeErr := c.closeDocumentLocked(ctx, abs, true); closeErr != nil {
				return closeErr
			}
			if allowMissing {
				return nil
			}
		}
		return &LspError{Message: "LSP request failed: the source file could not be read", Cause: err}
	}
	decoded, _, _, decodeErr := textcodec.Decode(abs, data)
	if decodeErr != nil {
		return &LspError{Message: "LSP request failed: the source file is not valid text", Cause: decodeErr}
	}
	text := string(decoded)
	c.mu.RLock()
	doc, opened := c.documents[abs]
	c.mu.RUnlock()
	if !opened {
		return c.openDocumentLocked(ctx, abs, text)
	}
	if doc.text == text {
		return nil
	}
	uri := pathURI(abs)
	doc.text, doc.version = text, doc.version+1
	if err := c.notifyLocked(ctx, "textDocument/didChange", DidChangeTextDocumentParams{ContentChanges: []ContentChangeEvent{{Text: text}}, TextDocument: VersionedTextDocumentIdentifier{URI: uri, Version: doc.version}}); err != nil {
		return err
	}
	c.mu.Lock()
	if c.server.managedClangd {
		// A change invalidates the other overlays. It does not clear an
		// invalidation this document already has from another dependency.
		if doc.definitionRevision == c.documentRevision {
			doc.definitionRevision++
		}
		c.documentRevision++
	}
	c.documents[abs] = doc
	c.mu.Unlock()
	return c.notifyLocked(ctx, "textDocument/didSave", DidSaveTextDocumentParams{TextDocument: TextDocumentIdentifier{URI: uri}})
}

func (c *Client) openDocumentLocked(ctx context.Context, abs, text string) error {
	language := languageID(filepath.Ext(abs), c.server.ID)
	if err := c.notifyLocked(ctx, "textDocument/didOpen", DidOpenTextDocumentParams{TextDocument: TextDocumentItem{LanguageID: language, Text: text, URI: pathURI(abs), Version: 1}}); err != nil {
		return err
	}
	c.mu.Lock()
	c.documents[abs] = document{text: text, version: 1, definitionRevision: c.documentRevision}
	c.mu.Unlock()
	return nil
}

// Closing a deleted file invalidates other definitions; a synthetic close for
// rebuilding an overlay does not change the workspace contents.
func (c *Client) closeDocumentLocked(ctx context.Context, abs string, deleted bool) error {
	c.mu.RLock()
	_, opened := c.documents[abs]
	c.mu.RUnlock()
	if !opened {
		return nil
	}
	if ctx.Err() != nil {
		return contextFailure(ctx)
	}
	if err := c.notifyLocked(ctx, "textDocument/didClose", DidCloseTextDocumentParams{TextDocument: TextDocumentIdentifier{URI: pathURI(abs)}}); err != nil {
		return err
	}
	c.mu.Lock()
	delete(c.documents, abs)
	if deleted && c.server.managedClangd {
		c.documentRevision++
	}
	c.mu.Unlock()
	return nil
}

// Called after syncing the dependencies and the target under the same send
// gate. Failed close keeps the stale overlay; failed open leaves it closed so
// the next query must open it from disk rather than use a stale overlay.
func (c *Client) reopenStaleDefinitionLocked(ctx context.Context, abs string) error {
	c.mu.RLock()
	doc, opened := c.documents[abs]
	stale := opened && doc.definitionRevision != c.documentRevision
	c.mu.RUnlock()
	if !stale {
		return nil
	}
	if err := c.closeDocumentLocked(ctx, abs, false); err != nil {
		return err
	}
	if ctx.Err() != nil {
		return contextFailure(ctx)
	}
	return c.openDocumentLocked(ctx, abs, doc.text)
}

// syncOpenDocumentsLocked refreshes only open overlays; the query may sync its target separately.
func (c *Client) syncOpenDocumentsLocked(ctx context.Context, except string) error {
	c.mu.RLock()
	paths := make([]string, 0, len(c.documents))
	for path := range c.documents {
		if path != except {
			paths = append(paths, path)
		}
	}
	c.mu.RUnlock()
	sort.Strings(paths)
	for _, path := range paths {
		if err := c.syncDocumentLocked(ctx, path, true); err != nil {
			return err
		}
	}
	return nil
}

func languageID(ext, fallback string) string {
	switch strings.ToLower(ext) {
	case ".ts", ".mts", ".cts":
		return "typescript"
	case ".java":
		return "java"
	case ".go":
		return "go"
	case ".py", ".pyi":
		return "python"
	case ".rs":
		return "rust"
	case ".kt", ".kts":
		return "kotlin"
	case ".scala", ".sc":
		return "scala"
	case ".rb", ".rake":
		return "ruby"
	case ".php":
		return "php"
	case ".cs":
		return "csharp"
	case ".fs", ".fsi", ".fsx":
		return "fsharp"
	case ".vb":
		return "vb"
	case ".swift":
		return "swift"
	case ".dart":
		return "dart"
	case ".lua":
		return "lua"
	case ".pl", ".pm":
		return "perl"
	case ".r":
		return "r"
	case ".tsx":
		return "typescriptreact"
	case ".js", ".mjs", ".cjs":
		return "javascript"
	case ".jsx":
		return "javascriptreact"
	case ".c", ".h":
		return "c"
	case ".cc", ".cpp", ".cxx", ".hpp", ".hh", ".hxx":
		return "cpp"
	case ".m":
		return "objective-c"
	case ".mm":
		return "objective-cpp"
	case ".html", ".htm":
		return "html"
	case ".css":
		return "css"
	case ".scss":
		return "scss"
	case ".less":
		return "less"
	case ".json":
		return "json"
	case ".jsonc":
		return "jsonc"
	case ".xml", ".xsd", ".xsl", ".xslt":
		return "xml"
	case ".yaml", ".yml":
		return "yaml"
	case ".toml":
		return "toml"
	case ".sql":
		return "sql"
	case ".sh", ".bash", ".zsh":
		return "shellscript"
	case ".md", ".markdown":
		return "markdown"
	case ".txt":
		return "plaintext"
	case ".dockerfile":
		return "dockerfile"
	case ".vue":
		return "vue"
	case ".ex", ".exs":
		return "elixir"
	case ".erl", ".hrl":
		return "erlang"
	case ".hs", ".lhs":
		return "haskell"
	case ".ml", ".mli":
		return "ocaml"
	case ".clj", ".cljs", ".cljc":
		return "clojure"
	case ".tf", ".tfvars", ".hcl":
		return "terraform"
	case ".abap":
		return "abap"
	case ".bat", ".cmd":
		return "bat"
	case ".bib":
		return "bibtex"
	case ".coffee":
		return "coffeescript"
	case ".diff", ".patch":
		return "diff"
	case ".groovy":
		return "groovy"
	case ".hbs", ".handlebars":
		return "handlebars"
	case ".ini", ".cfg":
		return "ini"
	case ".tex":
		return "latex"
	case ".mk", ".mak":
		return "makefile"
	case ".ps1", ".psm1":
		return "powershell"
	case ".pug":
		return "jade"
	case ".cshtml", ".razor":
		return "razor"
	case ".graphql", ".gql":
		return "graphql"
	case ".jl":
		return "julia"
	case ".mat":
		return "matlab"
	case ".prisma":
		return "prisma"
	case ".svelte":
		return "svelte"
	case ".proto":
		return "proto"
	}
	return fallback
}

func documentPosition(document string, line, character int, encoding string) (Position, error) {
	lines := strings.Split(document, "\n")
	if line < 1 || line > len(lines) {
		return Position{}, &LspError{Message: fmt.Sprintf("line %d is beyond the end of the synchronized document", line)}
	}
	text := strings.TrimSuffix(lines[line-1], "\r")
	runes := []rune(text)
	if character < 1 || character-1 > len(runes) {
		return Position{}, &LspError{Message: fmt.Sprintf("character %d is beyond line %d of the synchronized document (%d code points)", character, line, len(runes))}
	}
	offset := 0
	for _, r := range runes[:character-1] {
		switch encoding {
		case "utf-8":
			offset += utf8.RuneLen(r)
		case "utf-32":
			offset++
		default:
			if r > 0xffff {
				offset += 2
			} else {
				offset++
			}
		}
	}
	return Position{Line: line - 1, Character: offset}, nil
}
func (c *Client) Definition(ctx context.Context, path string, line, character int) ([]string, error) {
	if !c.Supports("textDocument/definition") {
		return nil, &LspError{Message: fmt.Sprintf("LSP server '%s' does not advertise go-to-definition support.", c.server.ID)}
	}
	var result DefinitionResult
	var revision uint64
	err := c.callPrepared(ctx, "textDocument/definition", nil, &result, func() (any, error) {
		abs, err := filepath.Abs(path)
		if err != nil {
			return nil, &LspError{Message: "LSP request failed: the source file could not be read", Cause: err}
		}
		if !c.server.managedClangd {
			if err := c.syncDocumentLocked(ctx, abs, false); err != nil {
				return nil, err
			}
		}
		if err := c.syncOpenDocumentsLocked(ctx, abs); err != nil {
			return nil, err
		}
		if c.server.managedClangd {
			if err := c.syncDocumentLocked(ctx, abs, false); err != nil {
				return nil, err
			}
			if err := c.reopenStaleDefinitionLocked(ctx, abs); err != nil {
				return nil, err
			}
		}
		c.mu.RLock()
		doc := c.documents[abs]
		encoding := c.positionEncoding
		revision = c.documentRevision
		c.mu.RUnlock()
		pos, err := documentPosition(doc.text, line, character, encoding)
		if err != nil {
			return nil, err
		}
		return DefinitionParams{TextDocument: TextDocumentIdentifier{URI: pathURI(abs)}, Position: pos}, nil
	})
	if err != nil {
		return nil, err
	}
	if len(result) == 0 && c.projectImportFailed.Load() {
		return nil, &LspError{Message: "LSP project import failed"}
	}
	locations := c.formatDefinitionLocations(result)
	if c.server.managedClangd {
		// The gate is not held while waiting for the server. Do not return
		// coordinates from a request superseded by another document sync.
		c.mu.RLock()
		stale := revision != c.documentRevision
		c.mu.RUnlock()
		if stale {
			return nil, &LspError{Message: "LSP definition became stale while open documents changed"}
		}
	}
	return locations, nil
}
func (c *Client) WorkspaceSymbols(ctx context.Context, query string, limit int) ([]string, error) {
	if !c.Supports("workspace/symbol") {
		return nil, &LspError{Message: fmt.Sprintf("LSP server '%s' does not advertise workspace symbol support.", c.server.ID)}
	}
	var result WorkspaceSymbolsResult
	err := c.callPrepared(ctx, "workspace/symbol", nil, &result, func() (any, error) {
		if err := c.syncOpenDocumentsLocked(ctx, ""); err != nil {
			return nil, err
		}
		return WorkspaceSymbolParams{Query: query}, nil
	})
	if err != nil {
		return nil, err
	}
	if len(result) == 0 && c.projectImportFailed.Load() {
		return nil, &LspError{Message: "LSP project import failed"}
	}
	return formatSymbols(result, limit), nil
}

var (
	jdtURI         = regexp.MustCompile(`jdt://\S+`)
	locationSuffix = regexp.MustCompile(`:[0-9]+:[0-9]+$`)
)

type classTarget struct {
	uri string
	jdt bool
}

func parseClassTarget(target string) (classTarget, error) {
	if strings.TrimSpace(target) == "" {
		return classTarget{}, errors.New("target must not be blank")
	}
	// An absolute filename may itself contain the text jdt://.
	if !filepath.IsAbs(target) && !strings.HasPrefix(target, "file:") {
		if match := jdtURI.FindString(target); match != "" {
			uri := locationSuffix.ReplaceAllString(match, "")
			parsed, err := url.Parse(uri)
			if err != nil || parsed.User != nil {
				return classTarget{}, errors.New("target must contain a valid jdt:// URI")
			}
			return classTarget{uri: uri, jdt: true}, nil
		}
	}
	localPath := target
	if strings.HasPrefix(target, "file:") {
		parsed, err := url.Parse(target)
		if err != nil || !strings.HasPrefix(target, "file://") || (parsed.Host != "" && !strings.EqualFold(parsed.Host, "localhost")) || parsed.User != nil || parsed.RawQuery != "" || parsed.ForceQuery || parsed.Fragment != "" {
			return classTarget{}, errors.New("target must be a valid local file:// URI")
		}
		localPath = localFilePath(parsed.Path)
		if !filepath.IsAbs(localPath) {
			return classTarget{}, errors.New("target must be a valid local file:// URI")
		}
	} else if !filepath.IsAbs(localPath) {
		return classTarget{}, errors.New("target must be an absolute class path, a file:// URI, or a jdt:// URI")
	}
	info, err := os.Stat(localPath)
	if err != nil || !info.Mode().IsRegular() {
		return classTarget{}, errors.New("target is not a readable class file")
	}
	return classTarget{uri: pathURI(localPath)}, nil
}

func (c *Client) JavaDecompile(ctx context.Context, target classTarget) (string, error) {
	var result string
	var err error
	if target.jdt {
		if !c.jdtls {
			return "", &LspError{Message: "Decompiling a jdt:// target requires jdtls"}
		}
		err = c.Call(ctx, "java/classFileContents", TextDocumentIdentifier{URI: target.uri}, &result)
	} else {
		err = c.Call(ctx, "workspace/executeCommand", ExecuteCommandParams{Command: "java.decompile", Arguments: []string{target.uri}}, &result)
	}
	if err != nil {
		return "", err
	}
	if strings.TrimSpace(result) == "" {
		return "", &LspError{Message: "Could not load or decompile the class target"}
	}
	return result, nil
}

func (c *Client) formatDefinitionLocations(result DefinitionResult) []string {
	return formatLocationsWithColumn(result, func(uri string, line, character int) int {
		return c.definitionColumn(uri, line, character)
	})
}

func (c *Client) definitionColumn(uri string, line, character int) int {
	fallback := character + 1
	parsed, err := url.Parse(uri)
	if err != nil || parsed.Scheme != "file" {
		return fallback
	}
	path, err := fileURIPath(parsed)
	if err != nil {
		return fallback
	}
	data, err := os.ReadFile(path)
	if err != nil {
		return fallback
	}
	decoded, _, _, decodeErr := textcodec.Decode(path, data)
	if decodeErr != nil {
		return fallback
	}
	lines := strings.Split(string(decoded), "\n")
	if line < 0 || line >= len(lines) {
		return fallback
	}
	text := strings.TrimSuffix(lines[line], "\r")
	c.mu.RLock()
	encoding := c.positionEncoding
	c.mu.RUnlock()
	column, ok := documentColumn(text, character, encoding)
	if !ok {
		return fallback
	}
	return column
}

func documentColumn(text string, offset int, encoding string) (int, bool) {
	if offset < 0 {
		return 0, false
	}
	column := 1
	for _, r := range text {
		if offset == 0 {
			return column, true
		}
		width := 1
		switch encoding {
		case "utf-8":
			width = utf8.RuneLen(r)
		case "utf-32":
		default:
			if r > 0xffff {
				width = 2
			}
		}
		if offset < width {
			return 0, false
		}
		offset -= width
		column++
	}
	return column, offset == 0
}

func formatLocationsWithColumn(result DefinitionResult, column func(string, int, int) int) []string {
	out := make([]string, 0, len(result))
	for _, item := range result {
		var uri string
		var locationRange *Range
		if item.Link != nil {
			uri = item.Link.TargetURI
			locationRange = &item.Link.TargetSelectionRange
		} else if item.Location != nil {
			uri = item.Location.URI
			locationRange = item.Location.Range
		} else {
			continue
		}
		out = append(out, locationTextWithColumn(uri, locationRange, column))
	}
	if len(out) == 0 {
		return []string{"No results found"}
	}
	return out
}

func locationTextWithColumn(uri string, locationRange *Range, column func(string, int, int) int) string {
	if uri == "" {
		return "unknown"
	}
	location := locationPath(uri)
	if locationRange == nil || locationRange.Start == nil {
		return location
	}
	line := locationRange.Start.Line
	return fmt.Sprintf("%s:%d:%d", location, line+1, column(uri, line, locationRange.Start.Character))
}
func locationPath(value string) string {
	u, err := url.Parse(value)
	if err == nil && u.Scheme == "file" {
		path, e := fileURIPath(u)
		if e == nil {
			return path
		}
	}
	return value
}

func fileURIPath(uri *url.URL) (string, error) {
	if uri.Scheme != "file" || uri.Path == "" {
		return "", errors.New("invalid file URI")
	}
	path, err := url.PathUnescape(uri.Path)
	if err != nil {
		return "", err
	}
	return localFilePath(path), nil
}

func localFilePath(path string) string {
	if runtime.GOOS == "windows" && len(path) >= 3 && path[0] == '/' && path[2] == ':' {
		path = path[1:]
	}
	return filepath.FromSlash(path)
}
func formatSymbols(result WorkspaceSymbolsResult, limit int) []string {
	if limit <= 0 || len(result) == 0 {
		return []string{"No symbols found"}
	}
	kinds := []string{"File", "Module", "Namespace", "Package", "Class", "Method", "Property", "Field", "Constructor", "Enum", "Interface", "Function", "Variable", "Constant", "String", "Number", "Boolean", "Array", "Object", "Key", "Null", "EnumMember", "Struct", "Event", "Operator", "TypeParameter"}
	out := make([]string, 0, min(len(result), limit))
	for _, item := range result {
		name := item.Name
		if name == "" {
			name = "unknown"
		}
		kind := item.Kind.String
		if kind == "" {
			if item.Kind.IsNumber && item.Kind.Number >= 1 && item.Kind.Number <= len(kinds) {
				kind = kinds[item.Kind.Number-1]
			} else {
				kind = "unknown"
			}
		}
		uri := item.Location.URI
		if uri == "" {
			uri = "unknown"
		}
		out = append(out, fmt.Sprintf("%s (%s) - %s", name, kind, uri))
		if len(out) == limit {
			break
		}
	}
	if len(out) == 0 {
		return []string{"No symbols found"}
	}
	return out
}
