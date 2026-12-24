package ide

import (
	"crypto/subtle"
	"encoding/json"
	"errors"
	"io"
	"log/slog"
	"net"
	"net/http"
	"net/url"
	"strconv"
	"strings"

	"github.com/fengwk/kk-studio/environment/internal/uuid"
)

func (b *Bridge) handle(writer http.ResponseWriter, request *http.Request) {
	if !isBridgeLoopback(request.RemoteAddr) {
		bridgeRespond(writer, http.StatusForbidden, "forbidden")
		return
	}
	provided := strings.TrimPrefix(request.Header.Get("Authorization"), "Bearer ")
	if provided == request.Header.Get("Authorization") || len(provided) != len(b.Secret) || subtle.ConstantTimeCompare([]byte(provided), []byte(b.Secret)) != 1 {
		bridgeRespond(writer, http.StatusUnauthorized, "unauthorized")
		return
	}
	switch {
	case request.Method == http.MethodGet && request.URL.Path == "/bridge/stream":
		b.handleStream(writer, request)
	case request.Method == http.MethodPost && request.URL.Path == "/bridge/result":
		b.handleResult(writer, request)
	default:
		bridgeRespond(writer, http.StatusNotFound, "not found")
	}
}

func (b *Bridge) handleStream(writer http.ResponseWriter, request *http.Request) {
	viewID, ok := oneQuery(request.URL.Query(), "viewId")
	if !ok || !uuid.Canonical(viewID) {
		bridgeRespond(writer, http.StatusBadRequest, "viewId must be a canonical lowercase UUID")
		return
	}
	epochValues := request.URL.Query()["bindingEpoch"]
	if len(epochValues) != 1 {
		bridgeRespond(writer, http.StatusBadRequest, "bindingEpoch is required")
		return
	}
	epoch, err := parseBridgeEpoch(epochValues[0])
	if err != nil {
		bridgeRespond(writer, http.StatusBadRequest, "bindingEpoch must be a positive integer")
		return
	}
	hostIDs := request.URL.Query()["hostId"]
	if len(hostIDs) != 1 || !uuid.Canonical(hostIDs[0]) {
		bridgeRespond(writer, http.StatusBadRequest, "hostId must be a canonical lowercase UUID")
		return
	}
	stream, status, message := b.admitStream(viewID, epoch, hostIDs[0], request.URL.Query()["folder"])
	if stream == nil {
		bridgeRespond(writer, status, message)
		return
	}
	b.serveStream(writer, request, viewID, stream)
}

// serveStream streams NDJSON frames until the window retires or disconnects.
// Every handler exit detaches its stream if it is still the view's active connection.
func (b *Bridge) serveStream(writer http.ResponseWriter, request *http.Request, viewID string, stream *bridgeStream) {
	defer b.streamDisconnected(viewID, stream)
	writer.Header().Set("Content-Type", "application/x-ndjson")
	writer.Header().Set("Cache-Control", "no-store")
	writer.Header().Set("Connection", "keep-alive")
	writer.WriteHeader(http.StatusOK)
	flusher, ok := writer.(http.Flusher)
	if !ok {
		return
	}
	encodedViewID, _ := json.Marshal(viewID)
	if _, err := io.WriteString(writer, "{\"type\":\"registered\",\"viewId\":"+string(encodedViewID)+"}\n"); err != nil {
		return
	}
	flusher.Flush()
	for {
		select {
		case message := <-stream.messages:
			if _, err := writer.Write(message); err != nil {
				return
			}
			flusher.Flush()
		case <-stream.retired:
			if stream.retiredFrame {
				_, _ = io.WriteString(writer, "{\"type\":\"retired\"}\n")
				flusher.Flush()
			}
			return
		case <-request.Context().Done():
			return
		}
	}
}

func (b *Bridge) streamDisconnected(viewID string, stream *bridgeStream) {
	b.mu.Lock()
	defer b.mu.Unlock()
	view := b.views[viewID]
	if view != nil && view.stream == stream {
		slog.Info("IDE bridge host detached", "viewId", viewID, "bindingEpoch", stream.epoch, "hostId", stream.hostID, "folderCount", stream.folderCount, "zeroRoot", stream.zeroRoot, "reason", "disconnected")
		view.stream = nil
		for _, pending := range b.pending {
			if pending.viewID == viewID && pending.stream == stream && pending.op == "changeDirectory" {
				view.retireHost(view.hostID)
				view.hostID = ""
				break
			}
		}
	}
	for id, pending := range b.pending {
		if pending.viewID == viewID && pending.stream == stream && pending.op != "changeDirectory" {
			b.resolvePendingLocked(id, BridgeResult{Message: "ide window closed"})
		}
	}
}

