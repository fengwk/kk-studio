package protocol

import (
	"strings"
	"unicode"
	"unicode/utf8"

	"github.com/fengwk/kk-studio/environment/internal/executionipc"
	"github.com/fengwk/kk-studio/environment/internal/id"
)

// validateMessage dispatches one envelope payload to the validator for its message family. Case
// order and rejection messages mirror the control protocol contract shared with Studio.
func validateMessage(e *Envelope) error {
	switch x := e.Payload.(type) {
	case *Envelope_Cancel, *Envelope_Recover, *Envelope_RecoverNotFound, *Envelope_ExecutionExited, *Envelope_ExecutionExitAck:
		return nil
	case *Envelope_Settings:
		return nil
	case *Envelope_EnvironmentConfig:
		return validateEnvironmentConfig(x.EnvironmentConfig)
	case *Envelope_Ready:
		return validateReady(x.Ready)
	case *Envelope_Heartbeat:
		return validateHeartbeat(x.Heartbeat)
	case *Envelope_RuntimeStatus:
		return validateRuntimeStatus(x.RuntimeStatus)
	case *Envelope_Invoke:
		return validateInvoke(x.Invoke)
	case *Envelope_ExecutionCall:
		return validateExecutionCall(x.ExecutionCall)
	case *Envelope_ExecutionResult:
		return validateExecutionResult(x.ExecutionResult)
	case *Envelope_TempPublication:
		return validateTempPublication(x.TempPublication)
	case *Envelope_TempPublicationResult:
		if err := uuid(x.TempPublicationResult.RequestId, "tempPublicationResult.requestId"); err != nil {
			return err
		}
		if x.TempPublicationResult.ReceiptId != nil {
			return positiveID(x.TempPublicationResult.GetReceiptId(), "tempPublicationResult.receiptId")
		}
	case *Envelope_EnvOperationReceiptQuery:
		q := x.EnvOperationReceiptQuery
		return validateOperationKeys(q.RequestId, q.Operations, q.SettleOperationIds)
	case *Envelope_EnvOperationReceiptResult:
		result := x.EnvOperationReceiptResult
		keys := make([]*EnvOperationKey, 0, len(result.Receipts))
		for _, receipt := range result.Receipts {
			key := receipt.GetOperation()
			switch outcome := receipt.GetOutcome().(type) {
			case *EnvOperationReceipt_Exec:
				if key.GetKind() != EnvOperationKey_EXEC || !ValidExecOutcome(outcome.Exec) {
					return invalid("invalid exec receipt")
				}
			case *EnvOperationReceipt_Copy:
				if key.GetKind() != EnvOperationKey_COPY || outcome.Copy < EnvOperationReceipt_PENDING || outcome.Copy > EnvOperationReceipt_NOT_STARTED {
					return invalid("invalid copy receipt")
				}
			default:
				return invalid("missing env operation outcome")
			}
			keys = append(keys, key)
		}
		return validateOperationKeys(result.RequestId, keys, nil)
	case *Envelope_Started:
		if x.Started.Replayed != nil && !x.Started.GetReplayed() {
			return invalid("started.replayed must be true when present")
		}
	case *Envelope_Progress:
		return validateResult(x.Progress.Result, "progress", false)
	case *Envelope_Completed:
		return validateResult(x.Completed.Result, "completed", true)
	case *Envelope_Failed:
		return requireString(x.Failed.Message, "failed.message", 4096)
	case *Envelope_Cancelled:
		return requireString(x.Cancelled.Reason, "cancelled.reason", 4096)
	case *Envelope_ResourceUploadRequest:
		return validateUploadRequest(x.ResourceUploadRequest)
	case *Envelope_ResourceUploadTicket:
		return validateUploadTicket(x.ResourceUploadTicket)
	case *Envelope_ResourceUploadCommit:
		if err := uuid(x.ResourceUploadCommit.GetTransferId(), "resourceUploadCommit.transferId"); err != nil {
			return err
		}
		return positiveID(x.ResourceUploadCommit.GetUploadId(), "resourceUploadCommit.uploadId")
	case *Envelope_Update:
		if err := uuid(x.Update.GetOperationId(), "update.operationId"); err != nil {
			return err
		}
		return daemonVersion(x.Update.GetTargetVersion(), "update.targetVersion")
	case *Envelope_UpdateResult:
		return validateUpdateResult(x.UpdateResult)
	case *Envelope_IdeCommand:
		return validateIDECommand(x.IdeCommand)
	case *Envelope_IdeResult:
		return validateIDEResult(x.IdeResult)
	case *Envelope_P2PSignal:
		return validateP2PSignal(x.P2PSignal)
	case *Envelope_GrantUpdate:
		return validateGrantUpdate(x.GrantUpdate)
	case *Envelope_GrantAck:
		if x.GrantAck.GetSequence() == 0 {
			return invalid("grantAck.sequence must be positive")
		}
	case *Envelope_CapabilityConfig:
		return validateCapabilityConfig(x.CapabilityConfig)
	case *Envelope_CapabilityConfigResult:
		return validateCapabilityConfigResult(x.CapabilityConfigResult)
	case *Envelope_LocalTurnControl:
		v := x.LocalTurnControl
		if v.Action == nil || v.RequestId == "" || len(v.RequestId) > 256 {
			return invalid("local turn control requires action and request identity")
		}
		switch v.Action.(type) {
		case *LocalTurnControl_Probe, *LocalTurnControl_ListModels, *LocalTurnControl_Inventory:
			if v.RunId != nil {
				return invalid("local discovery control must not declare a runId")
			}
		default:
			if err := positiveID(v.GetRunId(), "localTurnControl.runId"); err != nil {
				return err
			}
			if err := validateLocalExecutionIDs(v); err != nil {
				return err
			}
		}
		if action, ok := v.Action.(*LocalTurnControl_Probe); ok && action.Probe == nil {
			return invalid("local runtime probe is required")
		}
		if action, ok := v.Action.(*LocalTurnControl_ListModels); ok && action.ListModels == nil {
			return invalid("local model query is required")
		}
		if action, ok := v.Action.(*LocalTurnControl_Inventory); ok && action.Inventory == nil {
			return invalid("local inventory query is required")
		}
		if probe := v.GetProbe(); probe != nil {
			if len(probe.GetRuntimes()) > maxLocalRuntimeProbeRuntimes {
				return invalid("localTurnControl.probe.runtimes exceeds its limit")
			}
			for _, runtime := range probe.GetRuntimes() {
				value := runtime
				if err := requireString(&value, "localTurnControl.probe.runtimes", 128); err != nil {
					return err
				}
			}
		}
		if query := v.GetListModels(); query != nil {
			if query.GetRuntime() == "" || len(query.GetRuntime()) > 256 {
				return invalid("local model query requires a runtime")
			}
			if !absolutePath(query.GetCwd()) || strings.IndexByte(query.GetCwd(), 0) >= 0 {
				return invalid("local model query cwd must be an absolute path without NUL")
			}
		}
		if query := v.GetInventory(); query != nil {
			if err := validateLocalInventoryQuery(query); err != nil {
				return err
			}
		}
		if v.GetReceiptOnly() && v.GetAnswer() == nil && v.GetSteer() == nil {
			return invalid("local turn receipt-only control requires answer or steer")
		}
	case *Envelope_LocalTurnResult:
		v := x.LocalTurnResult
		if v.RequestId == "" || len(v.RequestId) > 256 || v.State < 0 || v.State > LocalTurnState_LOCAL_TURN_EXITED || v.History < 0 || v.History > LocalTurnHistory_LOCAL_HISTORY_EPOCH_MISMATCH || v.AckedCursor > v.LastCursor || v.NoStartEvidence < 0 || v.NoStartEvidence > LocalNoStartEvidence_LOCAL_NO_START_PRE_PROCESS_FAILURE {
			return invalid("invalid local turn result")
		}
		if v.RunId != nil && v.GetRunId() <= 0 || v.ExecutionId != nil && (v.GetExecutionId() <= 0 || v.RunId == nil) {
			return invalid("invalid local turn result identity")
		}
		if (v.Models != nil || v.Inventory != nil || len(v.Capabilities) != 0) && v.RunId != nil {
			return invalid("local discovery result must not declare a runId")
		}
		if v.RunId == nil && (v.State != LocalTurnState_LOCAL_TURN_UNKNOWN || v.NoStartEvidence != LocalNoStartEvidence_LOCAL_NO_START_UNSPECIFIED || v.Terminal != nil || v.Exit != nil || v.StreamEpoch != "" || v.LastCursor != 0 || v.History != LocalTurnHistory_LOCAL_HISTORY_UNAVAILABLE) {
			return invalid("local turn result requires runId")
		}
		switch v.NoStartEvidence {
		case LocalNoStartEvidence_LOCAL_NO_START_DEFINITIVE_REJECTION, LocalNoStartEvidence_LOCAL_NO_START_SEALED:
			if v.State != LocalTurnState_LOCAL_TURN_NOT_STARTED || v.StreamEpoch != "" || v.AckedCursor != 0 || v.LastCursor != 0 || v.Terminal != nil || v.Exit != nil {
				return invalid("invalid local turn no-start proof")
			}
		case LocalNoStartEvidence_LOCAL_NO_START_PRE_PROCESS_FAILURE:
			if v.State != LocalTurnState_LOCAL_TURN_NOT_STARTED || v.Exit != nil || v.Terminal == nil {
				return invalid("invalid local turn pre-process proof")
			}
		}
		if err := validateLocalInventoryResult(v); err != nil {
			return err
		}
	case *Envelope_Error:
		return requireString(x.Error.Message, "error.message", 4096)
	default:
		return invalid("unsupported message")
	}
	return nil
}

