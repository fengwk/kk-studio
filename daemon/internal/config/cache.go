package config

import (
	"encoding/json"
	jsonv2 "encoding/json/v2"
	"errors"
	"io"
	"os"
	"regexp"
	"strconv"

	"github.com/fengwk/kk-studio/daemon/internal/protocol"
	"google.golang.org/protobuf/encoding/protojson"
	"google.golang.org/protobuf/proto"
)

// JSON field names and escaping can expand a snapshot beyond its protobuf frame size.
const maxConfigBytes = 8 * protocol.MaxFrameSize

var (
	canonicalUUID  = regexp.MustCompile(`^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$`)
	decimalVersion = regexp.MustCompile(`^(0|[1-9][0-9]*)$`)
)

type configurationCache struct {
	EnvironmentID string          `json:"environmentId"`
	Version       string          `json:"version"`
	Configuration json.RawMessage `json:"configuration"`
}

// ConfigurationWithoutMCP projects canonical identity onto the fields retained across restarts.
// The returned snapshot, like the input, is read-only.
func ConfigurationWithoutMCP(snapshot *protocol.DaemonConfiguration) *protocol.DaemonConfiguration {
	if len(snapshot.GetMcpServers()) == 0 {
		return snapshot
	}
	public := proto.CloneOf(snapshot)
	public.McpServers = nil
	return public
}

// EncodeConfigurationCache stores the accepted protocol snapshot, not the derived runtime settings.
func EncodeConfigurationCache(environmentID string, version int64, accepted *protocol.DaemonConfiguration) ([]byte, error) {
	data, err := protojson.Marshal(ConfigurationWithoutMCP(accepted))
	if err != nil {
		return nil, errors.New("cannot encode configuration snapshot")
	}
	cache, err := json.Marshal(configurationCache{EnvironmentID: environmentID, Version: strconv.FormatInt(version, 10), Configuration: data})
	if err != nil || len(cache) > maxConfigBytes {
		return nil, errors.New("configuration cache is invalid")
	}
	return cache, nil
}

// loadConfigurationCache reads the already verified issuer file without creating local resources.
func loadConfigurationCache(base DaemonConfig) (DaemonConfig, error) {
	f, err := os.Open(base.ConfigPath)
	if err != nil {
		return DaemonConfig{}, errors.New("cannot read configuration cache")
	}
	defer f.Close()
	if info, err := f.Stat(); err != nil || info.Size() > maxConfigBytes {
		return DaemonConfig{}, errors.New("configuration cache is invalid")
	}
	data, err := io.ReadAll(io.LimitReader(f, maxConfigBytes+1))
	if err != nil || len(data) > maxConfigBytes {
		return DaemonConfig{}, errors.New("configuration cache is invalid")
	}
	var cache configurationCache
	if err := jsonv2.Unmarshal(data, &cache, jsonv2.RejectUnknownMembers(true)); err != nil {
		return DaemonConfig{}, errors.New("configuration cache is invalid")
	}
	if !canonicalUUID.MatchString(cache.EnvironmentID) || cache.EnvironmentID != base.EnvironmentID {
		return DaemonConfig{}, errors.New("configuration cache belongs to a different environment")
	}
	version, err := strconv.ParseInt(cache.Version, 10, 64)
	if err != nil || !decimalVersion.MatchString(cache.Version) {
		return DaemonConfig{}, errors.New("configuration cache version is invalid")
	}
	snapshot := &protocol.DaemonConfiguration{}
	if err := (protojson.UnmarshalOptions{RecursionLimit: 20}).Unmarshal(cache.Configuration, snapshot); err != nil || len(snapshot.GetMcpServers()) != 0 {
		return DaemonConfig{}, errors.New("cached configuration snapshot is invalid")
	}
	return BuildEnvironmentConfig(base, version, snapshot)
}
