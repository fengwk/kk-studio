package main

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"mime"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"slices"
	"sort"
	"strings"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/temp"
	"github.com/fengwk/kk-studio/environment/internal/toolcli"
)

const (
	maxPluginFiles        = 32
	maxPluginTransferSize = temp.Quota
	pluginTransferTimeout = 4 * time.Second
)

type pluginCallForward func(context.Context, executionipc.Identity, executionipc.Request, *protocol.PluginTransfer) (json.RawMessage, error)

type pluginFileMetadata struct {
	Key       string `json:"key"`
	Name      string `json:"name"`
	MediaType string `json:"mediaType"`
	Size      int64  `json:"size"`
	SHA256    string `json:"sha256"`
}

type pluginFile struct {
	meta pluginFileMetadata
	file *os.File
}

func pluginCallWithTransfers(ctx context.Context, identity executionipc.Identity, request executionipc.Request,
	forward executionipc.Handler, transfer pluginCallForward, networks *networkRuntimeStore) (json.RawMessage, error) {
	if len(request.Args) < 3 || !personalMCP(request.Args[0]) || request.Args[1] != "--tool" || request.Args[2] == "" {
		return nil, executionipc.ErrInvalidArguments
	}
	coordinates := request.Args[:3]
	if len(request.Files) == 0 {
		return forward(ctx, identity, request)
	}
	listed, err := forward(ctx, identity, executionipc.Request{Operation: executionipc.MCPList, Args: coordinates[:1]})
	if err != nil {
		return nil, err
	}
	if hasPluginIssue(listed) {
		return listed, nil
	}
	schema, declared, err := exactPluginSchema(listed, coordinates[0], coordinates[2])
	if err != nil {
		return nil, executionipc.ErrInvalidArguments
	}
	args, files, err := pluginTransferArguments(request.Args[3:], request.Files, schema, declared)
	if err != nil {
		return nil, executionipc.ErrInvalidArguments
	}
	invokeArgs := append(append([]string(nil), coordinates...), args...)
	if protocol.ValidateExecutionArguments(string(executionipc.MCPCall), invokeArgs) != nil {
		return nil, executionipc.ErrInvalidArguments
	}
	if len(files) == 0 {
		return forward(ctx, identity, executionipc.Request{Operation: executionipc.MCPCall, Args: invokeArgs})
	}
	if transfer == nil || networks == nil {
		return nil, executionipc.ErrUnavailable
	}
	opened, err := openPluginFiles(files)
	if err != nil {
		return nil, executionipc.ErrInvalidArguments
	}
	defer closePluginFiles(opened)

	operation := &protocol.PluginTransfer{Phase: protocol.PluginTransferPhase_PLUGIN_TRANSFER_RESERVE}
	reserveArgs := make([]string, 0, len(opened)+len(coordinates))
	reserveArgs = append(reserveArgs, coordinates...)
	for _, file := range opened {
		metadata, marshalErr := json.Marshal(file.meta)
		if marshalErr != nil {
			return nil, executionipc.ErrInvalidArguments
		}
		reserveArgs = append(reserveArgs, string(metadata))
	}
	reserveRequest := executionipc.Request{Operation: executionipc.MCPCall, Args: reserveArgs}
	reserved, err := transfer(ctx, identity, reserveRequest, operation)
	if err != nil {
		bestEffortPluginAbort(identity, coordinates, operation, transfer)
		return nil, err
	}
	if hasPluginIssue(reserved) {
		return reserved, nil
	}
	uploads, err := parsePluginUploads(reserved, opened)
	if err != nil {
		bestEffortPluginAbort(identity, coordinates, operation, transfer)
		return nil, executionipc.ErrInvalidArguments
	}
	for i, upload := range uploads {
		if err := putPluginFile(ctx, networks, opened[i], upload); err != nil {
			bestEffortPluginAbort(identity, coordinates, operation, transfer)
			return json.RawMessage(`{"issue":"plugin input file upload failed; the tool was not executed"}`), nil
		}
	}
	if err := ctx.Err(); err != nil {
		bestEffortPluginAbort(identity, coordinates, operation, transfer)
		return nil, err
	}
	invokeRequest := executionipc.Request{Operation: executionipc.MCPCall, Args: invokeArgs}
	operation.Phase = protocol.PluginTransferPhase_PLUGIN_TRANSFER_INVOKE
	result, invokeErr := transfer(ctx, identity, invokeRequest, operation)
	if invokeErr == nil {
		return result, nil
	}
	if definitePluginFailure(invokeErr) {
		bestEffortPluginAbort(identity, coordinates, operation, transfer)
		return nil, invokeErr
	}
	statusCtx, cancel := context.WithTimeout(context.Background(), pluginTransferTimeout)
	defer cancel()
	operation.Phase = protocol.PluginTransferPhase_PLUGIN_TRANSFER_STATUS
	statusRequest := executionipc.Request{Operation: executionipc.MCPCall, Args: coordinates}
	status, statusErr := transfer(statusCtx, identity, statusRequest, operation)
	if statusErr != nil || !json.Valid(status) {
		return json.RawMessage(`{"issue":"tool result is unknown; call was not retried"}`), nil
	}
	return status, nil
}