func validateLocalExecutionIDs(v *LocalTurnControl) error {
	var authorization *LocalLaunchAuthorization
	switch action := v.Action.(type) {
	case *LocalTurnControl_Start:
		authorization = action.Start.GetAuthorization()
	case *LocalTurnControl_Compact:
		authorization = action.Compact.GetAuthorization()
	case *LocalTurnControl_Attach:
		authorization = action.Attach.GetAuthorization()
	case *LocalTurnControl_Abort:
		return positiveID(action.Abort.GetExecutionId(), "localTurnControl.abort.executionId")
	case *LocalTurnControl_Answer:
		return positiveID(action.Answer.GetExecutionId(), "localTurnControl.answer.executionId")
	case *LocalTurnControl_Steer:
		return positiveID(action.Steer.GetExecutionId(), "localTurnControl.steer.executionId")
	case *LocalTurnControl_Approve:
		return validateLocalTurnApprove(action.Approve)
	case *LocalTurnControl_StopJob:
		return positiveID(action.StopJob.GetExecutionId(), "localTurnControl.stopJob.executionId")
	}
	if err := positiveID(authorization.GetExecutionId(), "localTurnControl.authorization.executionId"); err != nil {
		return err
	}
	return positiveID(authorization.GetControlId(), "localTurnControl.authorization.controlId")
}

