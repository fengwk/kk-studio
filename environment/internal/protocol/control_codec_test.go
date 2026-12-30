package protocol

import (
	"bytes"
	"testing"

	"google.golang.org/protobuf/proto"
)

const testEnvironmentID = 9007199254740993
const testUUID = "123e4567-e89b-12d3-a456-426614174000"
const testInvocationID = "runtime-call-1"
const testSHA256 = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"

func testEnvelope(kind MessageType, invocation string, payload isEnvelope_Payload) *Envelope {
	e := &Envelope{MessageType: kind, EnvironmentId: proto.Int64(testEnvironmentID), Payload: payload}
	if invocation != "" {
		e.InvocationId = proto.String(invocation)
	}
	return e
}

func TestCodec_NilPayloadRejected(t *testing.T) {
	e := testEnvelope(MessageType_SETTINGS, "", &Envelope_Settings{})
	if _, err := MarshalEnvelope(e); err == nil {
		t.Fatal("nil payload object accepted")
	}
}

func TestCodec_OpaqueJSON(t *testing.T) {
	text := ` { "b" : 2, "a":1 } `
	e := testEnvelope(MessageType_INVOKE, testInvocationID, &Envelope_Invoke{Invoke: &Invoke{CapabilityId: proto.String("fs.read"), ArgumentsJson: &text, TimeoutMillis: proto.Int64(0)}})
	data, err := MarshalEnvelope(e)
	if err != nil {
		t.Fatal(err)
	}
	got, err := UnmarshalEnvelope(data)
	if err != nil {
		t.Fatal(err)
	}
	if got.GetInvoke().GetArgumentsJson() != text {
		t.Fatalf("JSON changed: %q", got.GetInvoke().GetArgumentsJson())
	}
}

func TestCodec_UnknownProtobuf(t *testing.T) {
	e := testEnvelope(MessageType_ERROR, "", &Envelope_Error{Error: &Error{Message: proto.String("failure")}})
	data, err := proto.Marshal(e)
	if err != nil {
		t.Fatal(err)
	}
	data = append(data, 0xf8, 0x07, 0x01)
	if _, err := UnmarshalEnvelope(data); err == nil {
		t.Fatal("unknown envelope field accepted")
	}
	e.GetError().ProtoReflect().SetUnknown([]byte{0xf8, 0x07, 0x01})
	data, err = proto.Marshal(e)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := UnmarshalEnvelope(data); err == nil {
		t.Fatal("unknown nested field accepted")
	}

	invoke := testEnvelope(MessageType_INVOKE, testInvocationID, &Envelope_Invoke{Invoke: &Invoke{
		CapabilityId: proto.String("fs.read"), ArgumentsJson: proto.String(`{}`), TimeoutMillis: proto.Int64(0),
	}})
	invoke.GetInvoke().ProtoReflect().SetUnknown([]byte{0xf8, 0x07, 0x01})
	data, err = proto.Marshal(invoke)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := UnmarshalEnvelope(data); err == nil {
		t.Fatal("unknown INVOKE field accepted")
	}

	result := testEnvelope(MessageType_COMPLETED, testInvocationID, &Envelope_Completed{Completed: &Completed{Result: &CapabilityResult{
		CallId: proto.String("call-1"), Error: proto.Bool(false), DetailsJson: proto.String(`{}`),
		Contents: []*Content{{Body: &Content_Text{Text: &TextContent{Text: proto.String("ok")}}}},
	}}})
	result.GetCompleted().GetResult().Contents[0].ProtoReflect().SetUnknown([]byte{0xf8, 0x07, 0x01})
	data, err = proto.Marshal(result)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := UnmarshalEnvelope(data); err == nil {
		t.Fatal("unknown content field accepted")
	}
}

func TestCodec_JSONRequired(t *testing.T) {
	bad := testEnvelope(MessageType_INVOKE, testInvocationID, &Envelope_Invoke{Invoke: &Invoke{CapabilityId: proto.String("fs.read"), ArgumentsJson: proto.String(""), TimeoutMillis: proto.Int64(0)}})
	if _, err := MarshalEnvelope(bad); err == nil {
		t.Fatal("empty arguments JSON accepted")
	}
	dup := testEnvelope(MessageType_INVOKE, testInvocationID, &Envelope_Invoke{Invoke: &Invoke{CapabilityId: proto.String("fs.read"), ArgumentsJson: proto.String(`{"a":1,"a":2}`), TimeoutMillis: proto.Int64(0)}})
	if _, err := MarshalEnvelope(dup); err == nil {
		t.Fatal("duplicate JSON key accepted")
	}
}

