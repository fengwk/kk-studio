package protocol

import (
	"strings"
	"testing"
)

// Verifies each envelope payload reaches its corresponding field validator.
func TestValidateMessageDispatch(t *testing.T) {
	fields := (&Envelope{}).ProtoReflect().Descriptor().Fields()
	payload := (&Envelope{}).ProtoReflect().Descriptor().Oneofs().ByName("payload")
	for i := 0; i < fields.Len(); i++ {
		field := fields.Get(i)
		if field.ContainingOneof() != payload {
			continue
		}
		envelope := new(Envelope)
		message := envelope.ProtoReflect()
		message.Set(field, message.NewField(field))
		if err := validateMessage(envelope); err == nil && field.Name() != "settings" && field.Name() != "cancel" && field.Name() != "started" && field.Name() != "recover" && field.Name() != "recover_not_found" && field.Name() != "execution_exited" && field.Name() != "execution_exit_ack" {
			t.Errorf("empty %s payload passed validation", field.Name())
		}
	}
	if payload == nil || payload.Fields().Len() == 0 {
		t.Fatal("envelope payload oneof is empty")
	}
}

// Verifies invocation scope classification for every protocol message type.
func TestValidateScopeMessageClassification(t *testing.T) {
	classified := make(map[MessageType]int)
	for _, messageType := range []MessageType{
		MessageType_SETTINGS, MessageType_READY, MessageType_HEARTBEAT, MessageType_RUNTIME_STATUS, MessageType_UPDATE, MessageType_UPDATE_RESULT, MessageType_ENVIRONMENT_CONFIG,
		MessageType_TEMP_PUBLICATION, MessageType_TEMP_PUBLICATION_RESULT, MessageType_LOCAL_TURN_CONTROL, MessageType_LOCAL_TURN_RESULT,
		MessageType_ENV_OPERATION_RECEIPT_QUERY, MessageType_ENV_OPERATION_RECEIPT_RESULT, MessageType_P2P_SIGNAL, MessageType_GRANT_UPDATE, MessageType_GRANT_ACK, MessageType_CAPABILITY_CONFIG, MessageType_CAPABILITY_CONFIG_RESULT,
	} {
		classified[messageType]++
		if err := validateScope(&Envelope{MessageType: messageType}); err != nil {
			t.Errorf("%s rejected without invocation id: %v", messageType, err)
		}
		if err := validateScope(&Envelope{MessageType: messageType, InvocationId: stringPointer("invocation")}); err == nil {
			t.Errorf("%s accepted invocation id", messageType)
		}
	}
	for _, messageType := range []MessageType{
		MessageType_INVOKE, MessageType_STARTED, MessageType_PROGRESS, MessageType_COMPLETED, MessageType_FAILED, MessageType_CANCEL, MessageType_CANCELLED, MessageType_RECOVER, MessageType_RECOVER_NOT_FOUND, MessageType_EXECUTION_EXITED, MessageType_EXECUTION_EXIT_ACK, MessageType_RESOURCE_UPLOAD_REQUEST, MessageType_RESOURCE_UPLOAD_TICKET, MessageType_RESOURCE_UPLOAD_COMMIT, MessageType_IDE_COMMAND, MessageType_IDE_RESULT, MessageType_EXECUTION_CALL, MessageType_EXECUTION_RESULT,
	} {
		classified[messageType]++
		if err := validateScope(&Envelope{MessageType: messageType}); err == nil {
			t.Errorf("%s accepted missing invocation id", messageType)
		}
		if err := validateScope(&Envelope{MessageType: messageType, InvocationId: stringPointer("invocation")}); err != nil {
			t.Errorf("%s rejected invocation id: %v", messageType, err)
		}
	}
	classified[MessageType_ERROR]++
	values := MessageType_ERROR.Descriptor().Values()
	for i := 0; i < values.Len(); i++ {
		kind := MessageType(values.Get(i).Number())
		if kind != MessageType_MESSAGE_TYPE_UNSPECIFIED && classified[kind] != 1 {
			t.Errorf("%s classified %d times", kind, classified[kind])
		}
	}
	if err := validateScope(&Envelope{MessageType: MessageType_ERROR}); err != nil {
		t.Errorf("ERROR rejected without invocation ID: %v", err)
	}
	if err := validateScope(&Envelope{MessageType: MessageType_ERROR, InvocationId: stringPointer(strings.Repeat("😀", 128))}); err != nil {
		t.Fatalf("ERROR rejected valid invocation ID: %v", err)
	}
	if err := validateScope(&Envelope{MessageType: MessageType_ERROR, InvocationId: stringPointer(" \t")}); err == nil {
		t.Fatal("blank invocation id accepted")
	}
	if err := validateScope(&Envelope{MessageType: MessageType_ERROR, InvocationId: stringPointer(strings.Repeat("😀", 128) + "1")}); err == nil {
		t.Fatal("overlong UTF-16 invocation id accepted")
	}
}

func stringPointer(s string) *string { return &s }
