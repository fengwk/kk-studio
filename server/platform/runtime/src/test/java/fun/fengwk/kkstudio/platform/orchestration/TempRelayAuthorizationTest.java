package fun.fengwk.kkstudio.platform.orchestration;

import static fun.fengwk.kkstudio.platform.orchestration.OrchestrationTestIds.nextId;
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
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.transaction.PlatformTransactionManager;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes.Daemon;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery.ThreadRoot;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.Placement;
import fun.fengwk.kkstudio.platform.harness.access.ThreadWorkspaces;
import fun.fengwk.kkstudio.platform.harness.access.ThreadWorkspaces.Directory;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.orchestration.TempRelayAuthorization.Publication;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceipt;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceipt.ArchiveSource;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceipt.Binding;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceipt.Reference;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceipt.Registration;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceipt.Snapshot;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceiptService;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

class TempRelayAuthorizationTest {
  private static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");
  private static final String CWD = "/workspace";
  private static final String SHA256 = "12".repeat(32);
  private final Long user = nextId();
  private final Long space = nextId();
  private final Long session = nextId();
  private final Long root = nextId();
  private final Long environment = nextId();
  private final UUID operation = UUID.randomUUID();
  private final UUID deployment = UUID.randomUUID();
  private final Daemon daemon =
      new Daemon(
          environment,
          UUID.randomUUID(),
          UUID.randomUUID(),
          RelayTypes.encodePublicKey(new byte[32]));
  private final SpaceAccess access = mock(SpaceAccess.class);
  private final SpaceRelations relations = mock(SpaceRelations.class);
  private final TempUploadReceiptService receipts = mock(TempUploadReceiptService.class);
  private final HarnessPlacementQuery placements = mock(HarnessPlacementQuery.class);
  private final ThreadWorkspaces workspaces = mock(ThreadWorkspaces.class);

  @SuppressWarnings("unchecked")
  private final ObjectProvider<ThreadWorkspaces> workspacesProvider = mock(ObjectProvider.class);

  private final TempRelayAuthorization authorization =
      new TempRelayAuthorization(
          access,
          relations,
          receipts,
          placements,
          workspacesProvider,
          Clock.fixed(NOW, ZoneOffset.UTC),
          mock(PlatformTransactionManager.class));

  // Environment use alone never grants a different space's session, root or cwd.
  @Test
  void rejectsSendsOutsideAuthorizedPlacement() {
    when(access.canUploadTemp(user, environment, space)).thenReturn(true);
    when(access.visiblePlacement(user, session))
        .thenReturn(Optional.of(new Placement(nextId(), environment, CWD)));
    assertThrows(
        DomainException.class,
        () ->
            authorization.authorizeUpload(
                user, space, daemon, CWD, session, root, null, operation));
    when(access.visiblePlacement(user, session))
        .thenReturn(Optional.of(new Placement(space, environment, "/different")));
    assertThrows(
        DomainException.class,
        () ->
            authorization.authorizeUpload(
                user, space, daemon, CWD, session, root, null, operation));
    assertThrows(
        DomainException.class,
        () ->
            authorization.authorizeUpload(
                user, nextId(), daemon, CWD, null, null, SHA256, operation));
    verifyNoInteractions(receipts);
  }

  @Test
  void distinguishesSameCwdRootsAndInheritsInternalChildrenToTheirPublicRoot() {
    Long otherRoot = nextId();
    Long child = nextId();
    when(access.canUploadTemp(user, environment, space)).thenReturn(true);
    when(access.visiblePlacement(user, session))
        .thenReturn(Optional.of(new Placement(space, environment, CWD)));
    when(workspacesProvider.getIfAvailable()).thenReturn(workspaces);
    stubRoot(root, session, CWD);
    stubRoot(otherRoot, session, CWD);
    when(placements.threadRoots(List.of(child)))
        .thenReturn(List.of(new ThreadRoot(child, root, session, ThreadKind.USER)));
    when(workspaces.find(root))
        .thenReturn(Optional.of(new Directory(session, environment, WorkspaceMode.EXISTING, CWD)));

    var first =
        authorization.authorizeUpload(user, space, daemon, CWD, session, root, null, operation);
    var second =
        authorization.authorizeUpload(
            user, space, daemon, CWD, session, otherRoot, null, operation);
    var inherited =
        authorization.authorizeUpload(user, space, daemon, CWD, session, child, null, operation);

    assertNotEquals(first.operationKey(), second.operationKey());
    assertEquals(first.operationKey(), inherited.operationKey());
    verify(workspaces, never()).find(child);
  }

