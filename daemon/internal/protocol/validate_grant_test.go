package protocol

import (
	"bytes"
	"strings"
	"testing"
)

const (
	grantReference = "cccccccc-cccc-4ccc-8ccc-cccccccccccc"
	grantSignalID  = "dddddddd-dddd-4ddd-8ddd-dddddddddddd"
)

func subjectKey(fill byte) []byte { return bytes.Repeat([]byte{fill}, 32) }

func connectionGrant(fill byte) *Grant {
	return &Grant{Key: &GrantKey{SubjectKey: subjectKey(fill)}}
}

func streamGrant(kind string, epoch int64, params []byte) *Grant {
	return &Grant{Key: &GrantKey{SubjectKey: subjectKey(1), StreamType: kind, Reference: grantReference}, BindingEpoch: epoch, Params: params}
}

// Base validation accepts each grant shape the contract defines and rejects malformed structure;
// capability params stay opaque to the base.
func TestValidateGrantUpdate(t *testing.T) {
	valid := []*GrantUpdate{
		{Sequence: 1, Grants: []*Grant{connectionGrant(1), connectionGrant(2)}},
		{Sequence: 2, Grants: []*Grant{streamGrant("ide-data", 3, nil)}},
		{Sequence: 3, Grants: []*Grant{streamGrant("file", 0, []byte{1})}},
		{Sequence: 4, Grants: []*Grant{streamGrant("exec", 0, []byte{1})}},
		{Sequence: 5, Revoked: []*GrantKey{{SubjectKey: subjectKey(1)}, {SubjectKey: subjectKey(1), StreamType: "file", Reference: grantReference}}},
	}
	for _, update := range valid {
		if err := validateGrantUpdate(update); err != nil {
			t.Errorf("valid update %v rejected: %v", update, err)
		}
	}
	invalid := map[string]*GrantUpdate{
		"zero sequence":                   {Grants: []*Grant{connectionGrant(1)}},
		"empty update":                    {Sequence: 1},
		"short subject key":               {Sequence: 1, Grants: []*Grant{{Key: &GrantKey{SubjectKey: make([]byte, 31)}}}},
		"missing key":                     {Sequence: 1, Grants: []*Grant{{}}},
		"connection grant with reference": {Sequence: 1, Grants: []*Grant{{Key: &GrantKey{SubjectKey: subjectKey(1), Reference: grantReference}}}},
		"connection grant with params":    {Sequence: 1, Grants: []*Grant{{Key: &GrantKey{SubjectKey: subjectKey(1)}, Params: []byte{1}}}},
		"non-uuid reference":              {Sequence: 1, Grants: []*Grant{{Key: &GrantKey{SubjectKey: subjectKey(1), StreamType: "file", Reference: "op"}, Params: []byte{1}}}},
		"ide-data without epoch":          {Sequence: 1, Grants: []*Grant{streamGrant("ide-data", 0, nil)}},
		"ide-data with params":            {Sequence: 1, Grants: []*Grant{streamGrant("ide-data", 1, []byte{1})}},
		"file without params":             {Sequence: 1, Grants: []*Grant{streamGrant("file", 0, nil)}},
		"exec with epoch":                 {Sequence: 1, Grants: []*Grant{streamGrant("exec", 2, []byte{1})}},
		"unknown stream type":             {Sequence: 1, Grants: []*Grant{streamGrant("relay", 0, []byte{1})}},
		"oversized params":                {Sequence: 1, Grants: []*Grant{streamGrant("file", 0, make([]byte, maxGrantParamsBytes+1))}},
		"granted and revoked":             {Sequence: 1, Grants: []*Grant{connectionGrant(1)}, Revoked: []*GrantKey{{SubjectKey: subjectKey(1)}}},
		"uppercase revoked reference":     {Sequence: 1, Revoked: []*GrantKey{{SubjectKey: subjectKey(1), StreamType: "exec", Reference: strings.ToUpper(grantReference)}}},
	}
	for name, update := range invalid {
		if err := validateGrantUpdate(update); err == nil {
			t.Errorf("%s accepted", name)
		}
	}
}

// GRANT_ACK must correlate with a sent update.
func TestValidateGrantAck(t *testing.T) {
	if err := validateMessage(&Envelope{Payload: &Envelope_GrantAck{GrantAck: &GrantAck{}}}); err == nil {
		t.Fatal("zero grant ack sequence accepted")
	}
	if err := validateMessage(&Envelope{Payload: &Envelope_GrantAck{GrantAck: &GrantAck{Sequence: 9}}}); err != nil {
		t.Fatalf("grant ack rejected: %v", err)
	}
}

// A P2P signal needs a canonical signal ID and exactly one bounded description; optional routing
// fields are checked when present.
func TestValidateP2PSignal(t *testing.T) {
	valid := []*P2PSignal{
		{SignalId: grantSignalID, Description: &P2PSignal_Offer{Offer: "v=0"}, EnvironmentId: grantReference, DaemonInstanceId: grantReference},
		{SignalId: grantSignalID, Description: &P2PSignal_Offer{Offer: "v=0"}, PeerKey: subjectKey(4), Network: &P2PNetwork{StunUrls: []string{"stun:lan:3478"}, DaemonUdpPort: 41641}},
		{SignalId: grantSignalID, Description: &P2PSignal_Answer{Answer: "v=0"}},
		{SignalId: grantSignalID, Description: &P2PSignal_Failure{Failure: "RELAY_ONLY"}},
	}
	for _, signal := range valid {
		if err := validateP2PSignal(signal); err != nil {
			t.Errorf("valid signal %v rejected: %v", signal, err)
		}
	}
	invalid := map[string]*P2PSignal{
		"missing description": {SignalId: grantSignalID},
		"bad signal id":       {SignalId: "s", Description: &P2PSignal_Answer{Answer: "v=0"}},
		"oversized offer":     {SignalId: grantSignalID, Description: &P2PSignal_Offer{Offer: strings.Repeat("a", maxSDPBytes+1)}},
		"short peer key":      {SignalId: grantSignalID, Description: &P2PSignal_Offer{Offer: "v=0"}, PeerKey: make([]byte, 8)},
		"port out of range":   {SignalId: grantSignalID, Description: &P2PSignal_Offer{Offer: "v=0"}, Network: &P2PNetwork{DaemonUdpPort: 70000}},
		"empty STUN URL":      {SignalId: grantSignalID, Description: &P2PSignal_Offer{Offer: "v=0"}, Network: &P2PNetwork{StunUrls: []string{""}}},
	}
	for name, signal := range invalid {
		if err := validateP2PSignal(signal); err == nil {
			t.Errorf("%s accepted", name)
		}
	}
}
