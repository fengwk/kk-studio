package fun.fengwk.kkstudio.platform.daemon.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.protobuf.ByteString;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

class ControlProtocolGrantChecksTest {
  private static final Long ENVIRONMENT = 9108L;
  private static final String OPERATION_ID = "9007199254740993";

  @Test
  void grantUpdatesAndAcknowledgementsPassTheControlCodec() throws Exception {
    String uploadReference = UUID.randomUUID().toString();
    FileStreamGrant file =
        FileStreamGrant.newBuilder()
            .setUpload(
                FileUploadGrant.newBuilder()
                    .setCwd("/work")
                    .setOperationKey("0123456789abcdef".repeat(4)))
            .build();
    Grant connection =
        Grant.newBuilder()
            .setKey(GrantKey.newBuilder().setSubjectKey(ByteString.copyFrom(new byte[32])))
            .build();
    Grant upload = grant("file", uploadReference, 0, file.toByteString());
    Long executionId = 501L;
    Long controlId = 502L;
    Grant read =
        grant(
            "file",
            UUID.randomUUID().toString(),
            0,
            FileStreamGrant.newBuilder()
                .setRead(FileReadGrant.newBuilder().setManagedEntryId(UUID.randomUUID().toString()))
                .build()
                .toByteString());
    Grant copy =
        grant(
            "file",
            OPERATION_ID,
            0,
            FileStreamGrant.newBuilder()
                .setCopy(
                    FileCopyGrant.newBuilder()
                        .setExecutionId(executionId)
                        .setControlId(controlId)
                        .setReadPath("/from")
                        .setWritePath("/to"))
                .build()
                .toByteString());
    Grant skill =
        grant(
            "file",
            UUID.randomUUID().toString(),
            0,
            FileStreamGrant.newBuilder()
                .setSkill(FileSkillGrant.getDefaultInstance())
                .build()
                .toByteString());
    Grant exec =
        grant(
            "exec",
            Long.toString(Long.MAX_VALUE),
            0,
            ExecStreamGrant.newBuilder()
                .setExecutionId(executionId)
                .setControlId(controlId)
                .setWorkdir("/work")
                .build()
                .toByteString());
    Grant ideData = grant("ide-data", UUID.randomUUID().toString(), 1, ByteString.EMPTY);
    Envelope update =
        Envelope.newBuilder()
            .setMessageType(MessageType.GRANT_UPDATE)
            .setEnvironmentId(ENVIRONMENT)
            .setGrantUpdate(
                GrantUpdate.newBuilder()
                    .setSequence(1)
                    .addGrants(upload)
                    .addGrants(read)
                    .addGrants(copy)
                    .addGrants(skill)
                    .addGrants(exec)
                    .addGrants(ideData)
                    .addGrants(connection))
            .build();

    byte[] frame = ControlProtocolCodec.encodeFrame(update);
    assertEquals(frame.length - ControlFraming.PREFIX_BYTES, ByteBuffer.wrap(frame).getInt());
    assertEquals(
        update,
        ControlProtocolCodec.decodeBinary(
            Arrays.copyOfRange(frame, ControlFraming.PREFIX_BYTES, frame.length)));
    assertEquals(
        MessageType.GRANT_ACK,
        ControlProtocolCodec.decodeBinary(
                ControlProtocolCodec.encodeBinary(
                    Envelope.newBuilder()
                        .setMessageType(MessageType.GRANT_ACK)
                        .setEnvironmentId(ENVIRONMENT)
                        .setGrantAck(GrantAck.newBuilder().setSequence(1))
                        .build()))
            .getMessageType());
    Envelope revoke =
        update(
            GrantUpdate.newBuilder()
                .setSequence(2)
                .addRevoked(copy.getKey())
                .addRevoked(exec.getKey())
                .addRevoked(upload.getKey())
                .addRevoked(ideData.getKey()));
    assertEquals(
        revoke, ControlProtocolCodec.decodeBinary(ControlProtocolCodec.encodeBinary(revoke)));
    assertTrue(ControlProtocolCodec.isManagement(MessageType.GRANT_UPDATE));
    assertTrue(ControlProtocolCodec.isManagement(MessageType.GRANT_ACK));
  }