  // A reconnect changes the route, not the operation key, and untrusted paths
  // or reports from a different route cannot be turned into receipts.
  @Test
  void registersOnlyVerifiedPublicationForTheGrantedRouteAndOperation() {
    stubRoot(root, session, CWD);
    when(access.canUploadTemp(user, environment, space)).thenReturn(true);
    when(access.visiblePlacement(user, session))
        .thenReturn(Optional.of(new Placement(space, environment, CWD)));
    var grant =
        authorization.authorizeUpload(user, space, daemon, CWD, session, root, null, operation);
    var reconnected =
        new Daemon(environment, daemon.instanceId(), UUID.randomUUID(), daemon.publicKey());
    assertEquals(
        grant.operationKey(),
        authorization
            .authorizeUpload(user, space, reconnected, CWD, session, root, null, operation)
            .operationKey());
    assertNotEquals(
        grant.operationKey(),
        authorization
            .authorizeUpload(user, space, daemon, CWD, null, null, SHA256, operation)
            .operationKey());
    when(receipts.reference(any(Registration.class)))
        .thenAnswer(call -> call.getArgument(0, Registration.class).reference(deployment));
    UUID entry = UUID.randomUUID();
    Long receiptId = nextId();
    String path = ".kk-studio/temp/" + deployment + "/" + environment + "/" + entry + "/file.txt";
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
    verify(receipts, never()).register(any());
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
                    path.replace(deployment.toString(), UUID.randomUUID().toString()),
                    expires)));
    verify(receipts, never()).register(any());
    Registration expected =
        new Registration(
            new Binding(user, space, session, root, null, environment, CWD),
            entry,
            "file.txt",
            "text/plain",
            19,
            SHA256,
            expires);
    when(receipts.register(expected)).thenReturn(receiptId);
    when(workspaces.find(root))
        .thenReturn(
            Optional.of(new Directory(session, environment, WorkspaceMode.EXISTING, "/moved")));
    assertThrows(DomainException.class, () -> authorization.register(daemon, report));
    verify(receipts, never()).register(any());
    when(workspaces.find(root))
        .thenReturn(Optional.of(new Directory(session, environment, WorkspaceMode.EXISTING, CWD)));
    when(relations.lockPlacement(space, session))
        .thenReturn(Optional.of(new Placement(space, environment, CWD)));
    assertEquals(receiptId, authorization.register(daemon, report));
    assertNull(authorization.register(daemon, report));
    var registration = ArgumentCaptor.forClass(Registration.class);
    verify(receipts).register(registration.capture());
    assertEquals(expected, registration.getValue());
  }

  @Test
  void resolvesPublicationByCurrentDaemonRouteAndOperationIdWithoutTicketReference() {
    stubRoot(root, session, CWD);
    when(access.canUploadTemp(user, environment, space)).thenReturn(true);
    when(access.visiblePlacement(user, session))
        .thenReturn(Optional.of(new Placement(space, environment, CWD)));
    var grant =
        authorization.authorizeUpload(user, space, daemon, CWD, session, root, null, operation);
    authorization.trackUpload(grant);
    when(receipts.reference(any(Registration.class)))
        .thenAnswer(call -> call.getArgument(0, Registration.class).reference(deployment));
    UUID entry = UUID.randomUUID();
    Long receiptId = nextId();
    var report =
        new Publication(
            operation,
            entry,
            "file.txt",
            "text/plain",
            19,
            SHA256,
            ".kk-studio/temp/" + deployment + "/" + environment + "/" + entry + "/file.txt",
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
    when(receipts.register(any(Registration.class))).thenReturn(receiptId);
    assertEquals(receiptId, authorization.register(daemon, report));
  }

  @Test
  void keepsReadAndArchiveScopeSeparateFromUploaderIdentity() {
    Long receiptId = nextId();
    UUID managedEntryId = UUID.randomUUID();
    var reference =
        new Reference(managedEntryId, environment, CWD, "path", "a.txt", "text/plain", 1, SHA256);
    var registration =
        new Registration(
            new Binding(user, space, session, root, null, environment, CWD),
            managedEntryId,
            "a.txt",
            "text/plain",
            1,
            SHA256,
            NOW.plusSeconds(60));
    Snapshot snapshot =
        new Snapshot(new TempUploadReceipt(receiptId, registration, session, root), true);
    when(receipts.requireSnapshot(receiptId)).thenReturn(snapshot);
    assertEquals(
        "TEMP_RECEIPT_READ_FORBIDDEN",
        assertThrows(
                DomainException.class, () -> authorization.authorizeRead(user, nextId(), receiptId))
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

    var source = new ArchiveSource(reference, root);
    when(receipts.archiveSource(snapshot, session)).thenReturn(source);
    assertEquals(source, authorization.authorizeArchive(user, space, session, receiptId));
    verify(receipts).activeReference(snapshot);
    verify(receipts).archiveSource(snapshot, session);
  }

  @Test
  void hashesCreationBindingInBusinessAuthorization() {
    Long actor = 1L;
    Long targetSpace = 2L;
    UUID key = UUID.fromString("00000000-0000-0000-0000-000000000003");
    assertEquals(
        "67a0062bcb8855310151800fa441f65b37ec7719185643a6e4cb3e90223afd5f",
        TempRelayAuthorization.creationKeyHash(actor, targetSpace, key));
    assertNotEquals(
        TempRelayAuthorization.creationKeyHash(actor, targetSpace, key),
        TempRelayAuthorization.creationKeyHash(targetSpace, actor, key));
  }

  private void stubRoot(Long threadId, Long sessionId, String cwd) {
    when(workspacesProvider.getIfAvailable()).thenReturn(workspaces);
    when(placements.threadRoots(List.of(threadId)))
        .thenReturn(List.of(new ThreadRoot(threadId, threadId, sessionId, ThreadKind.USER)));
    when(workspaces.find(threadId))
        .thenReturn(
            Optional.of(new Directory(sessionId, environment, WorkspaceMode.EXISTING, cwd)));
  }
}
