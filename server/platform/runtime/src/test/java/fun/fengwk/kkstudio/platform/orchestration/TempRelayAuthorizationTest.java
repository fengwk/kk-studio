package fun.fengwk.kkstudio.platform.orchestration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.PlatformTransactionManager;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes.Daemon;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.Placement;
import fun.fengwk.kkstudio.platform.orchestration.TempRelayAuthorization.Publication;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceipt;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceipt.Binding;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceipt.Reference;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceipt.Registration;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceipt.Snapshot;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceiptService;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

class TempRelayAuthorizationTest {
  private static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");
  private static final String CWD = "/workspace";
  private static final String SHA256 = "12".repeat(32);
  private final UUID user = UUID.randomUUID();
  private final UUID space = UUID.randomUUID();
  private final UUID session = UUID.randomUUID();
  private final UUID environment = UUID.randomUUID();
  private final UUID operation = UUID.randomUUID();
  private final Daemon daemon =
      new Daemon(
          environment,
          UUID.randomUUID(),
          UUID.randomUUID(),
          RelayTypes.encodePublicKey(new byte[32]));
  private final SpaceAccess access = mock(SpaceAccess.class);
  private final SpaceRelations relations = mock(SpaceRelations.class);
  private final TempUploadReceiptService receipts = mock(TempUploadReceiptService.class);
  private final TempRelayAuthorization authorization =
      new TempRelayAuthorization(
          access,
          relations,
          receipts,
          Clock.fixed(NOW, ZoneOffset.UTC),
          mock(PlatformTransactionManager.class));

  // Environment use alone never grants a different space's session or another cwd.
  @Test
  void rejectsSendsOutsideAuthorizedPlacement() {
    when(access.canUploadTemp(user, environment, space)).thenReturn(true);
    when(access.visiblePlacement(user, session))
        .thenReturn(Optional.of(new Placement(UUID.randomUUID(), environment, CWD)));
    assertThrows(
        DomainException.class,
        () -> authorization.authorizeUpload(user, space, daemon, CWD, session, null, operation));
    when(access.visiblePlacement(user, session))
        .thenReturn(Optional.of(new Placement(space, environment, "/different")));
    assertThrows(
        DomainException.class,
        () -> authorization.authorizeUpload(user, space, daemon, CWD, session, null, operation));
    assertThrows(
        DomainException.class,
        () ->
            authorization.authorizeUpload(
                user, UUID.randomUUID(), daemon, CWD, null, SHA256, operation));
    verifyNoInteractions(receipts);
  }

  // A reconnect changes the route, not the operation key, and untrusted paths
  // or reports from a different route cannot be turned into receipts.
  @Test
  void registersOnlyVerifiedPublicationForTheGrantedRouteAndOperation() {
    when(access.canUploadTemp(user, environment, space)).thenReturn(true);
    when(access.visiblePlacement(user, session))
        .thenReturn(Optional.of(new Placement(space, environment, CWD)));
    var grant = authorization.authorizeUpload(user, space, daemon, CWD, session, null, operation);
    var reconnected =
        new Daemon(environment, daemon.instanceId(), UUID.randomUUID(), daemon.publicKey());
    assertEquals(
        grant.operationKey(),
        authorization
            .authorizeUpload(user, space, reconnected, CWD, session, null, operation)
            .operationKey());
    assertNotEquals(
        grant.operationKey(),
        authorization
            .authorizeUpload(user, space, daemon, CWD, null, SHA256, operation)
            .operationKey());
    UUID entry = UUID.randomUUID();
    String path = ".kk-studio/temp/" + environment + "/" + entry + "/file.txt";
    Instant expires = NOW.plusSeconds(3600);
    var report =
        new Publication(operation, entry, "file.txt", "text/plain", 19, SHA256, path, expires);
    authorization.trackUpload(grant);
    assertNull(authorization.register(reconnected, report));
    byte[] differentKey = new byte[32];
    differentKey[0] = 1;
    var wrongKey =
        new Daemon(
            environment,
            daemon.instanceId(),
            daemon.generation(),
            RelayTypes.encodePublicKey(differentKey));
    assertThrows(DomainException.class, () -> authorization.register(wrongKey, report));
    assertThrows(
        DomainException.class,
        () ->
            authorization.register(
                daemon,
                new Publication(
                    operation,
                    entry,
                    "file.txt",
                    "text/plain",
                    19,
                    SHA256,
                    "/outside/file.txt",
                    expires)));
    verifyNoInteractions(receipts);
    Registration expected =
        new Registration(
            new Binding(user, space, session, null, environment, CWD),
            entry,
            "file.txt",
            "text/plain",
            19,
            SHA256,
            expires);
    when(receipts.register(expected)).thenReturn(entry);
    when(relations.lockPlacement(space, session))
        .thenReturn(Optional.of(new Placement(space, environment, "/moved")));
    assertThrows(DomainException.class, () -> authorization.register(daemon, report));
    verifyNoInteractions(receipts);
    when(relations.lockPlacement(space, session))
        .thenReturn(Optional.of(new Placement(space, environment, CWD)));
    assertEquals(entry, authorization.register(daemon, report));
    assertNull(authorization.register(daemon, report));
    var registration = ArgumentCaptor.forClass(Registration.class);
    verify(receipts).register(registration.capture());
    assertEquals(expected, registration.getValue());
  }

