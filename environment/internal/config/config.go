package config

import (
	"github.com/fengwk/kk-studio/environment/internal/card"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
)

// DaemonConfig is the immutable foundation configuration shared with the runtime.
type DaemonConfig struct {
	EnvironmentID int64
	DeploymentID  string
	ConfigVersion int64
	DataDir       string
	ConfigPath    string
	// SkipConfigCacheWrites keeps an untrusted cache path from blocking live configuration.
	SkipConfigCacheWrites bool
	BashExecutable        *string
	BashExecutableSetting *string
	// LoginEnvironmentDigest tracks the runtime sample without retaining it in the configuration.
	LoginEnvironmentDigest [32]byte
	ProxyURL               *string
	DistributionDir        string
}

// Selector returns the card key for local lifecycle operations.
func (c DaemonConfig) Selector() string { return card.Selector(c.DeploymentID, c.EnvironmentID) }

// ProtocolConfiguration returns the foundation configuration currently applied by the daemon.
func (c DaemonConfig) ProtocolConfiguration() *protocol.DaemonConfiguration {
	return &protocol.DaemonConfiguration{
		BashExecutable: cloneString(c.BashExecutableSetting),
		ProxyUrl:       cloneString(c.ProxyURL),
	}
}

// LSPServerConfig contains one configured language server and its discovery rules.
// Declaration order matters because the first matching server wins.
type LSPServerConfig struct {
	ID                string
	Command           []string
	Extensions        []string
	RootMarkers       []string
	FirstMatchMarkers []string
	Env               map[string]string
}
