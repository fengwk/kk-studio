package protocol

import (
	"io"
	"strings"
	"testing"

	"google.golang.org/protobuf/proto"
)

func TestCodec_UnsafeValues(t *testing.T) {
	for _, tc := range []struct {
		name   string
		invoke *Invoke
	}{
		{"negative-timeout", &Invoke{CapabilityId: proto.String("fs.read"), ArgumentsJson: proto.String(`{}`), TimeoutMillis: proto.Int64(-1)}},
		{"invalid-capability", &Invoke{CapabilityId: proto.String("FS.READ"), ArgumentsJson: proto.String(`{}`), TimeoutMillis: proto.Int64(0)}},
		{"non-object-arguments", &Invoke{CapabilityId: proto.String("fs.read"), ArgumentsJson: proto.String(`[]`), TimeoutMillis: proto.Int64(0)}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			e := testEnvelope(MessageType_INVOKE, testInvocationID, &Envelope_Invoke{Invoke: tc.invoke})
			if _, err := MarshalEnvelope(e); err == nil {
				t.Fatal("unsafe invoke accepted")
			}
		})
	}
}

func TestCodec_WireBounds(t *testing.T) {
	for _, b := range [][]byte{nil, {0, 0, 0, 0}, {0, 0, 0, 1, 0, 0}} {
		if _, err := UnmarshalEnvelope(b); err == nil {
			t.Errorf("accepted wire %x", b)
		}
	}
	tooMany := make([]*Content, 65)
	for i := range tooMany {
		tooMany[i] = &Content{Body: &Content_Text{Text: &TextContent{Text: proto.String("")}}}
	}
	e := testEnvelope(MessageType_COMPLETED, testInvocationID, &Envelope_Completed{Completed: &Completed{Result: &CapabilityResult{CallId: proto.String("call"), Error: proto.Bool(false), DetailsJson: proto.String(`{}`), Contents: tooMany}}})
	if _, err := MarshalEnvelope(e); err == nil {
		t.Fatal("oversized contents accepted")
	}
}

func TestCodec_EncodedEnvelopeFrameLimit(t *testing.T) {
	arguments := `{"x":"` + strings.Repeat("x", MaxFrameSize-9) + `"}`
	envelope := testEnvelope(MessageType_INVOKE, testInvocationID, &Envelope_Invoke{Invoke: &Invoke{CapabilityId: proto.String("fs.read"), ArgumentsJson: &arguments, TimeoutMillis: proto.Int64(0)}})
	if _, err := MarshalEnvelope(envelope); err == nil {
		t.Fatal("envelope larger than the frame limit accepted")
	}
	payload, err := proto.Marshal(envelope)
	if err != nil {
		t.Fatal(err)
	}
	if err := WriteFrame(io.Discard, payload); err == nil {
		t.Fatal("oversized frame accepted")
	}
	if _, err := UnmarshalEnvelope([]byte{0}); err == nil {
		t.Fatal("invalid protobuf payload accepted")
	}
}

func TestCodec_RuntimeConfigStatus(t *testing.T) {
	s := &RuntimeSnapshot{Revision: proto.Int64(1), Status: &RuntimeBody{DaemonVersion: proto.String("1.0.0"), Configuration: &ConfigurationStatus{ProxyUrl: proto.String("http://proxy:8080")}}}
	e := testEnvelope(MessageType_RUNTIME_STATUS, "", &Envelope_RuntimeStatus{RuntimeStatus: &RuntimeStatus{RuntimeStatus: s}})
	if _, err := MarshalEnvelope(e); err == nil {
		t.Fatal("proxy without applied version accepted")
	}
}

func TestCodec_TempPublicationWithoutTicketReference(t *testing.T) {
	publication := &TempPublication{
		RequestId:      testEnvironmentID,
		OperationId:    "223e4567-e89b-12d3-a456-426614174000",
		ManagedEntryId: "323e4567-e89b-12d3-a456-426614174000",
		Filename:       "document.pdf",
		MediaType:      "application/pdf",
		SizeBytes:      proto.Int64(42),
		Sha256:         testSHA256,
		RelativePath:   "documents/document.pdf",
		ExpiresAtMs:    1,
	}
	envelope := testEnvelope(MessageType_TEMP_PUBLICATION, "", &Envelope_TempPublication{TempPublication: publication})
	encoded, err := MarshalEnvelope(envelope)
	if err != nil {
		t.Fatalf("publication without ticket reference rejected: %v", err)
	}
	decoded, err := UnmarshalEnvelope(encoded)
	if err != nil {
		t.Fatalf("publication without ticket reference failed to decode: %v", err)
	}
	if !proto.Equal(decoded.GetTempPublication(), publication) {
		t.Fatalf("publication changed during round trip: got %v, want %v", decoded.GetTempPublication(), publication)
	}
}