func hasPluginIssue(result json.RawMessage) bool {
	var envelope struct {
		Issue string `json:"issue"`
	}
	return json.Unmarshal(result, &envelope) == nil && envelope.Issue != ""
}

func exactPluginSchema(listed json.RawMessage, server, name string) (json.RawMessage, []string, error) {
	var response struct {
		Server string `json:"server"`
		Tools  []struct {
			Name           string          `json:"name"`
			InputSchema    json.RawMessage `json:"inputSchema"`
			FileParameters []string        `json:"fileParameters"`
		} `json:"tools"`
	}
	if json.Unmarshal(listed, &response) != nil || response.Server != server || response.Tools == nil {
		return nil, nil, errors.New("invalid MCP tool list")
	}
	var match json.RawMessage
	var declared []string
	for _, tool := range response.Tools {
		if tool.Name == name {
			if match != nil {
				return nil, nil, errors.New("ambiguous MCP tool")
			}
			match, declared = tool.InputSchema, tool.FileParameters
		}
	}
	if !json.Valid(match) {
		return nil, nil, errors.New("MCP tool was not listed")
	}
	return match, declared, nil
}

func pluginTransferArguments(args []string, files map[string]string, schema json.RawMessage, declared []string) ([]string, map[string]string, error) {
	if len(files) == 0 {
		return append([]string(nil), args...), nil, nil
	}
	var object struct {
		Properties map[string]json.RawMessage `json:"properties"`
	}
	if json.Unmarshal(schema, &object) != nil || object.Properties == nil {
		return nil, nil, errors.New("invalid plugin schema")
	}
	values := make(map[string]string, len(args))
	keys := make([]string, 0, len(args))
	if len(args)%2 != 0 {
		return nil, nil, errors.New("invalid plugin arguments")
	}
	for i := 0; i < len(args); i += 2 {
		option, value := args[i], args[i+1]
		if !strings.HasPrefix(option, "--") || len(option) == 2 || option == "--tool" || option == "--args" {
			return nil, nil, errors.New("invalid plugin argument")
		}
		key := option[2:]
		if _, exists := values[key]; exists {
			return nil, nil, errors.New("duplicate plugin argument")
		}
		values[key] = value
		keys = append(keys, key)
	}
	fileKeys := make(map[string]string, len(files))
	for key, path := range files {
		value, exists := values[key]
		if !exists || !strings.HasPrefix(value, "@") || len(value) == 1 || !filepath.IsAbs(path) {
			return nil, nil, errors.New("invalid file argument")
		}
		property, exists := object.Properties[key]
		if !exists {
			return nil, nil, errors.New("file argument is absent from the tool schema")
		}
		if slices.Contains(declared, key) {
			delete(values, key)
			fileKeys[key] = path
			continue
		}
		isString, err := schemaIsStringProperty(property)
		if err != nil {
			return nil, nil, err
		}
		if isString {
			text, err := readPluginText(path)
			if err != nil {
				return nil, nil, err
			}
			values[key] = text
			continue
		}
		return nil, nil, errors.New("tool parameter does not support file input")
	}
	if len(fileKeys) > maxPluginFiles {
		return nil, nil, errors.New("too many file arguments")
	}
	result := make([]string, 0, len(values))
	for _, key := range keys {
		if value, exists := values[key]; exists {
			result = append(result, "--"+key, value)
		}
	}
	return result, fileKeys, nil
}

