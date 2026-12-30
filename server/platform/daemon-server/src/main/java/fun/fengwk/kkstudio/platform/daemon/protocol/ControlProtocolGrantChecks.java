package fun.fengwk.kkstudio.platform.daemon.protocol;

import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requireNoUnknown;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requirePayload;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requirePositiveId;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requireText;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requireUuid;

import com.google.protobuf.InvalidProtocolBufferException;

import fun.fengwk.kkstudio.common.id.Uuids;
import fun.fengwk.kkstudio.common.number.DecimalLongs;

import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;

/** Semantic validation for the owner-to-Daemon grant update and acknowledgement protocol. */
final class ControlProtocolGrantChecks {
  private static final Pattern OPERATION_KEY = Pattern.compile("^[0-9a-f]{64}$");
  private static final int MAX_GRANT_PARAMS_BYTES = 16 * 1024;

  private ControlProtocolGrantChecks() {}

  static void validateUpdate(Envelope envelope) {
    requirePayload(envelope, Envelope.PayloadCase.GRANT_UPDATE, "GRANT_UPDATE");
    GrantUpdate update = envelope.getGrantUpdate();
    requireNoUnknown(update, "grantUpdate");
    if (update.getSequence() <= 0) {
      throw new ControlProtocolException("grantUpdate.sequence must be positive");
    }
    if (update.getGrantsCount() + update.getRevokedCount() == 0) {
      throw new ControlProtocolException("grantUpdate requires grants or revocations");
    }
    Set<GrantKey> keys = new HashSet<>();
    for (int index = 0; index < update.getGrantsCount(); index++) {
      Grant grant = update.getGrants(index);
      validateGrant(grant, "grantUpdate.grants[" + index + "]");
      if (!keys.add(grant.getKey())) {
        throw new ControlProtocolException("grantUpdate must not repeat a grant key");
      }
    }
    for (int index = 0; index < update.getRevokedCount(); index++) {
      GrantKey key = update.getRevoked(index);
      validateKey(key, "grantUpdate.revoked[" + index + "]");
      if (!keys.add(key)) {
        throw new ControlProtocolException("grantUpdate must not repeat a grant key");
      }
    }
  }

  static void validateAck(Envelope envelope) {
    requirePayload(envelope, Envelope.PayloadCase.GRANT_ACK, "GRANT_ACK");
    GrantAck ack = envelope.getGrantAck();
    requireNoUnknown(ack, "grantAck");
    if (ack.getSequence() <= 0) {
      throw new ControlProtocolException("grantAck.sequence must be positive");
    }
  }

  private static void validateGrant(Grant grant, String path) {
    requireNoUnknown(grant, path);
    if (!grant.hasKey()) {
      throw new ControlProtocolException(path + ".key is required");
    }
    if (grant.getParams().size() > MAX_GRANT_PARAMS_BYTES) {
      throw new ControlProtocolException(path + ".params exceeds its byte limit");
    }
    GrantKey key = grant.getKey();
    validateKey(key, path + ".key");
    switch (key.getStreamType()) {
      case "" -> {
        if (!key.getReference().isEmpty()
            || grant.getBindingEpoch() != 0
            || !grant.getParams().isEmpty()) {
          throw new ControlProtocolException(path + " has invalid connection grant fields");
        }
      }
      case "file" -> {
        if (grant.getParams().isEmpty() || grant.getBindingEpoch() != 0) {
          throw new ControlProtocolException(
              path + ".bindingEpoch must be zero and params required for file grants");
        }
        FileStreamGrant file = parseFileGrant(grant, path);
        if (file.hasCopy()) {
          requireOperationReference(key.getReference(), path + ".key.reference");
        } else {
          requireUuid(true, key.getReference(), path + ".key.reference");
        }
        validateFileGrant(file, path + ".file");
      }
      case "exec" -> {
        if (grant.getParams().isEmpty() || grant.getBindingEpoch() != 0) {
          throw new ControlProtocolException(
              path + ".bindingEpoch must be zero and params required for exec grants");
        }
        ExecStreamGrant exec = parseExecGrant(grant, path);
        requirePositiveId(true, exec.getExecutionId(), path + ".exec.executionId");
        requirePositiveId(true, exec.getControlId(), path + ".exec.controlId");
        requireText(true, exec.getWorkdir(), path + ".exec.workdir", 4096, true);
      }
      case "ide-data" -> {
        if (grant.getBindingEpoch() <= 0 || !grant.getParams().isEmpty()) {
          throw new ControlProtocolException(path + " has invalid ide-data grant fields");
        }
      }
      default -> throw new ControlProtocolException(path + ".key.streamType is unsupported");
    }
  }

