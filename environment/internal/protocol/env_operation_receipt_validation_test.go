package protocol

import (
	"google.golang.org/protobuf/proto"
	"testing"
)

// Checks receipt-query operation and settle ID validation through the public envelope validator.
func TestValidateEnvOperationReceiptQueryIDs(t *testing.T) {
	const environmentID = 9007199254740993
	const executionID = 9007199254740994
	const controlID = 9007199254740995
	const operationID = 9007199254740996
	const otherID = 9007199254740997
	key := func(id int64) *EnvOperationKey {
		return &EnvOperationKey{Kind: EnvOperationKey_EXEC, SourceExecutionId: executionID, ControlId: controlID, OperationId: id}
	}
	valid := func(query *EnvOperationReceiptQuery) error {
		return ValidateEnvelope(&Envelope{
			MessageType:   MessageType_ENV_OPERATION_RECEIPT_QUERY,
			EnvironmentId: proto.Int64(environmentID),
			Payload:       &Envelope_EnvOperationReceiptQuery{EnvOperationReceiptQuery: query},
		})
	}
	for _, test := range []struct {
		name      string
		query     *EnvOperationReceiptQuery
		wantValid bool
	}{
		{name: "valid with empty settle IDs", query: &EnvOperationReceiptQuery{RequestId: testUUID, Operations: []*EnvOperationKey{key(operationID)}}, wantValid: true},
		{name: "valid with a strict settle subset", query: &EnvOperationReceiptQuery{RequestId: testUUID, Operations: []*EnvOperationKey{key(operationID), key(otherID)}, SettleOperationIds: []int64{otherID}}, wantValid: true},
		{name: "empty operation list", query: &EnvOperationReceiptQuery{RequestId: testUUID}},
		{name: "zero settle ID", query: &EnvOperationReceiptQuery{RequestId: testUUID, Operations: []*EnvOperationKey{key(operationID)}, SettleOperationIds: []int64{0}}},
		{name: "negative settle ID", query: &EnvOperationReceiptQuery{RequestId: testUUID, Operations: []*EnvOperationKey{key(operationID)}, SettleOperationIds: []int64{-1}}},
		{name: "duplicate operation IDs", query: &EnvOperationReceiptQuery{RequestId: testUUID, Operations: []*EnvOperationKey{key(operationID), key(operationID)}}},
		{name: "duplicate settle IDs", query: &EnvOperationReceiptQuery{RequestId: testUUID, Operations: []*EnvOperationKey{key(operationID)}, SettleOperationIds: []int64{operationID, operationID}}},
		{name: "foreign settle ID", query: &EnvOperationReceiptQuery{RequestId: testUUID, Operations: []*EnvOperationKey{key(operationID)}, SettleOperationIds: []int64{otherID}}},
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
