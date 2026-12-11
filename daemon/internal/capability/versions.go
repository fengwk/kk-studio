package capability

import (
	_ "embed"
	"encoding/json"
	"fmt"
)

// capabilityVersions is generated from the shared protocol capability version registry.
//
//go:embed capability-versions.json
var capabilityVersions []byte

var registeredVersions = readCapabilityVersions()

// Version returns the canonical version registered for name.
func Version(name string) int32 {
	version, ok := registeredVersions[name]
	if !ok {
		panic(fmt.Sprintf("capability %q has no registered version", name))
	}
	return version
}

func readCapabilityVersions() map[string]int32 {
	var entries map[string]struct {
		Version int32 `json:"version"`
	}
	if err := json.Unmarshal(capabilityVersions, &entries); err != nil {
		panic(fmt.Sprintf("invalid capability version registry: %v", err))
	}
	versions := make(map[string]int32, len(entries))
	for name, entry := range entries {
		if name == "" || entry.Version <= 0 {
			panic(fmt.Sprintf("invalid capability version entry %q", name))
		}
		versions[name] = entry.Version
	}
	return versions
}