func TestCodec_ExecutionExitAckRequiresInvocationIdentity(t *testing.T) {
	valid := testEnvelope(MessageType_EXECUTION_EXIT_ACK, testInvocationID, &Envelope_ExecutionExitAck{ExecutionExitAck: &ExecutionExitAck{}})
	encoded, err := MarshalEnvelope(valid)
	if err != nil {
		t.Fatalf("valid exit acknowledgement rejected: %v", err)
	}
	decoded, err := UnmarshalEnvelope(encoded)
	if err != nil || decoded.MessageType != MessageType_EXECUTION_EXIT_ACK {
		t.Fatalf("exit acknowledgement round trip: envelope=%v err=%v", decoded, err)
	}
	missingID := testEnvelope(MessageType_EXECUTION_EXIT_ACK, "", &Envelope_ExecutionExitAck{ExecutionExitAck: &ExecutionExitAck{}})
	if _, err := MarshalEnvelope(missingID); err == nil {
		t.Fatal("exit acknowledgement without invocationId accepted")
	}
}

func TestCodec_InvocationEvents(t *testing.T) {
	for _, e := range []*Envelope{
		testEnvelope(MessageType_PROGRESS, testInvocationID, &Envelope_Progress{Progress: &Progress{Result: &CapabilityResult{CallId: proto.String("call"), Error: proto.Bool(false), DetailsJson: proto.String(`{}`), Contents: []*Content{{Body: &Content_Resource{Resource: &ResourceContent{UploadId: proto.String(testEnvironmentID), MediaType: proto.String("application/zip"), Name: proto.String("a.zip"), Size: proto.Int64(1), Sha256: proto.String(testSHA256)}}}}}}}),
		testEnvelope(MessageType_FAILED, testInvocationID, &Envelope_Failed{Failed: &Failed{Message: proto.String("")}}),
		testEnvelope(MessageType_CANCELLED, testInvocationID, &Envelope_Cancelled{Cancelled: &Cancelled{Reason: proto.String("")}}),
	} {
		if _, err := MarshalEnvelope(e); err == nil {
			t.Errorf("accepted invalid event %s", e.MessageType)
		}
	}
}

func TestCodec_UpdatePolicy(t *testing.T) {
	for _, e := range []*Envelope{
		testEnvelope(MessageType_UPDATE, "", &Envelope_Update{Update: &Update{OperationId: proto.String(testEnvironmentID), TargetVersion: proto.String("1.0.0")}}),
	} {
		if _, err := MarshalEnvelope(e); err != nil {
			t.Fatalf("valid message rejected: %v", err)
		}
	}
	bad := testEnvelope(MessageType_UPDATE_RESULT, "", &Envelope_UpdateResult{UpdateResult: &UpdateResult{OperationId: proto.String("op"), Phase: UpdatePhase_UPDATE_FAILED, Message: proto.String("bad\nmessage")}})
	if _, err := MarshalEnvelope(bad); err == nil {
		t.Fatal("control character in update result accepted")
	}
}

func TestCodec_Error(t *testing.T) {
	e := testEnvelope(MessageType_ERROR, "", &Envelope_Error{Error: &Error{Message: proto.String("")}})
	if _, err := MarshalEnvelope(e); err == nil {
		t.Fatal("empty ERROR accepted")
	}
}

