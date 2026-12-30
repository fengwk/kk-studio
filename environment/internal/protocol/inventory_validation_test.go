package protocol

import (
	"strings"
	"testing"

	"google.golang.org/protobuf/proto"
)

func TestLocalInventoryQueryValidation(t *testing.T) {
	query := &LocalTurnControl{RequestId: "request", Action: &LocalTurnControl_Inventory{Inventory: &LocalInventoryQuery{Runtime: "claude", Cwd: "/workspace", Kind: "skills"}}}
	if err := validateMessage(&Envelope{Payload: &Envelope_LocalTurnControl{LocalTurnControl: query}}); err != nil {
		t.Fatalf("inventory query rejected: %v", err)
	}
	query.RunId = proto.Int64(0)
	if err := validateMessage(&Envelope{Payload: &Envelope_LocalTurnControl{LocalTurnControl: query}}); err == nil {
		t.Fatal("inventory query accepted a turn ID")
	}
	query.RunId = nil
	for _, invalid := range []*LocalInventoryQuery{
		{Runtime: "claude", Cwd: "relative", Kind: "skills"},
		{Runtime: "claude", Cwd: "/workspace\n", Kind: "skills"},
		{Runtime: "claude", Cwd: "/workspace", Kind: "configs"},
		{Runtime: "", Cwd: "/workspace", Kind: "skills"},
		{Runtime: " claude", Cwd: "/workspace", Kind: "skills"},
	} {
		query.Action = &LocalTurnControl_Inventory{Inventory: invalid}
		if err := validateMessage(&Envelope{Payload: &Envelope_LocalTurnControl{LocalTurnControl: query}}); err == nil {
			t.Fatalf("invalid inventory query accepted: %v", invalid)
		}
	}
	query.Action = &LocalTurnControl_Inventory{}
	if err := validateMessage(&Envelope{Payload: &Envelope_LocalTurnControl{LocalTurnControl: query}}); err == nil {
		t.Fatal("nil inventory query accepted")
	}
}

func TestLocalInventoryResultValidation(t *testing.T) {
	result := &LocalTurnResult{RequestId: "request", Inventory: &LocalInventoryResult{Kind: LocalInventoryResult_OK, Partial: true, Items: []*LocalInventoryItem{{Name: "review", Description: "Review code"}}}}
	if err := validateMessage(&Envelope{Payload: &Envelope_LocalTurnResult{LocalTurnResult: result}}); err != nil {
		t.Fatalf("inventory result rejected: %v", err)
	}
	result.RunId = proto.Int64(0)
	if err := validateMessage(&Envelope{Payload: &Envelope_LocalTurnResult{LocalTurnResult: result}}); err == nil {
		t.Fatal("inventory result accepted a turn ID")
	}
	result.RunId = nil
	for _, invalid := range []*LocalInventoryResult{
		{Kind: LocalInventoryResult_KIND_UNSPECIFIED},
		{Kind: LocalInventoryResult_UNSUPPORTED, Items: []*LocalInventoryItem{{Name: "leak"}}},
		{Kind: LocalInventoryResult_OK, Items: []*LocalInventoryItem{{Name: ""}}},
		{Kind: LocalInventoryResult_OK, Items: []*LocalInventoryItem{{Name: "bad\u0000"}}},
		{Kind: LocalInventoryResult_OK, Items: []*LocalInventoryItem{{Name: "ok", Description: strings.Repeat("x", MaxInventoryDescriptionRunes+1)}}},
		{Kind: LocalInventoryResult_OK, Items: make([]*LocalInventoryItem, MaxInventoryItems+1)},
	} {
		result.Inventory = invalid
		if err := validateMessage(&Envelope{Payload: &Envelope_LocalTurnResult{LocalTurnResult: result}}); err == nil {
			t.Fatalf("invalid inventory result accepted: %v", invalid)
		}
	}
}
