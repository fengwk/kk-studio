package protocol

import (
	"bytes"
	"strings"
	"testing"
)

const (
	grantIDA     = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
	grantIDB     = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
	grantViewID  = "cccccccc-cccc-4ccc-8ccc-cccccccccccc"
	grantSubject = "subject"
)

func subjectKey() []byte { return bytes.Repeat([]byte{7}, 32) }

func streamGrant(id, kind string, epoch int64, params []byte) *Grant {
	return &Grant{GrantId: id, SubjectKey: subjectKey(), Scope: &Grant_Stream{Stream: &StreamGrant{
		StreamType: kind, Reference: grantViewID, BindingEpoch: epoch, Params: params,
	}}}
}

// Base validation accepts each grant shape the contract defines and rejects malformed structure;
// capability params stay opaque to the base.
func TestValidateGrantUpdate(t *testing.T) {
	connection := &Grant{GrantId: grantIDA, SubjectKey: subjectKey(), Scope: &Grant_Connection{Connection: &ConnectionGrant{}}}
	valid := []*GrantUpdate{
		{Sequence: 1, Grants: []*Grant{connection}},
		{Sequence: 2, Grants: []*Grant{streamGrant(grantIDB, "ide-data", 3, nil)}},
		{Sequence: 3, Grants: []*Grant{streamGrant(grantIDB, "file", 0, []byte{1})}},
		{Sequence: 4, Grants: []*Grant{streamGrant(grantIDB, "exec", 0, []byte{1})}},
		{Sequence: 5, RevokedGrantIds: []string{grantIDA}},
	}
	for _, update := range valid {
		if err := validateGrantUpdate(update); err != nil {
			t.Errorf("valid update %v rejected: %v", update, err)
		}
	}
	invalid := map[string]*GrantUpdate{
		"zero sequence":          {Grants: []*Grant{connection}},
		"empty update":           {Sequence: 1},
		"bad grant id":           {Sequence: 1, Grants: []*Grant{{GrantId: grantSubject, SubjectKey: subjectKey(), Scope: &Grant_Connection{Connection: &ConnectionGrant{}}}}},
		"short subject key":      {Sequence: 1, Grants: []*Grant{{GrantId: grantIDA, SubjectKey: make([]byte, 31), Scope: &Grant_Connection{Connection: &ConnectionGrant{}}}}},
		"missing scope":          {Sequence: 1, Grants: []*Grant{{GrantId: grantIDA, SubjectKey: subjectKey()}}},
		"ide-data without epoch": {Sequence: 1, Grants: []*Grant{streamGrant(grantIDB, "ide-data", 0, nil)}},
		"ide-data with params":   {Sequence: 1, Grants: []*Grant{streamGrant(grantIDB, "ide-data", 1, []byte{1})}},
		"file without params":    {Sequence: 1, Grants: []*Grant{streamGrant(grantIDB, "file", 0, nil)}},
		"exec with epoch":        {Sequence: 1, Grants: []*Grant{streamGrant(grantIDB, "exec", 2, []byte{1})}},
		"unknown stream type":    {Sequence: 1, Grants: []*Grant{streamGrant(grantIDB, "relay", 0, []byte{1})}},
		"oversized params":       {Sequence: 1, Grants: []*Grant{streamGrant(grantIDB, "file", 0, make([]byte, maxGrantParamsBytes+1))}},
		"repeated grant id":      {Sequence: 1, Grants: []*Grant{connection}, RevokedGrantIds: []string{grantIDA}},
		"bad revoked id":         {Sequence: 1, RevokedGrantIds: []string{strings.ToUpper(grantIDA)}},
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