func openToolFile(path string) (*os.File, os.FileInfo, error) {
	info, err := os.Stat(path)
	if err != nil {
		return nil, nil, err
	}
	if !info.Mode().IsRegular() {
		return nil, nil, errors.New("tool input must be a regular file")
	}
	file, err := os.OpenFile(path, os.O_RDONLY|toolFileOpenFlags, 0)
	if err != nil {
		return nil, nil, err
	}
	info, err = file.Stat()
	if err != nil || !info.Mode().IsRegular() {
		_ = file.Close()
		if err != nil {
			return nil, nil, err
		}
		return nil, nil, errors.New("tool input must be a regular file")
	}
	return file, info, nil
}

func readPluginText(path string) (string, error) {
	file, _, err := openToolFile(path)
	if err != nil {
		return "", err
	}
	defer file.Close()
	data, err := toolcli.ReadArgumentText(file)
	if err != nil {
		return "", err
	}
	return string(data), nil
}

func schemaIsStringProperty(raw json.RawMessage) (bool, error) {
	var property struct {
		Type json.RawMessage   `json:"type"`
		Enum []json.RawMessage `json:"enum"`
	}
	if json.Unmarshal(raw, &property) != nil {
		return false, errors.New("invalid property schema")
	}
	isString := false
	var err error
	if len(property.Type) != 0 {
		isString, err = schemaIsString(property.Type)
		if err != nil || isString {
			return isString, err
		}
		return false, nil
	}
	if len(property.Enum) == 0 {
		return false, nil
	}
	for _, value := range property.Enum {
		var text string
		if json.Unmarshal(value, &text) != nil {
			return false, nil
		}
	}
	return true, nil
}

func schemaIsString(raw json.RawMessage) (bool, error) {
	var value string
	if json.Unmarshal(raw, &value) == nil {
		return value == "string", nil
	}
	var values []string
	if json.Unmarshal(raw, &values) != nil || len(values) == 0 {
		return false, errors.New("invalid property type")
	}
	for _, value := range values {
		if value == "string" {
			return true, nil
		}
	}
	return false, nil
}

func openPluginFiles(files map[string]string) ([]pluginFile, error) {
	opened := make([]pluginFile, 0, len(files))
	var total int64
	keys := make([]string, 0, len(files))
	for key := range files {
		keys = append(keys, key)
	}
	sort.Strings(keys)
	for _, key := range keys {
		path := files[key]
		file, info, err := openToolFile(path)
		if err != nil {
			closePluginFiles(opened)
			return nil, err
		}
		if info.Size() < 0 || info.Size() > maxPluginTransferSize-total || len(filepath.Base(path)) > 240 {
			_ = file.Close()
			closePluginFiles(opened)
			return nil, errors.New("invalid plugin file")
		}
		total += info.Size()
		digest := sha256.New()
		if _, err := io.Copy(digest, io.NewSectionReader(file, 0, info.Size())); err != nil {
			_ = file.Close()
			closePluginFiles(opened)
			return nil, err
		}
		if _, err := file.Seek(0, io.SeekStart); err != nil {
			_ = file.Close()
			closePluginFiles(opened)
			return nil, err
		}
		mediaType := "application/octet-stream"
		if info.Size() > 0 {
			var prefix [512]byte
			n, readErr := file.Read(prefix[:])
			if readErr != nil && !errors.Is(readErr, io.EOF) {
				_ = file.Close()
				closePluginFiles(opened)
				return nil, readErr
			}
			mediaType, _, _ = mime.ParseMediaType(http.DetectContentType(prefix[:n]))
			if mediaType == "" {
				_ = file.Close()
				closePluginFiles(opened)
				return nil, errors.New("unsupported plugin file media")
			}
		}
		if _, err := file.Seek(0, io.SeekStart); err != nil {
			_ = file.Close()
			closePluginFiles(opened)
			return nil, err
		}
		opened = append(opened, pluginFile{meta: pluginFileMetadata{Key: key, Name: filepath.Base(path), MediaType: mediaType, Size: info.Size(), SHA256: hex.EncodeToString(digest.Sum(nil))}, file: file})
	}
	return opened, nil
}

func closePluginFiles(files []pluginFile) {
	for _, file := range files {
		_ = file.file.Close()
	}
}