  private static void validateKey(GrantKey key, String path) {
    requireNoUnknown(key, path);
    if (key.getSubjectKey().size() != 32) {
      throw new ControlProtocolException(path + ".subjectKey must contain 32 bytes");
    }
    switch (key.getStreamType()) {
      case "" -> {
        if (!key.getReference().isEmpty()) {
          throw new ControlProtocolException(
              path + " connection grant key must not carry a reference");
        }
      }
      case "exec" -> requireOperationReference(key.getReference(), path + ".reference");
      case "file" -> {
        // Revocations carry only the key, not the file grant's kind.
        if (Uuids.parseCanonicalOrNull(key.getReference()) == null) {
          requireOperationReference(key.getReference(), path + ".reference");
        }
      }
      case "ide-data" -> requireUuid(true, key.getReference(), path + ".reference");
      default -> throw new ControlProtocolException(path + ".streamType is not allowed");
    }
  }

  private static void requireOperationReference(String reference, String path) {
    try {
      DecimalLongs.parsePositive(reference, path);
    } catch (IllegalArgumentException invalid) {
      throw new ControlProtocolException(
          path + " must be a canonical positive decimal operation ID");
    }
  }

  private static FileStreamGrant parseFileGrant(Grant grant, String path) {
    try {
      FileStreamGrant file = FileStreamGrant.parseFrom(grant.getParams());
      requireNoUnknown(file, path + ".file");
      return file;
    } catch (InvalidProtocolBufferException malformed) {
      throw new ControlProtocolException(
          path + ".params must contain a FileStreamGrant", malformed);
    }
  }

  private static ExecStreamGrant parseExecGrant(Grant grant, String path) {
    try {
      ExecStreamGrant exec = ExecStreamGrant.parseFrom(grant.getParams());
      requireNoUnknown(exec, path + ".exec");
      return exec;
    } catch (InvalidProtocolBufferException malformed) {
      throw new ControlProtocolException(
          path + ".params must contain an ExecStreamGrant", malformed);
    }
  }

  private static void validateFileGrant(FileStreamGrant grant, String path) {
    switch (grant.getKindCase()) {
      case UPLOAD -> {
        requireText(true, grant.getUpload().getCwd(), path + ".upload.cwd", 4096, true);
        String key = grant.getUpload().getOperationKey();
        if (!OPERATION_KEY.matcher(key).matches()) {
          throw new ControlProtocolException(path + ".upload.operationKey has invalid syntax");
        }
      }
      case READ -> requireUuid(
          true, grant.getRead().getManagedEntryId(), path + ".read.managedEntryId");
      case COPY -> {
        FileCopyGrant copy = grant.getCopy();
        requireNoUnknown(copy, path + ".copy");
        requirePositiveId(true, copy.getExecutionId(), path + ".copy.executionId");
        requirePositiveId(true, copy.getControlId(), path + ".copy.controlId");
        if (copy.getReadPath().isEmpty() && copy.getWritePath().isEmpty()) {
          throw new ControlProtocolException(path + ".copy must declare a path");
        }
        if (!copy.getReadPath().isEmpty()) {
          requireText(true, copy.getReadPath(), path + ".copy.readPath", 4096, true);
        }
        if (!copy.getWritePath().isEmpty()) {
          requireText(true, copy.getWritePath(), path + ".copy.writePath", 4096, true);
        }
      }
      case SKILL -> requireNoUnknown(grant.getSkill(), path + ".skill");
      case KIND_NOT_SET -> throw new ControlProtocolException(path + " kind is required");
    }
  }
}