  @Test
  void rejectsReferencesFromTheWrongGrantScope() {
    String uuid = "cccccccc-cccc-4ccc-8ccc-cccccccccccc";
    ByteString copy =
        FileStreamGrant.newBuilder()
            .setCopy(
                FileCopyGrant.newBuilder()
                    .setExecutionId(501L)
                    .setControlId(502L)
                    .setWritePath("/to"))
            .build()
            .toByteString();
    ByteString exec =
        ExecStreamGrant.newBuilder()
            .setExecutionId(501L)
            .setControlId(502L)
            .setWorkdir("/work")
            .build()
            .toByteString();
    ByteString upload =
        FileStreamGrant.newBuilder()
            .setUpload(
                FileUploadGrant.newBuilder()
                    .setCwd("/work")
                    .setOperationKey("0123456789abcdef".repeat(4)))
            .build()
            .toByteString();
    for (Grant grant :
        List.of(
            grant("file", uuid, 0, copy),
            grant("exec", uuid, 0, exec),
            grant("file", OPERATION_ID, 0, upload),
            grant("ide-data", OPERATION_ID, 1, ByteString.EMPTY))) {
      Envelope envelope = update(GrantUpdate.newBuilder().setSequence(1).addGrants(grant));
      var error =
          assertThrows(
              ControlProtocolException.class, () -> ControlProtocolCodec.encodeBinary(envelope));
      assertTrue(error.getMessage().contains("key.reference"));
    }
  }

  @Test
  void rejectsNonpositiveExecGrantExecutionId() {
    for (long id : new long[] {0, -1}) {
      var exec =
          ExecStreamGrant.newBuilder()
              .setExecutionId(id)
              .setControlId(502L)
              .setWorkdir("/work")
              .build();
      var envelope =
          update(
              GrantUpdate.newBuilder()
                  .setSequence(1)
                  .addGrants(grant("exec", "501", 0, exec.toByteString())));
      var error =
          assertThrows(
              ControlProtocolException.class, () -> ControlProtocolCodec.encodeBinary(envelope));
      assertTrue(
          error
              .getMessage()
              .startsWith("grantUpdate.grants[0].exec.executionId must be present and in 1.."));
    }
  }

  @Test
  void rejectsNoncanonicalOperationReferencesOnGrantAndRevoke() {
    ByteString exec =
        ExecStreamGrant.newBuilder()
            .setExecutionId(501L)
            .setControlId(502L)
            .setWorkdir("/work")
            .build()
            .toByteString();
    for (String invalid : List.of("0", "01", "-1", "+1", "1 ", "9223372036854775808")) {
      Grant grant = grant("exec", invalid, 0, exec);
      Envelope upsert = update(GrantUpdate.newBuilder().setSequence(1).addGrants(grant));
      assertThrows(ControlProtocolException.class, () -> ControlProtocolCodec.encodeBinary(upsert));
      for (String type : List.of("exec", "file")) {
        GrantKey key = grant.getKey().toBuilder().setStreamType(type).build();
        Envelope revoke = update(GrantUpdate.newBuilder().setSequence(1).addRevoked(key));
        assertThrows(
            ControlProtocolException.class, () -> ControlProtocolCodec.encodeBinary(revoke));
      }
    }
  }

