package config

import (
	"fmt"
	"strings"

	"github.com/fengwk/kk-studio/environment/internal/protocol"
	"google.golang.org/protobuf/proto"
)

const maxEnvironmentConfigVersion int64 = 1<<53 - 1

// EnvironmentConfigError reports a stable field and rule code without echoing configuration values.
type EnvironmentConfigError struct {
	Code  string
	Field string
}

func (e *EnvironmentConfigError) Error() string { return fmt.Sprintf("%s is invalid", e.Field) }

// CanonicalConfiguration clones and normalizes the fields owned by foundation configuration.
func CanonicalConfiguration(input *protocol.DaemonConfiguration) *protocol.DaemonConfiguration {
	if input == nil {
		return nil
	}
	wire := proto.Clone(input).(*protocol.DaemonConfiguration)
	if proxy, err := parseProxy(wire.ProxyUrl); err == nil {
		wire.ProxyUrl = proxy
	}
	return wire
}

// BuildEnvironmentConfig validates a foundation snapshot and creates a candidate over base paths.
func BuildEnvironmentConfig(base DaemonConfig, version int64, input *protocol.DaemonConfiguration) (DaemonConfig, error) {
	if version < 0 || version > maxEnvironmentConfigVersion {
		return DaemonConfig{}, &EnvironmentConfigError{Code: "INVALID_VERSION", Field: "version"}
	}
	if input == nil || len(input.ProtoReflect().GetUnknown()) != 0 {
		return DaemonConfig{}, &EnvironmentConfigError{Code: "VALIDATION_FAILED", Field: "config"}
	}
	proxy, err := parseProxy(input.ProxyUrl)
	if err != nil {
		return DaemonConfig{}, &EnvironmentConfigError{Code: "VALIDATION_FAILED", Field: "proxyUrl"}
	}
	bashSetting := input.BashExecutable
	if bashSetting != nil && (strings.TrimSpace(*bashSetting) == "" || hasControl(*bashSetting)) {
		return DaemonConfig{}, &EnvironmentConfigError{Code: "VALIDATION_FAILED", Field: "bashExecutable"}
	}
	base.ConfigVersion = version
	base.BashExecutable = nil
	if bash, err := ResolveBash(bashSetting); err == nil {
		base.BashExecutable = &bash
	}
	base.BashExecutableSetting = cloneString(bashSetting)
	base.ProxyURL = proxy
	return base, nil
}

func cloneString(value *string) *string {
	if value == nil {
		return nil
	}
	copy := *value
	return &copy
}
