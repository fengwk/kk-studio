package localagent

import (
	"encoding/json"
	"testing"
)

// The bridge reports every capability fact, including the permission mode, inside capabilities
// (environment/localagent-bridge/runtime.mjs probe).
func TestProbeCarriesBridgeCapabilitiesToTheServer(t *testing.T) {
	const output = `{"runtime":"claude","installed":true,"version":"2.1.330","supported":true,
		"capabilities":{"answer":true,"steer":"supported","compact":true,"nativeAgent":true,
		"piExtensions":false,"permissionMode":"bypass"}}`
	var probe ProbeResult
	if err := json.Unmarshal([]byte(output), &probe); err != nil {
		t.Fatal(err)
	}
	got := runtimeCapability("claude", probe)
	if got.GetPermissionMode() != "bypass" || got.GetSteer() != "supported" || !got.GetAnswer() || !got.GetCompact() || !got.GetNativeAgent() {
		t.Fatalf("capability=%v", got)
	}

	probe = ProbeResult{}
	if err := json.Unmarshal([]byte(`{"runtime":"pi","installed":false}`), &probe); err != nil {
		t.Fatal(err)
	}
	if got := runtimeCapability("pi", probe); got.PermissionMode != nil {
		t.Fatalf("uninstalled runtime reported permission mode %q", got.GetPermissionMode())
	}
}
