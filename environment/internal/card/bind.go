package card

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"syscall"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/id"
	"github.com/fengwk/kk-studio/environment/internal/native"
	"github.com/fengwk/kk-studio/environment/internal/uuid"
)

var ErrBindCodeInvalid = errors.New("BIND_CODE_INVALID: ask Studio for a new binding code")

// Bind validates the channel and locks local environment operations before requesting the code.
// A successful exchange creates the card or replaces its credentials.
func (s Store) Bind(ctx context.Context, studio, number string, readCode func() (string, error)) error {
	return s.bind(ctx, studio, number, readCode, true)
}

// BindUnderInstallLock performs Bind when the caller already holds the outer install.lock on the
// environments root directory (for example, installer-managed rebind).
func (s Store) BindUnderInstallLock(ctx context.Context, studio, number string, readCode func() (string, error)) error {
	return s.bind(ctx, studio, number, readCode, false)
}

func (s Store) bind(ctx context.Context, studio, number string, readCode func() (string, error), acquireLock bool) (err error) {
	origin, err := trustedOrigin(studio)
	if err != nil {
		return err
	}
	environmentID, err := id.Parse(number)
	if err != nil {
		return errors.New("environmentId must be a canonical positive decimal")
	}
	root, err := s.root(true)
	if err != nil {
		return err
	}
	if acquireLock {
		lock, err := lockBindings(root)
		if err != nil {
			return err
		}
		defer func() { err = errors.Join(err, lock.Close()) }()
	}

	// Hold the existing card lock before consuming a one-time code when the issuer
	// is already known. The authenticated response still determines the actual scope.
	key, err := findCard(root, func(m Metadata) bool {
		return m.EnvironmentID == environmentID && m.StudioOrigin == origin.String()
	})
	if err != nil && !errors.Is(err, ErrNotFound) && !errors.Is(err, ErrAmbiguous) {
		return err
	}
	var existing *Running
	if key != "" {
		existing, err = s.openID(root, key)
		if errors.Is(err, ErrRunning) {
			return fmt.Errorf("stop the daemon before rebinding: %w", err)
		}
		if err != nil {
			return err
		}
		defer func() { err = errors.Join(err, existing.Close()) }()
	}
	code, err := readCode()
	if err != nil {
		return err
	}
	if code == "" || len(code) > maxToken || strings.ContainsAny(code, "\r\n") {
		return errors.New("enter one non-empty binding code")
	}

	metadata, token, err := exchange(ctx, *origin, number, code)
	if err != nil {
		return err
	}
	if existing != nil && existing.Metadata.Selector() == metadata.Selector() {
		return s.Replace(existing, metadata, token)
	}
	key = metadata.Selector()
	target := filepath.Join(root, key)
	current, err := s.openID(root, key)
	if err == nil {
		defer func() { err = errors.Join(err, current.Close()) }()
		return s.Replace(current, metadata, token)
	}
	if !errors.Is(err, ErrNotFound) {
		return err
	}
	stage := filepath.Join(root, ".bind-"+uuid.New())
	if err := makePrivateDirectory(stage); err != nil {
		return fmt.Errorf("stage environment card: %w", err)
	}
	defer func() { err = errors.Join(err, os.RemoveAll(stage)) }()
	if err := verifyPrivate(stage, true); err != nil {
		return fmt.Errorf("stage environment card: %w", err)
	}
	data, err := json.Marshal(metadata)
	if err != nil {
		return errors.New("cannot encode card metadata")
	}
	if err := native.WritePrivateFile(filepath.Join(stage, metadataFile), append(data, '\n')); err != nil {
		return fmt.Errorf("write daemon.json: %w", err)
	}
	if err := native.WritePrivateFile(filepath.Join(stage, tokenFile), []byte(token)); err != nil {
		return fmt.Errorf("write daemon.token: %w", err)
	}
	if err := publishDirectory(stage, target); err != nil {
		return fmt.Errorf("publish environment card: %w", err)
	}
	return nil
}

func lockBindings(root string) (native.DirectoryLock, error) {
	lock, err := native.AcquireDirectoryLock(root, native.InstallLockFileName)
	if errors.Is(err, native.ErrDirectoryLockBusy) {
		return nil, errors.New("another local environment binding is in progress")
	}
	if err != nil {
		return nil, fmt.Errorf("lock local card storage: %w", err)
	}
	return lock, nil
}

