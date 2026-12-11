package protocol

// maxGrantParamsBytes bounds the capability-owned scope carried by one stream grant.
const maxGrantParamsBytes = 16 * 1024

// validateGrantUpdate checks the base structure of an authorization update. Capability-owned
// stream parameters are decoded and checked by the capability that admits the stream.
func validateGrantUpdate(u *GrantUpdate) error {
	if u.GetSequence() == 0 {
		return invalid("grantUpdate.sequence must be positive")
	}
	if len(u.GetGrants())+len(u.GetRevokedGrantIds()) == 0 {
		return invalid("grantUpdate requires grants or revocations")
	}
	seen := make(map[string]struct{}, len(u.GetGrants())+len(u.GetRevokedGrantIds()))
	for _, grant := range u.GetGrants() {
		if err := validateGrant(grant); err != nil {
			return err
		}
		if _, repeated := seen[grant.GetGrantId()]; repeated {
			return invalid("grantUpdate repeats a grant id")
		}
		seen[grant.GetGrantId()] = struct{}{}
	}
	for _, id := range u.GetRevokedGrantIds() {
		if err := uuid(id, "grantUpdate.revokedGrantIds"); err != nil {
			return err
		}
		if _, repeated := seen[id]; repeated {
			return invalid("grantUpdate repeats a grant id")
		}
		seen[id] = struct{}{}
	}
	return nil
}

func validateGrant(g *Grant) error {
	if g == nil {
		return invalid("grantUpdate.grants contains an empty grant")
	}
	if err := uuid(g.GetGrantId(), "grant.grantId"); err != nil {
		return err
	}
	if len(g.GetSubjectKey()) != 32 {
		return invalid("grant.subjectKey must be 32 bytes")
	}
	switch scope := g.GetScope().(type) {
	case *Grant_Connection:
		return nil
	case *Grant_Stream:
		return validateStreamGrant(scope.Stream)
	default:
		return invalid("grant.scope is required")
	}
}

func validateStreamGrant(s *StreamGrant) error {
	if err := uuid(s.GetReference(), "grant.stream.reference"); err != nil {
		return err
	}
	if len(s.GetParams()) > maxGrantParamsBytes {
		return invalid("grant.stream.params is too large")
	}
	switch s.GetStreamType() {
	case "ide-data":
		if s.GetBindingEpoch() <= 0 || len(s.GetParams()) != 0 {
			return invalid("ide-data grant requires a positive binding epoch and no params")
		}
	case "file", "exec":
		if s.GetBindingEpoch() != 0 || len(s.GetParams()) == 0 {
			return invalid("file and exec grants require params and no binding epoch")
		}
	default:
		return invalid("grant.stream.streamType is not allowed")
	}
	return nil
}