func TestCodec_IDEActions(t *testing.T) {
	valid := testEnvelope(MessageType_IDE_COMMAND, "invocation-1", &Envelope_IdeCommand{IdeCommand: &IdeCommand{Action: IdeAction_OPEN_VIEW, ViewId: proto.String(testEnvironmentID), BrowserSessionId: proto.String(testEnvironmentID), EventNodeId: proto.String(testEnvironmentID), ConnectionId: proto.String(testEnvironmentID), ClaimId: proto.String(testEnvironmentID), ExpectedBindingEpoch: proto.Int64(0), ExpectedDaemonInstanceId: proto.String(testEnvironmentID), Mode: IdeOpenMode_CREATE}})
	if _, err := MarshalEnvelope(valid); err != nil {
		t.Fatal(err)
	}
	bad := proto.Clone(valid).(*Envelope)
	bad.GetIdeCommand().Directory = proto.String("bad\x00path")
	if _, err := MarshalEnvelope(bad); err == nil {
		t.Fatal("invalid IDE path accepted")
	}
	bound := func(action IdeAction) *IdeCommand {
		return &IdeCommand{Action: action, ViewId: proto.String(testEnvironmentID), BrowserSessionId: proto.String(testEnvironmentID), BindingEpoch: proto.Int64(1), ExpectedDaemonInstanceId: proto.String(testEnvironmentID)}
	}
	commands := []*IdeCommand{bound(IdeAction_CHANGE_DIRECTORY), bound(IdeAction_FOCUS_TERMINAL), bound(IdeAction_COLLAPSE_MOBILE), bound(IdeAction_CLOSE_VIEW), {Action: IdeAction_LIST_VIEWS}}
	commands[0].Directory = proto.String("workspace")
	commands[3].Discard = proto.Bool(false)
	for _, command := range commands {
		e := testEnvelope(MessageType_IDE_COMMAND, "invocation-1", &Envelope_IdeCommand{IdeCommand: command})
		if _, err := MarshalEnvelope(e); err != nil {
			t.Errorf("action %s rejected: %v", command.Action, err)
		}
	}
	// A view created without a directory omits it in every result shape.
	zeroFolder := &IdeViewSummary{ViewId: proto.String(testEnvironmentID), BrowserSessionId: proto.String(testEnvironmentID), EventNodeId: proto.String(testEnvironmentID), ConnectionId: proto.String(testEnvironmentID), ClaimId: proto.String(testEnvironmentID), BindingEpoch: proto.Int64(1), WorkspacePath: proto.String("managed/view.code-workspace"), State: IdeViewState_OPEN}
	results := []*IdeResult{
		{Ok: proto.Bool(true), ViewId: proto.String(testEnvironmentID)},
		{Ok: proto.Bool(true), Revision: proto.Int64(1), Views: []*IdeViewSummary{zeroFolder}},
		{Ok: proto.Bool(true), ViewId: proto.String(testEnvironmentID), BrowserSessionId: proto.String(testEnvironmentID), EventNodeId: proto.String(testEnvironmentID), ConnectionId: proto.String(testEnvironmentID), ClaimId: proto.String(testEnvironmentID), BindingEpoch: proto.Int64(1), WorkspacePath: proto.String("managed/view.code-workspace"), Revision: proto.Int64(1), Views: []*IdeViewSummary{zeroFolder}},
		{Ok: proto.Bool(false), Code: proto.String("VIEW_GONE"), Message: proto.String("gone")},
	}
	for _, result := range results {
		e := testEnvelope(MessageType_IDE_RESULT, "invocation-1", &Envelope_IdeResult{IdeResult: result})
		if _, err := MarshalEnvelope(e); err != nil {
			t.Errorf("IDE result rejected: %v", err)
		}
	}
	partialBinding := &IdeResult{Ok: proto.Bool(true), ViewId: proto.String(testEnvironmentID), Directory: proto.String("workspace")}
	if _, err := MarshalEnvelope(testEnvelope(MessageType_IDE_RESULT, "invocation-1", &Envelope_IdeResult{IdeResult: partialBinding})); err == nil {
		t.Fatal("directory outside a complete binding or its snapshot accepted")
	}
	blankDirectory := proto.Clone(results[1]).(*IdeResult)
	blankDirectory.Views[0].Directory = proto.String("")
	if _, err := MarshalEnvelope(testEnvelope(MessageType_IDE_RESULT, "invocation-1", &Envelope_IdeResult{IdeResult: blankDirectory})); err == nil {
		t.Fatal("blank view directory accepted")
	}
}