func TestCodec_ScopeMismatch(t *testing.T) {
	valid := testEnvelope(MessageType_INVOKE, testInvocationID, &Envelope_Invoke{Invoke: &Invoke{CapabilityId: proto.String("fs.read"), ArgumentsJson: proto.String(`{}`), TimeoutMillis: proto.Int64(0)}})
	if _, err := MarshalEnvelope(valid); err != nil {
		t.Fatalf("valid invocation scope rejected: %v", err)
	}
	wrong := testEnvelope(MessageType_ERROR, "", &Envelope_Invoke{Invoke: &Invoke{}})
	if _, err := MarshalEnvelope(wrong); err == nil {
		t.Fatal("payload mismatch accepted")
	}
	missing := testEnvelope(MessageType_ERROR, "", &Envelope_Error{Error: &Error{Message: proto.String("x")}})
	missing.EnvironmentId = nil
	if _, err := MarshalEnvelope(missing); err == nil {
		t.Fatal("missing environment id accepted")
	}
}

func TestCodec_Settings(t *testing.T) {
	e := testEnvelope(MessageType_SETTINGS, "", &Envelope_Settings{Settings: &Settings{}})
	if _, err := MarshalEnvelope(e); err != nil {
		t.Fatalf("empty settings handshake rejected: %v", err)
	}
}

func TestCodec_InvokeOutputBudget(t *testing.T) {
	makeEnvelope := func(limit *int64) *Envelope {
		return testEnvelope(MessageType_INVOKE, testInvocationID, &Envelope_Invoke{Invoke: &Invoke{CapabilityId: proto.String("fs.read"), ArgumentsJson: proto.String(`{}`), TimeoutMillis: proto.Int64(0), MaxOutputBytes: limit}})
	}
	for _, limit := range []*int64{nil, proto.Int64(0), proto.Int64(1024)} {
		if _, err := MarshalEnvelope(makeEnvelope(limit)); err != nil {
			t.Fatalf("valid output limit %v rejected: %v", limit, err)
		}
	}
	for _, limit := range []int64{-1, maxSafeInteger + 1} {
		if _, err := MarshalEnvelope(makeEnvelope(proto.Int64(limit))); err == nil {
			t.Errorf("accepted output limit %d", limit)
		}
	}
}

func TestCodec_FoundationConfigVersionValidation(t *testing.T) {
	envelope := testEnvelope(MessageType_ENVIRONMENT_CONFIG, "", &Envelope_EnvironmentConfig{
		EnvironmentConfig: &EnvironmentConfig{Version: proto.Int64(0), Config: &DaemonConfiguration{}},
	})
	if _, err := MarshalEnvelope(envelope); err != nil {
		t.Fatalf("initial foundation configuration: %v", err)
	}
	envelope.GetEnvironmentConfig().Version = proto.Int64(-1)
	if _, err := MarshalEnvelope(envelope); err == nil {
		t.Fatal("accepted negative foundation configuration revision")
	}
}

func TestCodec_CapabilityConfig(t *testing.T) {
	request := testEnvelope(MessageType_CAPABILITY_CONFIG, "", &Envelope_CapabilityConfig{
		CapabilityConfig: &CapabilityConfig{Capability: "lsp", Version: 0},
	})
	if _, err := MarshalEnvelope(request); err != nil {
		t.Fatalf("valid capability config rejected: %v", err)
	}
	result := testEnvelope(MessageType_CAPABILITY_CONFIG_RESULT, "", &Envelope_CapabilityConfigResult{
		CapabilityConfigResult: &CapabilityConfigResult{Capability: "lsp", Version: 3},
	})
	if _, err := MarshalEnvelope(result); err != nil {
		t.Fatalf("valid success result rejected: %v", err)
	}
	failed := proto.Clone(result).(*Envelope)
	failed.GetCapabilityConfigResult().Code = "VALIDATION_FAILED"
	failed.GetCapabilityConfigResult().Field = "servers"
	if _, err := MarshalEnvelope(failed); err != nil {
		t.Fatalf("valid failure result rejected: %v", err)
	}
	for name, envelope := range map[string]*Envelope{
		"blank capability":  testEnvelope(MessageType_CAPABILITY_CONFIG, "", &Envelope_CapabilityConfig{CapabilityConfig: &CapabilityConfig{Version: 1}}),
		"negative revision": testEnvelope(MessageType_CAPABILITY_CONFIG, "", &Envelope_CapabilityConfig{CapabilityConfig: &CapabilityConfig{Capability: "lsp", Version: -1}}),
		"success field":     testEnvelope(MessageType_CAPABILITY_CONFIG_RESULT, "", &Envelope_CapabilityConfigResult{CapabilityConfigResult: &CapabilityConfigResult{Capability: "lsp", Version: 1, Field: "servers"}}),
	} {
		t.Run(name, func(t *testing.T) {
			if _, err := MarshalEnvelope(envelope); err == nil {
				t.Fatal("invalid capability config message accepted")
			}
		})
	}
}

