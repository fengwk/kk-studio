package ide

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"time"
)

const (
	managementTimeout     = 15 * time.Second
	managementBodyLimit   = 4 << 20
	managementBase        = "/__kk/ide/views"
	managementTokenHeader = "X-KK-Studio-Management-Token"
)

// ManagedViewState is the native extension's externally visible view lifecycle state.
type ManagedViewState string

const (
	ManagedViewOpen    ManagedViewState = "OPEN"
	ManagedViewClosing ManagedViewState = "CLOSING"
	ManagedViewClosed  ManagedViewState = "CLOSED"
)

// ManagedViewCloseMode selects normal editor confirmation or an explicit cleanup mode.
type ManagedViewCloseMode string

const (
	ManagedViewCloseNormal  ManagedViewCloseMode = "normal"
	ManagedViewCloseDiscard ManagedViewCloseMode = "discard"
	ManagedViewCloseExpired ManagedViewCloseMode = "expired"
)

// ManagedViewInspection is a safe snapshot returned by the code-server management extension.
type ManagedViewInspection struct {
	ViewID        string           `json:"viewId"`
	BindingEpoch  string           `json:"bindingEpoch"`
	WorkspacePath string           `json:"workspacePath"`
	State         ManagedViewState `json:"state"`
	Failures      []string         `json:"failures,omitempty"`
}

// ManagedViewCloseResult includes the cleanup outcome of a managed view close.
type ManagedViewCloseResult struct {
	ManagedViewInspection
	Mode    ManagedViewCloseMode `json:"-"`
	Cleanup struct {
		Complete                      bool `json:"complete"`
		HTTPReleased                  int  `json:"httpReleased,omitempty"`
		WebsocketsReleased            int  `json:"websocketsReleased,omitempty"`
		ManagementConnectionsReleased int  `json:"managementConnectionsReleased,omitempty"`
		ExtensionHostsReleased        int  `json:"extensionHostsReleased,omitempty"`
		TerminalsReleased             int  `json:"terminalsReleased,omitempty"`
	} `json:"cleanup"`
}

// managementClient is bound to a single authenticated session. It cannot start a process.
type managementClient struct {
	http  *http.Client
	port  int
	token string
}

func (m *codeServerManager) management(session *CodeServerSession) managementClient {
	return managementClient{http: m.client, port: session.Port, token: session.ManagementToken}
}

func (m *codeServerManager) RegisterView(ctx context.Context, generation uint64, viewID string, epoch int64, workspace string) (*ManagedViewInspection, error) {
	if _, err := ValidateViewID(viewID); err != nil {
		return nil, err
	}
	if epoch <= 0 {
		return nil, NewError("bindingEpoch must be a positive decimal string", "UNAVAILABLE")
	}
	if ctx.Err() != nil {
		return nil, ErrCancelled
	}
	// Never start or adopt another generation for an in-flight open or resume.
	m.mu.Lock()
	session := m.session
	if m.closed || m.stopping != nil || session == nil || session.Generation != generation {
		m.mu.Unlock()
		return nil, NewError("code-server generation changed during view registration", "BUSY")
	}
	client := m.management(session)
	m.mu.Unlock()
	return client.view(ctx, http.MethodPost, "/"+url.PathEscape(viewID), map[string]any{"bindingEpoch": strconv.FormatInt(epoch, 10), "workspacePath": workspace})
}

func (m *codeServerManager) InspectView(ctx context.Context, viewID string, epoch int64) (*ManagedViewInspection, error) {
	if _, err := ValidateViewID(viewID); err != nil {
		return nil, err
	}
	c, err := m.activeManagement(ctx)
	if err != nil {
		return nil, err
	}
	return c.view(ctx, http.MethodGet, "/"+url.PathEscape(viewID)+"?bindingEpoch="+strconv.FormatInt(epoch, 10), nil)
}

func (m *codeServerManager) CloseView(ctx context.Context, viewID string, epoch int64, mode ManagedViewCloseMode) (*ManagedViewCloseResult, error) {
	if _, err := ValidateViewID(viewID); err != nil {
		return nil, err
	}
	c, err := m.activeManagement(ctx)
	if err != nil {
		return nil, err
	}
	return c.closeView(ctx, viewID, epoch, mode)
}

func (m *codeServerManager) ListViews(ctx context.Context) ([]ManagedViewInspection, error) {
	c, err := m.activeManagement(ctx)
	if err != nil {
		return nil, err
	}
	return c.listViews(ctx)
}

