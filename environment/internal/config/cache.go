package config

import (
	"encoding/json"
	jsonv2 "encoding/json/v2"
	"errors"
	"io"
	"os"
	"regexp"
	"strconv"

	"github.com/fengwk/kk-studio/environment/internal/id"
	"github.com/fengwk/kk-studio/environment/internal/protocol"
	"github.com/fengwk/kk-studio/environment/internal/uuid"
	"google.golang.org/protobuf/encoding/protojson"
)

// JSON names and escaping can expand a cache beyond its protobuf frame size.
const maxConfigBytes = 8 * protocol.MaxFrameSize

var (
	decimalVersion = regexp.MustCompile(`^(0|[1-9][0-9]*)$`)
)

type configurationCache struct {
	EnvironmentID string          `json:"environmentId"`
	DeploymentID  string          `json:"deploymentId"`
	Version       string          `json:"version"`
	Configuration json.RawMessage `json:"configuration"`
}

// EncodeConfigurationCache persists only the foundation protocol configuration.
func EncodeConfigurationCache(environmentID int64, deploymentID string, version int64, accepted *protocol.DaemonConfiguration) ([]byte, error) {
	if environmentID <= 0 || !uuid.Canonical(deploymentID) || accepted == nil || version < 0 || len(accepted.ProtoReflect().GetUnknown()) != 0 {
		return nil, errors.New("configuration cache is invalid")
	}
	data, err := protojson.Marshal(CanonicalConfiguration(accepted))
	if err != nil {
		return nil, errors.New("cannot encode configuration snapshot")
	}
	cache, err := json.Marshal(configurationCache{EnvironmentID: strconv.FormatInt(environmentID, 10), DeploymentID: deploymentID, Version: strconv.FormatInt(version, 10), Configuration: data})
	if err != nil || len(cache) > maxConfigBytes {
		return nil, errors.New("configuration cache is invalid")
	}
	return cache, nil
}

// loadConfigurationCache reads a verified private foundation cache without creating local resources.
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
	environmentID, err := id.Parse(cache.EnvironmentID)
	if err != nil || environmentID != base.EnvironmentID || cache.DeploymentID != base.DeploymentID {
		return DaemonConfig{}, errors.New("configuration cache belongs to a different environment")
	}
	version, err := strconv.ParseInt(cache.Version, 10, 64)
	if err != nil || !decimalVersion.MatchString(cache.Version) {
		return DaemonConfig{}, errors.New("configuration cache version is invalid")
	}
	snapshot := &protocol.DaemonConfiguration{}
	if err := (protojson.UnmarshalOptions{RecursionLimit: 20}).Unmarshal(cache.Configuration, snapshot); err != nil || len(snapshot.ProtoReflect().GetUnknown()) != 0 {
		return DaemonConfig{}, errors.New("cached configuration snapshot is invalid")
	}
	return BuildEnvironmentConfig(base, version, snapshot)
}