func TestCodec_Ready(t *testing.T) {
	e := testEnvelope(MessageType_READY, "", &Envelope_Ready{Ready: &Ready{
		DaemonVersion: proto.String("1.0.0"),
		HostInfo: &HostInfo{
			OperatingSystem: OperatingSystem_LINUX,
			Architecture:    Architecture_AMD64,
			TimeZone:        proto.String("UTC"),
			UserName:        proto.String("kkdaemon"),
			HomeDirectory:   proto.String("/home/kkdaemon"),
			TempDirectory:   proto.String("/tmp"),
		},
		RuntimeStatus: &RuntimeSnapshot{Revision: proto.Int64(1), Status: &RuntimeBody{DaemonVersion: proto.String("1.0.0"), Configuration: &ConfigurationStatus{AppliedVersion: proto.Int64(0)}}},
	}})
	if _, err := MarshalEnvelope(e); err != nil {
		t.Fatal(err)
	}
	bad := testEnvelope(MessageType_READY, "", &Envelope_Ready{Ready: &Ready{DaemonVersion: proto.String("not-version")}})
	if _, err := MarshalEnvelope(bad); err == nil {
		t.Fatal("invalid READY accepted")
	}
}

func TestCodec_HeartbeatRuntimeStatus(t *testing.T) {
	e := testEnvelope(MessageType_HEARTBEAT, "", &Envelope_Heartbeat{Heartbeat: &Heartbeat{RuntimeStatus: &RuntimeSnapshot{Revision: proto.Int64(1), Status: &RuntimeBody{DaemonVersion: proto.String("1.0.0")}}}})
	if _, err := MarshalEnvelope(e); err != nil {
		t.Fatal(err)
	}
	bad := testEnvelope(MessageType_RUNTIME_STATUS, "", &Envelope_RuntimeStatus{RuntimeStatus: &RuntimeStatus{RuntimeStatus: &RuntimeSnapshot{Revision: proto.Int64(0), Status: &RuntimeBody{DaemonVersion: proto.String("1.0.0")}}}})
	if _, err := MarshalEnvelope(bad); err == nil {
		t.Fatal("zero revision accepted")
	}
}

func TestCodec_InvokeStarted(t *testing.T) {
	valid := testEnvelope(MessageType_INVOKE, testInvocationID, &Envelope_Invoke{Invoke: &Invoke{CapabilityId: proto.String("fs.read"), ArgumentsJson: proto.String(`{"x":1}`), TimeoutMillis: proto.Int64(0)}})
	if _, err := MarshalEnvelope(valid); err != nil {
		t.Fatal(err)
	}
	bad := testEnvelope(MessageType_STARTED, testInvocationID, &Envelope_Started{Started: &Started{Replayed: proto.Bool(false)}})
	if _, err := MarshalEnvelope(bad); err == nil {
		t.Fatal("false replayed accepted")
	}
}

func TestCodec_Upload(t *testing.T) {
	e := testEnvelope(MessageType_RESOURCE_UPLOAD_REQUEST, testInvocationID, &Envelope_ResourceUploadRequest{ResourceUploadRequest: &ResourceUploadRequest{TransferId: proto.String(testUUID), MediaType: proto.String("application/zip"), Name: proto.String("result.zip"), Size: proto.Int64(1), Sha256: proto.String(testSHA256)}})
	if _, err := MarshalEnvelope(e); err != nil {
		t.Fatalf("valid upload request rejected: %v", err)
	}
	bad := proto.Clone(e).(*Envelope)
	bad.GetResourceUploadRequest().Sha256 = proto.String("ABC")
	if _, err := MarshalEnvelope(bad); err == nil {
		t.Fatal("invalid sha256 accepted")
	}
}

func TestCodec_MaxMessage(t *testing.T) {
	payload := bytes.Repeat([]byte{1}, MaxFrameSize)
	if _, err := EncodeFrame(payload); err != nil {
		t.Fatalf("maximum frame rejected: %v", err)
	}
	if _, err := EncodeFrame(append(payload, 1)); err == nil {
		t.Fatal("oversized frame accepted")
	}
}

func TestCodec_BigEndianPrefix(t *testing.T) {
	frame, err := EncodeFrame([]byte{0xaa, 0xbb})
	if err != nil {
		t.Fatal(err)
	}
	if !bytes.Equal(frame[:4], []byte{0, 0, 0, 2}) {
		t.Fatalf("prefix=%x", frame[:4])
	}
}
