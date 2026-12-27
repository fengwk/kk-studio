package protocol

import "testing"

// Checks receipt-query operation and settle ID validation through the public envelope validator.
func TestValidateEnvOperationReceiptQueryIDs(t *testing.T) {
	const environmentID = "123e4567-e89b-42d3-a456-426614174000"
	const executionID = "123e4567-e89b-42d3-a456-426614174001"
	const controlID = "123e4567-e89b-42d3-a456-426614174002"
	const operationID = "123e4567-e89b-42d3-a456-426614174003"
	const otherID = "123e4567-e89b-42d3-a456-426614174004"
	key := func(id string) *EnvOperationKey {
		return &EnvOperationKey{Kind: EnvOperationKey_EXEC, SourceExecutionId: executionID, ControlId: controlID, OperationId: id}
	}
	valid := func(query *EnvOperationReceiptQuery) error {
		return ValidateEnvelope(&Envelope{
			MessageType:   MessageType_ENV_OPERATION_RECEIPT_QUERY,
			EnvironmentId: stringPointer(environmentID),
			Payload:       &Envelope_EnvOperationReceiptQuery{EnvOperationReceiptQuery: query},
		})
	}
	for _, test := range []struct {
		name      string
		query     *EnvOperationReceiptQuery
		wantValid bool
	}{
		{name: "valid with empty settle IDs", query: &EnvOperationReceiptQuery{RequestId: operationID, Operations: []*EnvOperationKey{key(operationID)}}, wantValid: true},
		{name: "valid with a strict settle subset", query: &EnvOperationReceiptQuery{RequestId: operationID, Operations: []*EnvOperationKey{key(operationID), key(otherID)}, SettleOperationIds: []string{otherID}}, wantValid: true},
		{name: "empty operation list", query: &EnvOperationReceiptQuery{RequestId: operationID}},
		{name: "malformed settle ID", query: &EnvOperationReceiptQuery{RequestId: operationID, Operations: []*EnvOperationKey{key(operationID)}, SettleOperationIds: []string{"bad"}}},
		{name: "noncanonical settle ID", query: &EnvOperationReceiptQuery{RequestId: operationID, Operations: []*EnvOperationKey{key(operationID)}, SettleOperationIds: []string{"123E4567-E89B-42D3-A456-426614174003"}}},
		{name: "duplicate operation IDs", query: &EnvOperationReceiptQuery{RequestId: operationID, Operations: []*EnvOperationKey{key(operationID), key(operationID)}}},
		{name: "duplicate settle IDs", query: &EnvOperationReceiptQuery{RequestId: operationID, Operations: []*EnvOperationKey{key(operationID)}, SettleOperationIds: []string{operationID, operationID}}},
		{name: "foreign settle ID", query: &EnvOperationReceiptQuery{RequestId: operationID, Operations: []*EnvOperationKey{key(operationID)}, SettleOperationIds: []string{otherID}}},
	} {
		t.Run(test.name, func(t *testing.T) {
			err := valid(test.query)
			if test.wantValid && err != nil {
				t.Fatalf("valid query rejected: %v", err)
			}
			if !test.wantValid && err == nil {
				t.Fatal("invalid query accepted")
			}
		})
	}
}
