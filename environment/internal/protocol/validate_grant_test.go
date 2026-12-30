package protocol

import (
	"bytes"
	"strings"
	"testing"

	"google.golang.org/protobuf/proto"
)

const (
	grantReference = "cccccccc-cccc-4ccc-8ccc-cccccccccccc"
	grantOperation = "9007199254740994"
	grantSignalID  = "dddddddd-dddd-4ddd-8ddd-dddddddddddd"
)

func subjectKey(fill byte) []byte { return bytes.Repeat([]byte{fill}, 32) }

func connectionGrant(fill byte) *Grant {
	return &Grant{Key: &GrantKey{SubjectKey: subjectKey(fill)}}
}

func streamGrant(kind string, epoch int64, params []byte) *Grant {
	reference := grantReference
	if kind == "exec" {
		reference = grantOperation
	}
	return &Grant{Key: &GrantKey{SubjectKey: subjectKey(1), StreamType: kind, Reference: reference}, BindingEpoch: epoch, Params: params}
}

// Base validation checks each grant shape, inspecting file scope to distinguish the reference type.
func TestValidateGrantUpdate(t *testing.T) {
	marshal := func(m proto.Message) []byte {
		t.Helper()
		params, err := proto.Marshal(m)
		if err != nil {
			t.Fatal(err)
		}
		return params
	}
	skillParams := marshal(&FileStreamGrant{Kind: &FileStreamGrant_Skill{Skill: &FileSkillGrant{}}})
	copyParams := marshal(&FileStreamGrant{Kind: &FileStreamGrant_Copy{Copy: &FileCopyGrant{ExecutionId: 9007199254740995, ControlId: 9007199254740996, WritePath: "/to"}}})
	execParams := marshal(&ExecStreamGrant{ExecutionId: 9007199254740995, ControlId: 9007199254740996, Workdir: "/work"})
	uploadParams := marshal(&FileStreamGrant{Kind: &FileStreamGrant_Upload{Upload: &FileUploadGrant{Cwd: "/work", OperationKey: strings.Repeat("0123456789abcdef", 4)}}})
	fileGrant := func(reference string, params []byte) *Grant {
		g := streamGrant("file", 0, params)
		g.Key.Reference = reference
		return g
	}
	valid := []*GrantUpdate{
		{Sequence: 1, Grants: []*Grant{connectionGrant(1), connectionGrant(2)}},
		{Sequence: 2, Grants: []*Grant{streamGrant("ide-data", 3, nil)}},
		{Sequence: 3, Grants: []*Grant{streamGrant("file", 0, skillParams)}},
		{Sequence: 4, Grants: []*Grant{streamGrant("exec", 0, execParams)}},
		{Sequence: 5, Revoked: []*GrantKey{{SubjectKey: subjectKey(1)}, {SubjectKey: subjectKey(1), StreamType: "file", Reference: grantReference}}},
		{Sequence: 6, Grants: []*Grant{fileGrant(grantOperation, copyParams)}},
		{Sequence: 7, Revoked: []*GrantKey{
			{SubjectKey: subjectKey(1), StreamType: "file", Reference: grantOperation},
			{SubjectKey: subjectKey(1), StreamType: "exec", Reference: "9223372036854775807"},
		}},
		{Sequence: 8, Grants: []*Grant{fileGrant(grantReference, uploadParams)}},
	}
	for _, update := range valid {
		if err := validateGrantUpdate(update); err != nil {
			t.Errorf("valid update %v rejected: %v", update, err)
		}
	}
	invalid := map[string]*GrantUpdate{
		"UUID copy reference":             {Sequence: 1, Grants: []*Grant{fileGrant(grantReference, copyParams)}},
		"decimal skill reference":         {Sequence: 1, Grants: []*Grant{fileGrant(grantOperation, skillParams)}},
		"decimal upload reference":        {Sequence: 1, Grants: []*Grant{fileGrant(grantOperation, uploadParams)}},
		"decimal IDE reference":           {Sequence: 1, Revoked: []*GrantKey{{SubjectKey: subjectKey(1), StreamType: "ide-data", Reference: grantOperation}}},
		"zero exec control ID":            {Sequence: 1, Grants: []*Grant{streamGrant("exec", 0, marshal(&ExecStreamGrant{ExecutionId: 1}))}},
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
		"exec with epoch":                 {Sequence: 1, Grants: []*Grant{streamGrant("exec", 2, execParams)}},
		"unknown stream type":             {Sequence: 1, Grants: []*Grant{streamGrant("relay", 0, []byte{1})}},
		"oversized params":                {Sequence: 1, Grants: []*Grant{streamGrant("file", 0, make([]byte, maxGrantParamsBytes+1))}},
		"granted and revoked":             {Sequence: 1, Grants: []*Grant{connectionGrant(1)}, Revoked: []*GrantKey{{SubjectKey: subjectKey(1)}}},
		"uppercase revoked reference":     {Sequence: 1, Revoked: []*GrantKey{{SubjectKey: subjectKey(1), StreamType: "file", Reference: strings.ToUpper(grantReference)}}},
		"UUID exec reference":             {Sequence: 1, Revoked: []*GrantKey{{SubjectKey: subjectKey(1), StreamType: "exec", Reference: grantReference}}},
	}
	for _, reference := range []string{"0", "01", "-1", "+1", "1 ", "9223372036854775808"} {
		g := streamGrant("exec", 0, execParams)
		g.Key.Reference = reference
		invalid["exec grant reference "+reference] = &GrantUpdate{Sequence: 1, Grants: []*Grant{g}}
		for _, kind := range []string{"exec", "file"} {
			invalid[kind+" revoke reference "+reference] = &GrantUpdate{Sequence: 1, Revoked: []*GrantKey{{SubjectKey: subjectKey(1), StreamType: kind, Reference: reference}}}
		}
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
		{SignalId: grantSignalID, Description: &P2PSignal_Offer{Offer: "v=0"}, EnvironmentId: proto.Int64(testEnvironmentID), DaemonInstanceId: grantReference},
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
		"present zero environment": {SignalId: grantSignalID, Description: &P2PSignal_Answer{Answer: "v=0"}, EnvironmentId: proto.Int64(0)},
		"missing description":      {SignalId: grantSignalID},
		"bad signal id":            {SignalId: "s", Description: &P2PSignal_Answer{Answer: "v=0"}},
		"oversized offer":          {SignalId: grantSignalID, Description: &P2PSignal_Offer{Offer: strings.Repeat("a", maxSDPBytes+1)}},
		"short peer key":           {SignalId: grantSignalID, Description: &P2PSignal_Offer{Offer: "v=0"}, PeerKey: make([]byte, 8)},
		"port out of range":        {SignalId: grantSignalID, Description: &P2PSignal_Offer{Offer: "v=0"}, Network: &P2PNetwork{DaemonUdpPort: 70000}},
		"empty STUN URL":           {SignalId: grantSignalID, Description: &P2PSignal_Offer{Offer: "v=0"}, Network: &P2PNetwork{StunUrls: []string{""}}},
	}
	for name, signal := range invalid {
		if err := validateP2PSignal(signal); err == nil {
			t.Errorf("%s accepted", name)
		}
	}
}