func trustedOrigin(value string) (*url.URL, error) {
	invalid := errors.New("use a Studio origin (HTTPS or loopback HTTP); first binding requires a trusted channel")
	u, err := url.Parse(value)
	if err != nil || u.Hostname() == "" || u.User != nil || u.Opaque != "" || strings.ContainsAny(value, "?#") ||
		(u.EscapedPath() != "" && u.EscapedPath() != "/") {
		return nil, invalid
	}
	host := u.Hostname()
	ip, ipErr := netip.ParseAddr(host)
	if strings.HasPrefix(u.Host, "[") {
		if ipErr != nil || !ip.Is6() || ip.Zone() != "" {
			return nil, invalid
		}
	} else if strings.Contains(host, ":") {
		return nil, invalid
	}
	if port := u.Port(); port != "" {
		if n, err := strconv.ParseUint(port, 10, 16); err != nil || n == 0 {
			return nil, invalid
		}
	} else if strings.HasSuffix(u.Host, ":") {
		return nil, invalid
	}
	switch u.Scheme {
	case "https":
	case "http":
		if !strings.EqualFold(host, "localhost") && (ipErr != nil || !ip.Unmap().IsLoopback()) {
			return nil, invalid
		}
	default:
		return nil, invalid
	}
	u.Path, u.RawPath = "", ""
	return u, nil
}

func exchange(ctx context.Context, origin url.URL, id, code string) (Metadata, string, error) {
	dialer := net.Dialer{Timeout: 10 * time.Second}
	if origin.Scheme == "http" {
		// Do not trust name resolution (including hosts files) to keep localhost local.
		dialer.Control = func(_, address string, _ syscall.RawConn) error {
			addr, err := netip.ParseAddrPort(address)
			if err != nil || !addr.Addr().Unmap().IsLoopback() {
				return errors.New("plain HTTP binding requires a loopback peer")
			}
			return nil
		}
	}
	transport := &http.Transport{DialContext: dialer.DialContext, DisableKeepAlives: true, MaxResponseHeaderBytes: 32 << 10}
	client := http.Client{
		Transport: transport, Timeout: 20 * time.Second,
		CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
	}
	endpoint := origin
	endpoint.Path = "/api/daemon/bind"
	body, err := json.Marshal(map[string]string{"environmentId": id, "bindCode": code})
	if err != nil {
		return Metadata{}, "", errors.New("cannot encode bind request")
	}
	request, err := http.NewRequestWithContext(ctx, http.MethodPost, endpoint.String(), bytes.NewReader(body))
	if err != nil {
		return Metadata{}, "", errors.New("cannot create bind request")
	}
	request.Header.Set("Content-Type", "application/json")
	response, err := client.Do(request)
	if err != nil {
		// Transport errors may include input or data supplied by the peer.
		return Metadata{}, "", errors.New("could not reach Studio over the trusted channel")
	}
	defer response.Body.Close()
	switch response.StatusCode {
	case http.StatusOK:
	case http.StatusUnauthorized:
		return Metadata{}, "", ErrBindCodeInvalid
	default:
		if response.StatusCode >= 300 && response.StatusCode < 400 {
			return Metadata{}, "", errors.New("bind redirects are not followed; use the Studio origin directly")
		}
		return Metadata{}, "", fmt.Errorf("bind with Studio failed (HTTP %d)", response.StatusCode)
	}
	data, err := readBounded(response.Body, maxMetadata)
	if err != nil {
		return Metadata{}, "", fmt.Errorf("bind response from Studio: %w", err)
	}
	out := Metadata{StudioOrigin: origin.String()}
	var number string
	var token string
	if !decodeFields(data, map[string]*string{
		"environmentId": &number, "deploymentId": &out.DeploymentID, "environmentName": &out.EnvironmentName,
		"daemonToken": &token, "studioPublicKey": &out.StudioPublicKey,
	}) {
		return Metadata{}, "", errors.New("invalid bind response from Studio")
	}
	if number != id || !out.parseEnvironmentID(number) {
		return Metadata{}, "", errors.New("invalid environmentId from Studio")
	}
	if err := out.validate(out.Selector()); err != nil {
		return Metadata{}, "", fmt.Errorf("bind response from Studio: %w", err)
	}
	if !validToken(token) {
		return Metadata{}, "", errors.New("invalid daemon token from Studio")
	}
	return out, token, nil
}