type pluginUpload struct {
	Key     string            `json:"key"`
	URL     string            `json:"url"`
	Headers map[string]string `json:"headers"`
}

func parsePluginUploads(raw json.RawMessage, files []pluginFile) ([]pluginUpload, error) {
	var response struct {
		Uploads []pluginUpload `json:"uploads"`
	}
	if json.Unmarshal(raw, &response) != nil || len(response.Uploads) != len(files) {
		return nil, errors.New("invalid plugin transfer reservation")
	}
	byKey := make(map[string]pluginUpload, len(response.Uploads))
	for _, upload := range response.Uploads {
		if _, duplicate := byKey[upload.Key]; duplicate {
			return nil, errors.New("duplicate plugin upload")
		}
		if upload.Headers == nil {
			upload.Headers = map[string]string{}
		}
		if err := validatePluginURL(upload.URL); err != nil {
			return nil, err
		}
		if err := validatePluginHeaders(upload.Headers); err != nil {
			return nil, err
		}
		byKey[upload.Key] = upload
	}
	ordered := make([]pluginUpload, len(files))
	for i, file := range files {
		upload, ok := byKey[file.meta.Key]
		if !ok {
			return nil, errors.New("missing plugin upload")
		}
		ordered[i] = upload
	}
	return ordered, nil
}

func validatePluginURL(raw string) error {
	parsed, err := url.Parse(raw)
	if err != nil || parsed.Hostname() == "" || parsed.User != nil || parsed.Opaque != "" || parsed.Fragment != "" || (parsed.Scheme != "http" && parsed.Scheme != "https") {
		return errors.New("invalid signed plugin upload URL")
	}
	return nil
}

func validatePluginHeaders(headers map[string]string) error {
	if len(headers) > 32 {
		return errors.New("invalid signed plugin headers")
	}
	for name, value := range headers {
		if name == "" || len(name) > 256 || len(value) > 8192 || strings.ContainsAny(name+value, "\r\n\x00") {
			return errors.New("invalid signed plugin headers")
		}
	}
	return nil
}

func putPluginFile(ctx context.Context, networks *networkRuntimeStore, file pluginFile, upload pluginUpload) error {
	network, release, err := networks.acquire()
	if err != nil {
		return err
	}
	defer release()
	if _, err := file.file.Seek(0, io.SeekStart); err != nil {
		return err
	}
	var body io.Reader = http.NoBody
	if file.meta.Size != 0 {
		body = io.NewSectionReader(file.file, 0, file.meta.Size)
	}
	request, err := http.NewRequestWithContext(ctx, http.MethodPut, upload.URL, body)
	if err != nil {
		return errors.New("could not prepare plugin upload")
	}
	request.ContentLength = file.meta.Size
	for name, value := range upload.Headers {
		request.Header.Set(name, value)
	}
	request.Header.Set("Content-Type", file.meta.MediaType)
	return network.WithResponse(ctx, request, func(response *http.Response) error {
		if response.StatusCode < 200 || response.StatusCode >= 300 {
			return errors.New("plugin file upload was rejected")
		}
		_, err := io.Copy(io.Discard, io.LimitReader(response.Body, 64<<10))
		return err
	})
}

func bestEffortPluginAbort(identity executionipc.Identity, coordinates []string, operation *protocol.PluginTransfer, transfer pluginCallForward) {
	ctx, cancel := context.WithTimeout(context.Background(), pluginTransferTimeout)
	defer cancel()
	operation.Phase = protocol.PluginTransferPhase_PLUGIN_TRANSFER_ABORT
	_, _ = transfer(ctx, identity, executionipc.Request{Operation: executionipc.MCPCall, Args: coordinates}, operation)
}

func definitePluginFailure(err error) bool {
	return errors.Is(err, executionipc.ErrForbidden) || errors.Is(err, executionipc.ErrUnavailable) ||
		errors.Is(err, executionipc.ErrInvalidArguments) || errors.Is(err, executionipc.ErrExecutionRequired)
}

