package protocol

import "unicode/utf8"

const (
	// maxGrantParamsBytes bounds the capability-owned scope carried by one stream grant.
	maxGrantParamsBytes = 16 * 1024
	maxSDPBytes         = 16 * 1024
	maxSTUNURLs         = 16
	maxSTUNURLBytes     = 512
)

// validateGrantUpdate checks the base structure of an authorization update. Capability-owned
// stream parameters are decoded and checked by the capability that admits the stream.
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
	case "file", "exec", "ide-data":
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
	return nil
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
	if s.GetEnvironmentId() != "" {
		if err := uuid(s.GetEnvironmentId(), "p2pSignal.environmentId"); err != nil {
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