// Drive the receiving codec, not just the service handler: an invalid command frame closes the control channel.
func TestCodec_IDEOpenAttachment(t *testing.T) {
	for _, tc := range []struct {
		name   string
		valid  bool
		mutate func(*IdeCommand)
	}{
		{name: "utf8-text", valid: true},
		{name: "empty-text", valid: true, mutate: func(c *IdeCommand) { c.AttachmentText = proto.String("") }},
		{name: "missing-id", mutate: func(c *IdeCommand) { c.AttachmentId = nil }},
		{name: "missing-text", mutate: func(c *IdeCommand) { c.AttachmentText = nil }},
		{name: "too-many-bytes", mutate: func(c *IdeCommand) { c.AttachmentText = proto.String(strings.Repeat("é", 32769)) }},
		{name: "control-character", mutate: func(c *IdeCommand) { c.AttachmentText = proto.String("binary\x00data") }},
		{name: "unrelated-fields", mutate: func(c *IdeCommand) { c.Directory = proto.String("workspace") }},
		{name: "other-action", mutate: func(c *IdeCommand) { c.Action = IdeAction_FOCUS_TERMINAL }},
	} {
		t.Run(tc.name, func(t *testing.T) {
			command := &IdeCommand{
				Action: IdeAction_OPEN_ATTACHMENT, ViewId: proto.String(testEnvironmentID),
				BrowserSessionId: proto.String(testEnvironmentID), BindingEpoch: proto.Int64(1),
				ExpectedDaemonInstanceId: proto.String(testEnvironmentID),
				AttachmentId:             proto.String(testEnvironmentID), AttachmentText: proto.String("Résumé\r\n\t東京"),
			}
			if tc.mutate != nil {
				tc.mutate(command)
			}
			e := testEnvelope(MessageType_IDE_COMMAND, testInvocationID, &Envelope_IdeCommand{IdeCommand: command})
			payload, err := proto.Marshal(e)
			if err != nil {
				t.Fatal(err)
			}
			decoded, err := UnmarshalEnvelope(payload)
			if tc.valid {
				if err != nil || !proto.Equal(decoded.GetIdeCommand(), command) {
					t.Fatalf("attachment command did not survive decoding: %v", err)
				}
			} else if err == nil {
				t.Fatal("invalid attachment command accepted")
			}
		})
	}
}

func TestCodec_UploadTicketStates(t *testing.T) {
	ready := testEnvelope(MessageType_RESOURCE_UPLOAD_TICKET, testInvocationID, &Envelope_ResourceUploadTicket{ResourceUploadTicket: &ResourceUploadTicket{TransferId: proto.String(testEnvironmentID), State: TicketState_TICKET_READY, UploadId: proto.String(testEnvironmentID)}})
	if _, err := MarshalEnvelope(ready); err != nil {
		t.Fatal(err)
	}
	failed := proto.Clone(ready).(*Envelope)
	failed.GetResourceUploadTicket().State = TicketState_TICKET_FAILED
	failed.GetResourceUploadTicket().UploadId = nil
	failed.GetResourceUploadTicket().Message = proto.String("storage failed")
	if _, err := MarshalEnvelope(failed); err != nil {
		t.Fatal(err)
	}
	failed.GetResourceUploadTicket().UploadId = proto.String(testEnvironmentID)
	if _, err := MarshalEnvelope(failed); err == nil {
		t.Fatal("FAILED ticket with upload id accepted")
	}
}

func TestCodec_IDESnapshot(t *testing.T) {
	views := []*IdeViewSummary{{ViewId: proto.String("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"), BrowserSessionId: proto.String(testEnvironmentID), EventNodeId: proto.String(testEnvironmentID), ConnectionId: proto.String(testEnvironmentID), ClaimId: proto.String(testEnvironmentID), BindingEpoch: proto.Int64(1), Directory: proto.String("/"), WorkspacePath: proto.String("/"), State: IdeViewState_OPEN}, {ViewId: proto.String("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb"), BrowserSessionId: proto.String(testEnvironmentID), EventNodeId: proto.String(testEnvironmentID), ConnectionId: proto.String(testEnvironmentID), ClaimId: proto.String(testEnvironmentID), BindingEpoch: proto.Int64(1), Directory: proto.String("/"), WorkspacePath: proto.String("/"), State: IdeViewState_OPEN}}
	e := testEnvelope(MessageType_IDE_RESULT, "invocation-1", &Envelope_IdeResult{IdeResult: &IdeResult{Ok: proto.Bool(true), Revision: proto.Int64(1), Views: views}})
	if _, err := MarshalEnvelope(e); err != nil {
		t.Fatal(err)
	}
	bad := proto.Clone(e).(*Envelope)
	bad.GetIdeResult().Views[0], bad.GetIdeResult().Views[1] = bad.GetIdeResult().Views[1], bad.GetIdeResult().Views[0]
	if _, err := MarshalEnvelope(bad); err == nil {
		t.Fatal("unsorted snapshot accepted")
	}
}

