package runtime

import (
	"context"
	"errors"
	"fmt"

	"github.com/fengwk/kk-studio/environment/internal/protocol"
)

func (r *Runtime) handleSettings(e *protocol.Envelope) error {
	if e.EnvironmentId == nil || *e.EnvironmentId == "" || *e.EnvironmentId != r.options.EnvironmentID {
		return errors.New("settings environmentId is missing or does not match")
	}
	settings, ok := e.Payload.(*protocol.Envelope_Settings)
	if !ok || settings.Settings == nil {
		return errors.New("settings payload is required")
	}
	r.mu.Lock()
	defer r.mu.Unlock()
	if r.bound {
		// SETTINGS does not repeat the environment binding handshake.
		return nil
	}
	r.bound = true
	r.ready = false
	return nil
}

func (r *Runtime) handleEnvironmentConfig(ctx context.Context, e *protocol.Envelope) error {
	payload, ok := e.Payload.(*protocol.Envelope_EnvironmentConfig)
	if !ok || payload.EnvironmentConfig == nil || payload.EnvironmentConfig.Config == nil || payload.EnvironmentConfig.Version == nil {
		return r.sendBoundError(nil, "environment configuration is invalid")
	}
	version := payload.EnvironmentConfig.GetVersion()
	if version < 0 {
		return r.sendBoundError(nil, "environment configuration is invalid")
	}
	result, err := r.options.EnvironmentConfig.Submit(ctx, version, payload.EnvironmentConfig.Config)
	if err != nil {
		return err
	}
	switch result.Kind {
	case ConfigFailed:
		return r.sendStatus()
	case ConfigFatal:
		return fmt.Errorf("%w: environment configuration is inconsistent", ErrRuntimeFatal)
	}

	// The manager has already published the accepted configuration and its status.
	r.mu.Lock()
	first := !r.ready
	if !first && (result.Kind == ConfigConfirmed || result.Kind == ConfigStale) {
		r.mu.Unlock()
		return nil
	}
	r.ready = true
	r.mu.Unlock()
	if first {
		return r.sendReady()
	}
	return r.sendStatus()
}