  @Test
  void resolvesPublicationByCurrentDaemonRouteAndOperationIdWithoutTicketReference() {
    when(access.canUploadTemp(user, environment, space)).thenReturn(true);
    when(access.visiblePlacement(user, session))
        .thenReturn(Optional.of(new Placement(space, environment, CWD)));
    var grant = authorization.authorizeUpload(user, space, daemon, CWD, session, null, operation);
    authorization.trackUpload(grant);
    UUID entry = UUID.randomUUID();
    var report =
        new Publication(
            operation,
            entry,
            "file.txt",
            "text/plain",
            19,
            SHA256,
            ".kk-studio/temp/" + environment + "/" + entry + "/file.txt",
            NOW.plusSeconds(3600));
    var replacement =
        new Daemon(environment, daemon.instanceId(), UUID.randomUUID(), daemon.publicKey());

    assertNull(authorization.register(replacement, report));
    assertNull(
        authorization.register(
            daemon,
            new Publication(
                UUID.randomUUID(),
                entry,
                "file.txt",
                "text/plain",
                19,
                SHA256,
                report.relativePath(),
                report.expiresAt())));
    verifyNoInteractions(receipts);

    when(relations.lockPlacement(space, session))
        .thenReturn(Optional.of(new Placement(space, environment, CWD)));
    when(receipts.register(any(Registration.class))).thenReturn(entry);
    assertEquals(entry, authorization.register(daemon, report));
  }

  @Test
  void delegatesReadUsingTheAuthenticatedActorAndRequestedSpace() {
    UUID receiptId = UUID.randomUUID();
    var reference =
        new Reference(
            receiptId,
            environment,
            CWD,
            ".kk-studio/temp/" + environment + "/" + receiptId + "/a.txt",
            "a.txt",
            "text/plain",
            1,
            SHA256);
    var registration =
        new Registration(
            new Binding(user, space, session, null, environment, CWD),
            receiptId,
            "a.txt",
            "text/plain",
            1,
            SHA256,
            NOW.plusSeconds(60));
    Snapshot snapshot = new Snapshot(new TempUploadReceipt(registration, session), true);
    when(receipts.requireSnapshot(receiptId)).thenReturn(snapshot);
    assertEquals(
        "TEMP_RECEIPT_READ_FORBIDDEN",
        assertThrows(
                DomainException.class,
                () -> authorization.authorizeRead(user, UUID.randomUUID(), receiptId))
            .reason());
    verify(access, never()).canUseEnv(any(), any(), any());

    when(access.canUseEnv(user, environment, space)).thenReturn(false, true);
    assertEquals(
        "TEMP_RECEIPT_READ_FORBIDDEN",
        assertThrows(
                DomainException.class, () -> authorization.authorizeRead(user, space, receiptId))
            .reason());
    when(receipts.activeReference(snapshot)).thenReturn(reference);
    assertEquals(reference, authorization.authorizeRead(user, space, receiptId));

    when(receipts.archiveReference(snapshot, session)).thenReturn(reference);
    assertEquals(reference, authorization.authorizeArchive(user, space, session, receiptId));
    verify(receipts).activeReference(snapshot);
    verify(receipts).archiveReference(snapshot, session);
  }

  @Test
  void hashesCreationBindingInBusinessAuthorization() {
    UUID actor = UUID.fromString("00000000-0000-0000-0000-000000000001");
    UUID targetSpace = UUID.fromString("00000000-0000-0000-0000-000000000002");
    UUID key = UUID.fromString("00000000-0000-0000-0000-000000000003");
    assertEquals(
        "38a0b199f98a1fb6ee0bc08a98e6997cbf6db27c9d6fd499740f0b170def9111",
        TempRelayAuthorization.creationKeyHash(actor, targetSpace, key));
    assertNotEquals(
        TempRelayAuthorization.creationKeyHash(actor, targetSpace, key),
        TempRelayAuthorization.creationKeyHash(targetSpace, actor, key));
  }
}