func (b *Bridge) handleResult(writer http.ResponseWriter, request *http.Request) {
	data, status := bridgeReadBody(writer, request)
	if status != 0 {
		body := bridgeBodyError(status)
		if status == http.StatusRequestEntityTooLarge {
			status = http.StatusBadRequest
		}
		bridgeRespond(writer, status, body)
		return
	}
	var raw map[string]json.RawMessage
	if err := json.Unmarshal(data, &raw); err != nil {
		if json.Valid(data) {
			bridgeRespond(writer, http.StatusBadRequest, "invalid result")
		} else {
			bridgeRespond(writer, http.StatusBadRequest, "invalid json")
		}
		return
	}
	if raw == nil {
		bridgeRespond(writer, http.StatusBadRequest, "invalid result")
		return
	}
	var identity struct {
		ID           string `json:"id"`
		ViewID       string `json:"viewId"`
		BindingEpoch string `json:"bindingEpoch"`
		HostID       string `json:"hostId"`
	}
	if err := json.Unmarshal(data, &identity); err != nil || identity.ID == "" || !uuid.Canonical(identity.ViewID) || !uuid.Canonical(identity.HostID) {
		bridgeRespond(writer, http.StatusBadRequest, "invalid result identity")
		return
	}
	epoch, err := parseBridgeEpoch(identity.BindingEpoch)
	if err != nil {
		bridgeRespond(writer, http.StatusBadRequest, "invalid result identity")
		return
	}
	b.mu.Lock()
	view := b.views[identity.ViewID]
	if view == nil || view.epoch != epoch || view.hostID != identity.HostID || view.stream == nil {
		b.mu.Unlock()
		bridgeRespond(writer, http.StatusNoContent, "")
		return
	}
	pending := b.pending[identity.ID]
	if pending != nil && (pending.viewID != identity.ViewID || pending.epoch != epoch || pending.hostID != identity.HostID || pending.stream != view.stream) {
		b.mu.Unlock()
		bridgeRespond(writer, http.StatusNoContent, "")
		return
	}
	result, err := bridgeResultFromJSON(raw)
	if err != nil {
		b.mu.Unlock()
		bridgeRespond(writer, http.StatusBadRequest, err.Error())
		return
	}
	if pending != nil && pending.op == "changeDirectory" && result.OK && (result.Directory == "" || !matchesBridgeDirectory([]string{result.Directory}, pending.expectedDirectory) || !matchesBridgeDirectory([]string{result.Directory}, b.views[pending.viewID].directory)) {
		b.resolvePendingLocked(identity.ID, BridgeResult{Message: "directory change was not applied"})
		b.mu.Unlock()
		bridgeRespond(writer, http.StatusNoContent, "")
		return
	}
	if pending != nil {
		slog.Info("IDE bridge command replied", "viewId", pending.viewID, "bindingEpoch", pending.epoch, "hostId", pending.hostID, "action", pending.op, "operationId", identity.ID, "ok", result.OK, "code", result.Code)
		b.resolvePendingLocked(identity.ID, result)
	}
	b.mu.Unlock()
	bridgeRespond(writer, http.StatusNoContent, "")
}

func parseBridgeEpoch(value string) (int64, error) {
	epoch, err := strconv.ParseInt(value, 10, 64)
	if err != nil || epoch <= 0 || strconv.FormatInt(epoch, 10) != value {
		return 0, errors.New("invalid binding epoch")
	}
	return epoch, nil
}

func oneQuery(values url.Values, key string) (string, bool) {
	items, ok := values[key]
	return func() (string, bool) {
		if !ok || len(items) != 1 {
			return "", false
		}
		return items[0], true
	}()
}

func isBridgeLoopback(remote string) bool {
	host, _, err := net.SplitHostPort(remote)
	if err != nil {
		return false
	}
	ip := net.ParseIP(host)
	return ip != nil && ip.IsLoopback()
}
func bridgeRespond(writer http.ResponseWriter, status int, body string) {
	writer.Header().Set("Content-Type", "text/plain")
	writer.Header().Set("Cache-Control", "no-store")
	writer.WriteHeader(status)
	if body != "" {
		_, _ = io.WriteString(writer, body)
	}
}
func bridgeReadBody(writer http.ResponseWriter, request *http.Request) ([]byte, int) {
	request.Body = http.MaxBytesReader(writer, request.Body, bridgeMaxBodyBytes)
	data, err := io.ReadAll(request.Body)
	if err == nil {
		return data, 0
	}
	var maxErr *http.MaxBytesError
	if errors.As(err, &maxErr) {
		return nil, http.StatusRequestEntityTooLarge
	}
	return nil, http.StatusBadRequest
}
func bridgeBodyError(status int) string {
	if status == http.StatusRequestEntityTooLarge {
		return "bridge request body too large"
	}
	return "invalid request body"
}
