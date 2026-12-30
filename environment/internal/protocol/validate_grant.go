package protocol

import (
	"unicode/utf8"

	"github.com/fengwk/kk-studio/environment/internal/id"
	"google.golang.org/protobuf/proto"
)

const (
	// maxGrantParamsBytes bounds the capability-owned scope carried by one stream grant.
	maxGrantParamsBytes = 16 * 1024
	maxSDPBytes         = 16 * 1024
	maxSTUNURLs         = 16
	maxSTUNURLBytes     = 512
)

// validateGrantUpdate checks authorization update structure and stream identity. The capability
// admitting the stream checks the remaining scope parameters.
func validateGrantUpdate(u *GrantUpdate) error {
	if u.GetSequence() == 0 {
		return invalid("grantUpdate.sequence must be positive")
	}
	if len(u.GetGrants())+len(u.GetRevoked()) == 0 {
		return invalid("grantUpdate requires grants or revocations")
	}
	seen := make(map[string]struct{}, len(u.GetGrants())+len(u.GetRevoked()))
	for _, grant := range u.GetGrants() {
		if err := validateGrant(grant); err != nil {
			return err
		}
		if err := uniqueGrantKey(seen, grant.GetKey()); err != nil {
			return err
		}
	}
	for _, key := range u.GetRevoked() {
		if err := validateGrantKey(key); err != nil {
			return err
		}
		if err := uniqueGrantKey(seen, key); err != nil {
			return err
		}
	}
	return nil
}

func uniqueGrantKey(seen map[string]struct{}, key *GrantKey) error {
	id := string(key.GetSubjectKey()) + "\x00" + key.GetStreamType() + "\x00" + key.GetReference()
	if _, repeated := seen[id]; repeated {
		return invalid("grantUpdate repeats a grant key")
	}
	seen[id] = struct{}{}
	return nil
}

func validateGrantKey(k *GrantKey) error {
	if k == nil || len(k.GetSubjectKey()) != 32 {
		return invalid("grant key requires a 32-byte subject key")
	}
	switch k.GetStreamType() {
	case "":
		if k.GetReference() != "" {
			return invalid("connection grant key must not carry a reference")
		}
		return nil
	case "exec":
		if !id.Valid(k.GetReference()) {
			return invalid("exec grant reference must be a positive decimal operation ID")
		}
		return nil
	case "file":
		// Revocations have only the key, not the original file grant kind.
		if !id.Valid(k.GetReference()) && !canonicalUUID.MatchString(k.GetReference()) {
			return invalid("file grant reference must be a positive decimal operation ID or a canonical UUID")
		}
		return nil
	case "ide-data":
		return uuid(k.GetReference(), "grant.key.reference")
	default:
		return invalid("grant.key.streamType is not allowed")
	}
}

func validateGrant(g *Grant) error {
	if g == nil {
		return invalid("grantUpdate.grants contains an empty grant")
	}
	if err := validateGrantKey(g.GetKey()); err != nil {
		return err
	}
	if len(g.GetParams()) > maxGrantParamsBytes {
		return invalid("grant.params is too large")
	}
	switch g.GetKey().GetStreamType() {
	case "":
		if g.GetBindingEpoch() != 0 || len(g.GetParams()) != 0 {
			return invalid("connection grant must not carry a binding epoch or params")
		}
	case "ide-data":
		if g.GetBindingEpoch() <= 0 || len(g.GetParams()) != 0 {
			return invalid("ide-data grant requires a positive binding epoch and no params")
		}
	default:
		if g.GetBindingEpoch() != 0 || len(g.GetParams()) == 0 {
			return invalid("file and exec grants require params and no binding epoch")
		}
	}
	switch g.GetKey().GetStreamType() {
	case "file":
		return validateFileGrantReference(g.GetKey().GetReference(), g.GetParams())
	case "exec":
		var grant ExecStreamGrant
		if err := proto.Unmarshal(g.GetParams(), &grant); err != nil {
			return invalid("invalid exec grant params")
		}
		if err := checkUnknownAt(grant.ProtoReflect(), "exec grant params"); err != nil {
			return err
		}
		if grant.GetExecutionId() <= 0 || grant.GetControlId() <= 0 {
			return invalid("exec grant requires positive executionId and controlId")
		}
	}
	return nil
}

func validateFileGrantReference(reference string, params []byte) error {
	var grant FileStreamGrant
	if err := proto.Unmarshal(params, &grant); err != nil {
		return invalid("invalid file grant params")
	}
	if err := checkUnknownAt(grant.ProtoReflect(), "file grant params"); err != nil {
		return err
	}
	switch kind := grant.GetKind().(type) {
	case *FileStreamGrant_Copy:
		if !id.Valid(reference) || kind.Copy.GetExecutionId() <= 0 || kind.Copy.GetControlId() <= 0 {
			return invalid("copy grant requires a positive decimal reference and positive executionId and controlId")
		}
		return nil
	case *FileStreamGrant_Upload, *FileStreamGrant_Read, *FileStreamGrant_Skill:
		return uuid(reference, "file grant reference")
	default:
		return invalid("file grant kind is required")
	}
}

// validateP2PSignal checks one signaling message independent of its direction; the receiving
// side checks which optional fields its direction requires.
func validateP2PSignal(s *P2PSignal) error {
	if err := uuid(s.GetSignalId(), "p2pSignal.signalId"); err != nil {
		return err
	}
	switch d := s.GetDescription().(type) {
	case *P2PSignal_Offer:
		if len(d.Offer) == 0 || len(d.Offer) > maxSDPBytes {
			return invalid("invalid P2P offer length")
		}
	case *P2PSignal_Answer:
		if len(d.Answer) == 0 || len(d.Answer) > maxSDPBytes {
			return invalid("invalid P2P answer length")
		}
	case *P2PSignal_Failure:
		if !utf8.ValidString(d.Failure) || len(d.Failure) > 256 {
			return invalid("invalid P2P failure reason")
		}
	default:
		return invalid("p2pSignal requires an offer, answer or failure")
	}
	if s.EnvironmentId != nil {
		if err := positiveID(s.GetEnvironmentId(), "p2pSignal.environmentId"); err != nil {
			return err
		}
	}
	if s.GetDaemonInstanceId() != "" {
		if err := uuid(s.GetDaemonInstanceId(), "p2pSignal.daemonInstanceId"); err != nil {
			return err
		}
	}
	if len(s.GetPeerKey()) != 0 && len(s.GetPeerKey()) != 32 {
		return invalid("p2pSignal.peerKey must be 32 bytes")
	}
	if n := s.GetNetwork(); n != nil {
		if len(n.GetStunUrls()) > maxSTUNURLs || n.GetDaemonUdpPort() > 65535 {
			return invalid("invalid P2P network")
		}
		for _, url := range n.GetStunUrls() {
			if url == "" || len(url) > maxSTUNURLBytes || !utf8.ValidString(url) {
				return invalid("invalid P2P STUN URL")
			}
		}
	}
	return nil
}
