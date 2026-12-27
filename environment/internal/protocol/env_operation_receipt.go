package protocol

func validateOperationKeys(requestID string, keys []*EnvOperationKey, settleIDs []string) error {
	if err := uuid(requestID, "envOperation.requestId"); err != nil {
		return err
	}
	if len(keys) == 0 || len(keys) > 32 {
		return invalid("invalid env operation receipt batch size")
	}
	seen := make(map[string]struct{}, len(keys))
	for _, key := range keys {
		if key == nil || key.Kind != EnvOperationKey_EXEC && key.Kind != EnvOperationKey_COPY ||
			!canonicalUUID.MatchString(key.OperationId) || !canonicalUUID.MatchString(key.SourceExecutionId) || !canonicalUUID.MatchString(key.ControlId) {
			return invalid("invalid env operation key")
		}
		if _, duplicate := seen[key.OperationId]; duplicate {
			return invalid("duplicate env operation key")
		}
		seen[key.OperationId] = struct{}{}
	}
	for _, id := range settleIDs {
		// Keys already have canonical IDs, so membership also checks the format.
		if _, listed := seen[id]; !listed {
			return invalid("invalid or duplicate env operation settle ID")
		}
		delete(seen, id)
	}
	return nil
}

// ValidExecOutcome applies to both the streamed result and the control receipt.
func ValidExecOutcome(result *ExecOutcome) bool {
	if result == nil || len(result.ProtoReflect().GetUnknown()) != 0 {
		return false
	}
	switch result.State {
	case ExecOutcome_EXITED, ExecOutcome_TERMINATED:
		return true
	case ExecOutcome_RUNNING, ExecOutcome_UNKNOWN, ExecOutcome_NOT_STARTED:
		return result.ExitCode == nil
	default:
		return false
	}
}