func (pending *toolDeliveries) downloadPluginResult(ctx context.Context, networks *networkRuntimeStore, storage *temp.Manager, dir string, result json.RawMessage) (json.RawMessage, error) {
	var envelope map[string]json.RawMessage
	if json.Unmarshal(result, &envelope) != nil || envelope == nil {
		return nil, errors.New("invalid plugin result")
	}
	// Leave issues and invalid envelopes to Materialize without downloading anything.
	contentsRaw, exists := envelope["contents"]
	var failed *bool
	if !exists || envelope["issue"] != nil || json.Unmarshal(envelope["error"], &failed) != nil || failed == nil {
		return result, nil
	}
	var contents []json.RawMessage
	if json.Unmarshal(contentsRaw, &contents) != nil {
		return nil, errors.New("invalid plugin result")
	}
	for i, raw := range contents {
		var marker struct {
			Type string `json:"type"`
		}
		if json.Unmarshal(raw, &marker) != nil {
			return nil, errors.New("invalid plugin result content")
		}
		if marker.Type != "download" {
			continue
		}
		if networks == nil || storage == nil {
			return nil, errors.New("plugin download service is unavailable")
		}
		var download struct {
			URL      string            `json:"url"`
			Headers  map[string]string `json:"headers"`
			Size     *int64            `json:"size,string"`
			SHA256   string            `json:"sha256"`
			MIMEType string            `json:"mimeType"`
		}
		if json.Unmarshal(raw, &download) != nil || download.Size == nil || *download.Size < 0 || *download.Size > temp.Quota || len(download.SHA256) != sha256.Size*2 || validatePluginURL(download.URL) != nil || validatePluginHeaders(download.Headers) != nil {
			return nil, errors.New("invalid plugin download descriptor")
		}
		if _, err := hex.DecodeString(download.SHA256); err != nil || strings.ToLower(download.SHA256) != download.SHA256 {
			return nil, errors.New("invalid plugin download digest")
		}
		mediaType, _, err := mime.ParseMediaType(download.MIMEType)
		if err != nil || mediaType == "" {
			return nil, errors.New("invalid plugin download media type")
		}
		path, err := pending.downloadPluginFile(ctx, networks, storage, dir, download.URL, download.Headers, *download.Size, download.SHA256, mediaType)
		if err != nil {
			return nil, err
		}
		contents[i], _ = json.Marshal(struct {
			Type string `json:"type"`
			Text string `json:"text"`
		}{Type: "text", Text: path})
	}
	envelope["contents"], _ = json.Marshal(contents)
	return json.Marshal(envelope)
}

func (pending *toolDeliveries) downloadPluginFile(ctx context.Context, networks *networkRuntimeStore, storage *temp.Manager, dir, rawURL string, headers map[string]string, size int64, expectedDigest, mediaType string) (path string, err error) {
	network, release, err := networks.acquire()
	if err != nil {
		return "", err
	}
	defer release()
	request, err := http.NewRequestWithContext(ctx, http.MethodGet, rawURL, nil)
	if err != nil {
		return "", errors.New("could not prepare plugin download")
	}
	for name, value := range headers {
		request.Header.Set(name, value)
	}
	writer, err := storage.Reserve(dir, "plugin-download"+downloadSuffix(mediaType), size)
	if err != nil {
		return "", err
	}
	defer func() { err = errors.Join(err, writer.Close()) }()
	digest := sha256.New()
	err = network.WithResponse(ctx, request, func(response *http.Response) error {
		if response.StatusCode != http.StatusOK {
			return errors.New("plugin download was rejected")
		}
		n, copyErr := io.Copy(io.MultiWriter(writer, digest), io.LimitReader(response.Body, size+1))
		if copyErr != nil {
			return copyErr
		}
		if n != size || hex.EncodeToString(digest.Sum(nil)) != expectedDigest {
			return errors.New("plugin download integrity check failed")
		}
		return nil
	})
	if err != nil {
		return "", errors.New("plugin download failed")
	}
	var sum [sha256.Size]byte
	copy(sum[:], digest.Sum(nil))
	receipt, finish, err := writer.PublishPending(size, sum)
	if err != nil {
		return "", errors.New("plugin download could not be published")
	}
	*pending = append(*pending, finish)
	return filepath.Join(dir, receipt.RelativePath), nil
}

func downloadSuffix(mediaType string) string {
	if mediaType == "text/plain" {
		return ".txt"
	}
	extensions, _ := mime.ExtensionsByType(mediaType)
	if len(extensions) > 0 {
		return extensions[0]
	}
	return ".bin"
}