func TestCodec_IDENewCommandShapesAndChatSpaceScope(t *testing.T) {
	commandEnvelope := testEnvelope(MessageType_IDE_COMMAND, testInvocationID, nil)
	release := &IdeCommand{
		Action: IdeAction_RELEASE_CONNECTION, EventNodeId: proto.String(testEnvironmentID),
		ConnectionId: proto.String(testEnvironmentID), ExpectedDaemonInstanceId: proto.String(testEnvironmentID),
	}
	commandEnvelope.Payload = &Envelope_IdeCommand{IdeCommand: release}
	encoded, err := MarshalEnvelope(commandEnvelope)
	if err != nil {
		t.Fatalf("valid release command rejected: %v", err)
	}
	decoded, err := UnmarshalEnvelope(encoded)
	if err != nil || !proto.Equal(commandEnvelope, decoded) {
		t.Fatalf("release command round trip: envelope=%v err=%v", decoded, err)
	}
	badRelease := proto.Clone(commandEnvelope).(*Envelope)
	badRelease.GetIdeCommand().ViewId = proto.String(testEnvironmentID)
	if _, err := MarshalEnvelope(badRelease); err == nil {
		t.Fatal("release command with a view binding accepted")
	}

	bound := func(action IdeAction) *IdeCommand {
		return &IdeCommand{Action: action, ViewId: proto.String(testEnvironmentID), BrowserSessionId: proto.String(testEnvironmentID), BindingEpoch: proto.Int64(1), ExpectedDaemonInstanceId: proto.String(testEnvironmentID)}
	}
	revokeEnvelope := testEnvelope(MessageType_IDE_COMMAND, testInvocationID, &Envelope_IdeCommand{IdeCommand: bound(IdeAction_REVOKE_VIEW_ACCESS)})
	badRevoke := proto.Clone(revokeEnvelope).(*Envelope)
	badRevoke.GetIdeCommand().BindingEpoch = nil
	if _, err := MarshalEnvelope(badRevoke); err == nil {
		t.Fatal("revoke command without a positive binding epoch accepted")
	}
	encoded, err = MarshalEnvelope(revokeEnvelope)
	if err != nil {
		t.Fatalf("valid revoke command rejected: %v", err)
	}
	decoded, err = UnmarshalEnvelope(encoded)
	if err != nil || !proto.Equal(revokeEnvelope, decoded) {
		t.Fatalf("revoke command round trip: envelope=%v err=%v", decoded, err)
	}

	open := &IdeCommand{
		Action: IdeAction_OPEN_VIEW, ViewId: proto.String(testEnvironmentID), BrowserSessionId: proto.String(testEnvironmentID),
		EventNodeId: proto.String(testEnvironmentID), ConnectionId: proto.String(testEnvironmentID), ClaimId: proto.String(testEnvironmentID),
		ExpectedBindingEpoch: proto.Int64(0), ExpectedDaemonInstanceId: proto.String(testEnvironmentID), Mode: IdeOpenMode_CREATE,
		ChatSpaceId: proto.String(testEnvironmentID),
	}
	openEnvelope := testEnvelope(MessageType_IDE_COMMAND, testInvocationID, &Envelope_IdeCommand{IdeCommand: open})
	encoded, err = MarshalEnvelope(openEnvelope)
	if err != nil {
		t.Fatalf("OPEN_VIEW with chatSpaceId rejected: %v", err)
	}
	decoded, err = UnmarshalEnvelope(encoded)
	if err != nil || !proto.Equal(openEnvelope, decoded) {
		t.Fatalf("OPEN_VIEW chatSpaceId round trip: envelope=%v err=%v", decoded, err)
	}
	badChatSpace := proto.Clone(openEnvelope).(*Envelope)
	badChatSpace.GetIdeCommand().ChatSpaceId = proto.String("not-a-uuid")
	if _, err := MarshalEnvelope(badChatSpace); err == nil {
		t.Fatal("OPEN_VIEW with non-UUID chatSpaceId accepted")
	}
	for _, command := range []*IdeCommand{bound(IdeAction_REVOKE_VIEW_ACCESS), {Action: IdeAction_LIST_VIEWS}} {
		command.ChatSpaceId = proto.String(testEnvironmentID)
		if _, err := MarshalEnvelope(testEnvelope(MessageType_IDE_COMMAND, testInvocationID, &Envelope_IdeCommand{IdeCommand: command})); err == nil {
			t.Errorf("chatSpaceId accepted for %s", command.Action)
		}
	}
}