func validateLocalTurnApprove(approve *LocalTurnApprove) error {
	if err := positiveID(approve.GetExecutionId(), "localTurnControl.approve.executionId"); err != nil {
		return err
	}
	if size := len(approve.GetApprovalId()); size == 0 || size > 256 {
		return invalid("localTurnControl.approve.approvalId must be 1..256 bytes")
	}
	if decision := approve.GetDecision(); decision != LocalTurnApprove_ALLOW && decision != LocalTurnApprove_DENY {
		return invalid("localTurnControl.approve.decision must be ALLOW or DENY")
	}
	if len(approve.GetReason()) > 4096 {
		return invalid("localTurnControl.approve.reason exceeds 4096 bytes")
	}
	return nil
}

func validateExecutionIdentity(v *ExecutionIdentity, path string) error {
	if v == nil {
		return invalid(path + " is required")
	}
	if v.ExecutionId <= 0 || v.ControlId <= 0 {
		return invalid(path + " requires positive executionId and controlId")
	}
	if !absolutePath(v.GetCwd()) || strings.IndexByte(v.GetCwd(), 0) >= 0 {
		return invalid(path + ".cwd must be an absolute path without NUL")
	}
	return nil
}

// absolutePath recognizes Unix, drive-rooted Windows, and UNC paths independent of this host OS.
func absolutePath(value string) bool {
	if strings.HasPrefix(value, "/") {
		return true
	}
	if len(value) >= 3 && ((value[0] >= 'A' && value[0] <= 'Z') || (value[0] >= 'a' && value[0] <= 'z')) && value[1] == ':' && (value[2] == '/' || value[2] == '\\') {
		return true
	}
	if strings.HasPrefix(value, `\\`) {
		parts := strings.Split(strings.TrimLeft(value, `\`), `\`)
		return len(parts) >= 2 && parts[0] != "" && parts[1] != ""
	}
	return false
}

func validateExecutionCall(v *ExecutionCall) error {
	if err := validateExecutionIdentity(v.Execution, "executionCall.execution"); err != nil {
		return err
	}
	if err := requireString(&v.Operation, "executionCall.operation", 128); err != nil {
		return err
	}
	if err := validateExecutionArguments(v.GetOperation(), v.GetArgs(), v.GetPluginTransfer()); err != nil {
		return err
	}
	if v.Operation == "mcp.call" && !strings.HasPrefix(v.Args[0], "user:") {
		return invalid("only personal MCP calls can be forwarded")
	}
	if v.PluginTransfer != nil {
		return validatePluginTransfer(v.GetOperation(), v.GetArgs(), v.PluginTransfer)
	}
	return nil
}

func validatePluginTransfer(operation string, args []string, transfer *PluginTransfer) error {
	if operation != "mcp.call" {
		return invalid("executionCall.pluginTransfer is only valid for mcp.call")
	}
	if err := uuid(transfer.GetOperationId(), "executionCall.pluginTransfer.operationId"); err != nil {
		return err
	}
	if len(args) < 3 || !strings.HasPrefix(args[0], "user:") || len(args[0]) == 5 || args[1] != "--tool" || strings.TrimSpace(args[2]) == "" {
		return invalid("plugin transfer requires a personal server and tool")
	}
	switch transfer.GetPhase() {
	case PluginTransferPhase_PLUGIN_TRANSFER_RESERVE:
		if len(args) < 4 || len(args) > 35 {
			return invalid("plugin transfer reserve requires 1 to 32 files")
		}
		for _, raw := range args[3:] {
			if jsonField(raw, "plugin transfer metadata", 4096*4, true) != nil {
				return invalid("plugin transfer reserve metadata must be JSON objects")
			}
		}
	case PluginTransferPhase_PLUGIN_TRANSFER_INVOKE:
	case PluginTransferPhase_PLUGIN_TRANSFER_ABORT, PluginTransferPhase_PLUGIN_TRANSFER_STATUS:
		if len(args) != 3 {
			return invalid("plugin transfer abort/status accepts only server and tool")
		}
	default:
		return invalid("executionCall.pluginTransfer.phase is invalid")
	}
	return nil
}

// ValidateExecutionArguments checks known operations and their argument grammar and bounds.
func ValidateExecutionArguments(operation string, args []string) error {
	return validateExecutionArguments(operation, args, nil)
}

func validateExecutionArguments(operation string, args []string, transfer *PluginTransfer) error {
	if len(args) > 256 {
		return invalid("executionCall.args exceeds its limit")
	}
	spec, studio := executionipc.StudioExecutionSyntax(operation)
	offset := 0
	if studio && spec.Subject != "" && len(args) > 0 && !strings.HasPrefix(args[0], "-") {
		offset = 1
	}
	for i, arg := range args {
		if !utf8.ValidString(arg) {
			return invalid("executionCall.args contains an invalid argument")
		}
		if utf16Length(arg) > 4096 {
			return invalid("executionCall.args exceeds its limit")
		}
		multiline := operation == "mcp.call" && i >= 4 && i%2 == 0 && transfer.GetPhase() != PluginTransferPhase_PLUGIN_TRANSFER_RESERVE
		if studio && i > offset && (i-offset)%2 == 1 && args[i-1] == "--message" {
			multiline = true
		}
		for _, c := range arg {
			if unicode.IsControl(c) && !(multiline && (c == '\r' || c == '\n' || c == '\t')) {
				return invalid("executionCall.args contains an invalid argument")
			}
		}
	}
	switch operation {
	case "cli.capabilities":
		if len(args) != 0 {
			return invalid("cli.capabilities takes no arguments")
		}
	case "mcp.list":
		if len(args) > 1 || len(args) == 1 && (strings.TrimSpace(args[0]) == "" || args[0] == "user:") {
			return invalid("invalid MCP server")
		}
	case "mcp.call":
		if len(args) < 3 || strings.TrimSpace(args[0]) == "" || args[0] == "user:" || args[1] != "--tool" || strings.TrimSpace(args[2]) == "" {
			return invalid("MCP call requires a server and tool")
		}
		if transfer.GetPhase() == PluginTransferPhase_PLUGIN_TRANSFER_RESERVE {
			return nil
		}
		if len(args)%2 == 0 {
			return invalid("MCP arguments require values")
		}
		seen := map[string]bool{"--tool": true, "--confirmation": true}
		for j := 3; j < len(args); j += 2 {
			key := args[j]
			if len(key) <= 2 || !strings.HasPrefix(key, "--") || strings.Contains(key, "=") || seen[key] || (key == "--args" && len(args) != 5) {
				return invalid("invalid MCP argument")
			}
			seen[key] = true
		}
	case "env.exec":
		if len(args) == 0 {
			return invalid("env.exec requires a command")
		}
		switch args[0] {
		case "start":
			if len(args) != 4 || !canonicalUUID.MatchString(args[1]) || !id.Valid(args[2]) || !absolutePath(args[3]) {
				return invalid("env.exec start requires an operation key, target ID and workdir")
			}
		case "status", "not-started":
			if len(args) != 2 || !(id.Valid(args[1]) || canonicalUUID.MatchString(args[1])) {
				return invalid("env.exec status requires an operation ID or request key")
			}
		default:
			return invalid("env.exec command is not allowed")
		}
	case "env.cp":
		if len(args) == 0 {
			return invalid("env.cp requires a command")
		}
		switch args[0] {
		case "start":
			if len(args) != 6 || !canonicalUUID.MatchString(args[1]) || !id.Valid(args[2]) || !id.Valid(args[3]) ||
				args[2] == args[3] || !absolutePath(args[4]) || !absolutePath(args[5]) {
				return invalid("env.cp start requires operation, source, destination, source path and destination path")
			}
		case "status", "not-started":
			if len(args) != 2 || !(id.Valid(args[1]) || canonicalUUID.MatchString(args[1])) {
				return invalid("env.cp status requires an operation ID or request key")
			}
		case "publish-local":
			if len(args) != 2 || !id.Valid(args[1]) {
				return invalid("env.cp command requires an operation ID")
			}
		default:
			return invalid("env.cp command is not allowed")
		}
	case "resource.download":
		if len(args) != 1 {
			return invalid("resource.download requires one resource URI")
		}
		token, ok := strings.CutPrefix(args[0], "resource://files/")
		if !ok || !canonicalUUID.MatchString(token) {
			return invalid("resource.download requires a file resource URI")
		}
	default:
		if !studio {
			return invalid("executionCall.operation is not allowed")
		}
		return validateStudioArguments(operation, spec, args)
	}
	return nil
}

func validateExecutionResult(v *ExecutionResult) error {
	if v.GetOutcome() == nil {
		return invalid("executionResult.outcome is required")
	}
	switch outcome := v.GetOutcome().(type) {
	case *ExecutionResult_ResultJson:
		return jsonField(outcome.ResultJson, "executionResult.resultJson", MaxFrameSize, true)
	case *ExecutionResult_ErrorCode:
		if outcome.ErrorCode < ExecutionErrorCode_EXECUTION_FORBIDDEN || outcome.ErrorCode > ExecutionErrorCode_EXECUTION_FAILED {
			return invalid("executionResult.errorCode is invalid")
		}
	default:
		return invalid("executionResult.outcome is invalid")
	}
	return nil
}

func validateUpdateResult(v *UpdateResult) error {
	if err := requireString(v.OperationId, "updateResult.operationId", 256); err != nil {
		return err
	}
	if v.Phase < UpdatePhase_UPDATE_ACCEPTED || v.Phase > UpdatePhase_UPDATE_FAILED {
		return invalid("updateResult.phase is required")
	}
	if v.Message != nil {
		if err := requireString(v.Message, "updateResult.message", 500); err != nil {
			return err
		}
	}
	if v.Message != nil && hasControl(v.GetMessage()) {
		return invalid("updateResult.message must not contain control characters")
	}
	return nil
}

func validateUploadRequest(v *ResourceUploadRequest) error {
	if err := uuid(v.GetTransferId(), "resourceUploadRequest.transferId"); err != nil {
		return err
	}
	if err := mediaType(v.GetMediaType(), "resourceUploadRequest.mediaType"); err != nil {
		return err
	}
	if v.Name != nil {
		if err := requireBytesString(v.Name, "resourceUploadRequest.name", true, 512); err != nil {
			return err
		}
	}
	if v.Size == nil || v.GetSize() < 0 || v.GetSize() > maxSafeInteger {
		return invalid("resourceUploadRequest.size must be a non-negative safe integer")
	}
	return sha(v.GetSha256(), "resourceUploadRequest.sha256")
}

func validateInvoke(v *Invoke) error {
	if v.CapabilityId == nil || !capabilityPattern.MatchString(v.GetCapabilityId()) {
		return invalid("invoke.capabilityId has invalid syntax")
	}
	if v.ArgumentsJson == nil {
		return invalid("invoke.argumentsJson is required")
	}
	if err := jsonField(v.GetArgumentsJson(), "invoke.argumentsJson", MaxFrameSize, true); err != nil {
		return err
	}
	if err := validateArgumentIDs(v.GetCapabilityId(), v.GetArgumentsJson()); err != nil {
		return err
	}
	if v.TimeoutMillis == nil || v.GetTimeoutMillis() < 0 || v.GetTimeoutMillis() > maxSafeInteger {
		return invalid("invoke.timeoutMillis must be a non-negative safe integer")
	}
	if v.MaxOutputBytes != nil && (v.GetMaxOutputBytes() < 0 || v.GetMaxOutputBytes() > maxSafeInteger) {
		return invalid("invoke.maxOutputBytes must be a non-negative safe integer")
	}
	if v.Execution != nil {
		if v.GetCapabilityId() != "process.exec" {
			return invalid("invoke.execution is only valid for process.exec")
		}
		if err := validateExecutionIdentity(v.Execution, "invoke.execution"); err != nil {
			return err
		}
	}
	if v.ExpectedFile != nil {
		capabilityID := v.GetCapabilityId()
		if capabilityID != "fs.edit" && capabilityID != "fs.write" {
			return invalid("invoke.expectedFile is only valid for fs.edit and fs.write")
		}
		if err := requireString(v.ExpectedFile.Path, "invoke.expectedFile.path", 0); err != nil {
			return err
		}
		if v.ExpectedFile.Sha256 == nil {
			if capabilityID == "fs.edit" {
				return invalid("invoke.expectedFile.sha256 is required")
			}
		} else if err := sha(v.ExpectedFile.GetSha256(), "invoke.expectedFile.sha256"); err != nil {
			return err
		}
	}
	return nil
}