func (m *codeServerManager) activeManagement(ctx context.Context) (managementClient, error) {
	if err := ctx.Err(); err != nil {
		return managementClient{}, ErrCancelled
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.closed {
		return managementClient{}, NewError("ide service is closed", "UNAVAILABLE")
	}
	if m.session == nil {
		return managementClient{}, NewError("code-server is not running", "UNAVAILABLE")
	}
	return m.management(m.session), nil
}

func (c managementClient) closeView(ctx context.Context, viewID string, epoch int64, mode ManagedViewCloseMode) (*ManagedViewCloseResult, error) {
	body, status, err := c.request(ctx, http.MethodDelete, "/"+url.PathEscape(viewID), map[string]any{"bindingEpoch": strconv.FormatInt(epoch, 10), "mode": mode})
	if err != nil {
		return nil, err
	}
	if status != http.StatusOK && status != http.StatusInternalServerError {
		return nil, managedFailure(status, body)
	}
	var result ManagedViewCloseResult
	if err := json.Unmarshal(body, &result); err != nil || result.ViewID == "" {
		return nil, NewError("managed code-server returned an invalid close result", "UNAVAILABLE")
	}
	var cleanupShape struct {
		Cleanup *struct {
			Complete *bool `json:"complete"`
		} `json:"cleanup"`
	}
	if err := json.Unmarshal(body, &cleanupShape); err != nil || cleanupShape.Cleanup == nil || cleanupShape.Cleanup.Complete == nil {
		return nil, NewError("managed code-server returned an invalid close result", "UNAVAILABLE")
	}
	result.Cleanup.Complete = *cleanupShape.Cleanup.Complete
	result.Mode = mode
	return &result, nil
}

func (c managementClient) listViews(ctx context.Context) ([]ManagedViewInspection, error) {
	body, status, err := c.request(ctx, http.MethodGet, "", nil)
	if err != nil {
		return nil, err
	}
	if status < 200 || status >= 300 {
		return nil, managedFailure(status, body)
	}
	var result struct {
		Views []ManagedViewInspection `json:"views"`
	}
	if err := json.Unmarshal(body, &result); err != nil || result.Views == nil {
		return nil, NewError("managed code-server returned an invalid view list", "UNAVAILABLE")
	}
	return result.Views, nil
}

func (c managementClient) view(ctx context.Context, method, path string, payload any) (*ManagedViewInspection, error) {
	body, status, err := c.request(ctx, method, path, payload)
	if err != nil {
		return nil, err
	}
	if status < 200 || status >= 300 {
		return nil, managedFailure(status, body)
	}
	var view ManagedViewInspection
	if err := json.Unmarshal(body, &view); err != nil || view.ViewID == "" {
		return nil, NewError("managed code-server returned an invalid view", "UNAVAILABLE")
	}
	return &view, nil
}

func (c managementClient) request(ctx context.Context, method, path string, payload any) ([]byte, int, error) {
	requestCtx, cancel := context.WithTimeout(ctx, managementTimeout)
	defer cancel()
	var body io.Reader
	if payload != nil {
		encoded, marshalErr := json.Marshal(payload)
		if marshalErr != nil {
			return nil, 0, NewError("managed code-server request failed", "UNAVAILABLE")
		}
		body = bytes.NewReader(encoded)
	}
	req, err := http.NewRequestWithContext(requestCtx, method, fmt.Sprintf("http://127.0.0.1:%d%s%s", c.port, managementBase, path), body)
	if err != nil {
		return nil, 0, NewError("managed code-server request failed", "UNAVAILABLE")
	}
	req.Header.Set(managementTokenHeader, c.token)
	if payload != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	res, err := c.http.Do(req)
	if err != nil {
		if ctx.Err() != nil {
			return nil, 0, ErrCancelled
		}
		return nil, 0, NewError("managed code-server is unavailable", "UNAVAILABLE")
	}
	defer res.Body.Close()
	data, err := io.ReadAll(io.LimitReader(res.Body, managementBodyLimit+1))
	if err != nil {
		if ctx.Err() != nil {
			return nil, 0, ErrCancelled
		}
		return nil, 0, NewError("managed code-server response read failed", "UNAVAILABLE")
	}
	if len(data) > managementBodyLimit {
		return nil, 0, NewError("managed code-server response is too large", "UNAVAILABLE")
	}
	return data, res.StatusCode, nil
}

func managedFailure(status int, body []byte) error {
	var result struct {
		Error string `json:"error"`
	}
	_ = json.Unmarshal(body, &result)
	code := result.Error
	if len(code) == 0 || len(code) > 64 || code[0] < 'A' || code[0] > 'Z' {
		code = "UNAVAILABLE"
	}
	for _, r := range code {
		if !(r == '_' || r >= 'A' && r <= 'Z' || r >= '0' && r <= '9') {
			code = "UNAVAILABLE"
			break
		}
	}
	mapped := "UNAVAILABLE"
	switch {
	case code == "DRAFT_STATE_UNKNOWN":
		mapped = "DIRTY"
	case code == "VIEW_CLEANUP_INCOMPLETE" || strings.HasSuffix(code, "_CLEANUP_FAILED"):
		mapped = "CLEANUP_FAILED"
	case code == "VIEW_NOT_FOUND":
		mapped = "VIEW_GONE"
	case code == "VIEW_BINDING_CONFLICT" || code == "VIEW_EPOCH_ROLLBACK" || code == "VIEW_CLOSED":
		mapped = "VIEW_IN_USE"
	case status >= 500:
		mapped = "CLEANUP_FAILED"
	}
	return NewError("managed view rejected ("+code+")", mapped)
}