  @Test
  void rejectsInvalidAckSequenceAndGrantOperationKeys() {
    Envelope ack =
        Envelope.newBuilder()
            .setMessageType(MessageType.GRANT_ACK)
            .setEnvironmentId(ENVIRONMENT)
            .setGrantAck(GrantAck.getDefaultInstance())
            .build();
    ControlProtocolException invalidAck =
        assertThrows(ControlProtocolException.class, () -> ControlProtocolValidator.validate(ack));
    assertEquals("grantAck.sequence must be positive", invalidAck.getMessage());

    Grant invalidGrant =
        Grant.newBuilder()
            .setKey(
                GrantKey.newBuilder()
                    .setSubjectKey(ByteString.copyFrom(new byte[32]))
                    .setStreamType("file")
                    .setReference("not-an-operation-id"))
            .build();
    Envelope update = update(GrantUpdate.newBuilder().setSequence(1).addGrants(invalidGrant));
    assertThrows(ControlProtocolException.class, () -> ControlProtocolValidator.validate(update));

    Grant invalidOperationKey =
        Grant.newBuilder()
            .setKey(
                GrantKey.newBuilder()
                    .setSubjectKey(ByteString.copyFrom(new byte[32]))
                    .setStreamType("file")
                    .setReference(UUID.randomUUID().toString()))
            .setParams(
                FileStreamGrant.newBuilder()
                    .setUpload(FileUploadGrant.newBuilder().setCwd("/work").setOperationKey("bad"))
                    .build()
                    .toByteString())
            .build();
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolValidator.validate(
                update(GrantUpdate.newBuilder().setSequence(1).addGrants(invalidOperationKey))));
  }

  @Test
  void rejectsSkillGrantsThatCarryAnyParameter() throws Exception {
    // Field 4 (skill) holding an undeclared field 1: a path must never be smuggled past Studio.
    ByteString params =
        FileStreamGrant.newBuilder()
            .setSkill(
                FileSkillGrant.parseFrom(
                    FileReadGrant.newBuilder().setManagedEntryId("/etc").build().toByteString()))
            .build()
            .toByteString();
    Grant grant = grant("file", UUID.randomUUID().toString(), 0, params);

    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolValidator.validate(
                update(GrantUpdate.newBuilder().setSequence(1).addGrants(grant))));
  }

  @Test
  void rejectsDuplicateKeysAndMalformedGrantIdentity() {
    Grant connection =
        Grant.newBuilder()
            .setKey(GrantKey.newBuilder().setSubjectKey(ByteString.copyFrom(new byte[32])))
            .build();
    Envelope duplicate =
        update(GrantUpdate.newBuilder().setSequence(1).addGrants(connection).addGrants(connection));
    assertThrows(
        ControlProtocolException.class, () -> ControlProtocolValidator.validate(duplicate));

    Grant malformedKey =
        Grant.newBuilder()
            .setKey(GrantKey.newBuilder().setSubjectKey(ByteString.copyFrom(new byte[31])))
            .build();
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolValidator.validate(
                update(GrantUpdate.newBuilder().setSequence(1).addGrants(malformedKey))));
  }

  @Test
  void rejectsEmptyUpdatesAndRevokedKeysThatCannotBeGrants() {
    Envelope empty = update(GrantUpdate.newBuilder().setSequence(1));
    assertThrows(ControlProtocolException.class, () -> ControlProtocolValidator.validate(empty));

    GrantKey badType =
        GrantKey.newBuilder()
            .setSubjectKey(ByteString.copyFrom(new byte[32]))
            .setStreamType("relay")
            .setReference(UUID.randomUUID().toString())
            .build();
    GrantKey badReference =
        GrantKey.newBuilder()
            .setSubjectKey(ByteString.copyFrom(new byte[32]))
            .setStreamType("file")
            .setReference("not-a-uuid")
            .build();
    for (GrantKey key : new GrantKey[] {badType, badReference}) {
      Envelope envelope = update(GrantUpdate.newBuilder().setSequence(2).addRevoked(key));
      assertThrows(
          ControlProtocolException.class, () -> ControlProtocolValidator.validate(envelope));
    }
  }

  @Test
  void rejectsGrantParamsAboveBaseByteBudget() {
    String path = "界".repeat(4000);
    Grant copy =
        grant(
            "file",
            OPERATION_ID,
            0,
            FileStreamGrant.newBuilder()
                .setCopy(
                    FileCopyGrant.newBuilder()
                        .setExecutionId(9106L)
                        .setControlId(9107L)
                        .setReadPath(path)
                        .setWritePath(path))
                .build()
                .toByteString());
    Envelope envelope = update(GrantUpdate.newBuilder().setSequence(3).addGrants(copy));
    assertThrows(ControlProtocolException.class, () -> ControlProtocolValidator.validate(envelope));
  }

  private static Grant grant(String type, String reference, long epoch, ByteString params) {
    Grant.Builder grant =
        Grant.newBuilder()
            .setKey(
                GrantKey.newBuilder()
                    .setSubjectKey(ByteString.copyFrom(new byte[32]))
                    .setStreamType(type)
                    .setReference(reference))
            .setBindingEpoch(epoch);
    if (!params.isEmpty()) {
      grant.setParams(params);
    }
    return grant.build();
  }

  private static Envelope update(GrantUpdate.Builder update) {
    return Envelope.newBuilder()
        .setMessageType(MessageType.GRANT_UPDATE)
        .setEnvironmentId(ENVIRONMENT)
        .setGrantUpdate(update)
        .build();
  }
}