func TestCodec_IDESnapshotChatSpaceScopeUUID(t *testing.T) {
	view := &IdeViewSummary{
		ViewId: proto.String("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"), BrowserSessionId: proto.String(testEnvironmentID),
		EventNodeId: proto.String(testEnvironmentID), ConnectionId: proto.String(testEnvironmentID), ClaimId: proto.String(testEnvironmentID),
		BindingEpoch: proto.Int64(1), WorkspacePath: proto.String("/"), State: IdeViewState_OPEN, ChatSpaceId: proto.String(testEnvironmentID),
	}
	envelope := testEnvelope(MessageType_IDE_RESULT, testInvocationID, &Envelope_IdeResult{IdeResult: &IdeResult{Ok: proto.Bool(true), Revision: proto.Int64(1), Views: []*IdeViewSummary{view}}})
	encoded, err := MarshalEnvelope(envelope)
	if err != nil {
		t.Fatalf("snapshot with UUID chatSpaceId rejected: %v", err)
	}
	decoded, err := UnmarshalEnvelope(encoded)
	if err != nil || !proto.Equal(envelope, decoded) {
		t.Fatalf("snapshot chatSpaceId round trip: envelope=%v err=%v", decoded, err)
	}
	bad := proto.Clone(envelope).(*Envelope)
	bad.GetIdeResult().Views[0].ChatSpaceId = proto.String("not-a-uuid")
	if _, err := MarshalEnvelope(bad); err == nil {
		t.Fatal("snapshot with non-UUID chatSpaceId accepted")
	}
}

func TestCodec_IDEBinding(t *testing.T) {
	id := "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
	view := &IdeViewSummary{ViewId: proto.String(id), BrowserSessionId: proto.String(testEnvironmentID), EventNodeId: proto.String(testEnvironmentID), ConnectionId: proto.String(testEnvironmentID), ClaimId: proto.String(testEnvironmentID), BindingEpoch: proto.Int64(1), Directory: proto.String("/"), WorkspacePath: proto.String("/"), State: IdeViewState_OPEN}
	e := testEnvelope(MessageType_IDE_RESULT, "invocation-1", &Envelope_IdeResult{IdeResult: &IdeResult{Ok: proto.Bool(true), ViewId: proto.String(id), BrowserSessionId: proto.String(testEnvironmentID), EventNodeId: proto.String(testEnvironmentID), ConnectionId: proto.String(testEnvironmentID), ClaimId: proto.String(testEnvironmentID), BindingEpoch: proto.Int64(1), Directory: proto.String("/"), WorkspacePath: proto.String("/"), Revision: proto.Int64(1), Views: []*IdeViewSummary{view}}})
	if _, err := MarshalEnvelope(e); err != nil {
		t.Fatal(err)
	}
	bad := proto.Clone(e).(*Envelope)
	bad.GetIdeResult().Views[0].BindingEpoch = proto.Int64(2)
	if _, err := MarshalEnvelope(bad); err == nil {
		t.Fatal("snapshot epoch beyond revision accepted")
	}
	bad = proto.Clone(e).(*Envelope)
	bad.GetIdeResult().BrowserSessionId = proto.String("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb")
	if _, err := MarshalEnvelope(bad); err == nil {
		t.Fatal("snapshot binding mismatch accepted")
	}
}
