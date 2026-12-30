package fun.fengwk.kkstudio.platform.orchestration.relay;

import static fun.fengwk.kkstudio.platform.orchestration.OrchestrationTestIds.nextId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.protobuf.ByteString;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessResourceException;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.cluster.NodeRpc;
import fun.fengwk.kkstudio.platform.daemon.protocol.FileStreamGrant;
import fun.fengwk.kkstudio.platform.daemon.protocol.Grant;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes.BrowserSource;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes.Daemon;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonGrantRegistry;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentOwnerRoutes;
import fun.fengwk.kkstudio.platform.orchestration.BrowserGrants;
import fun.fengwk.kkstudio.platform.orchestration.RelayGrants;
import fun.fengwk.kkstudio.platform.orchestration.TempRelayAuthorization;
import fun.fengwk.kkstudio.platform.settings.SystemSettings;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsSnapshot;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsTestFixture;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceipt.Reference;

import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Stream;

class FileGrantsTest {
  @Test
  void routesIssueToRemoteOwnerWithoutStoringCallerNodeMetadata() throws Exception {
    Long user = nextId();
    UUID loginSession = UUID.randomUUID();
    UUID holder = UUID.randomUUID();
    Long space = nextId();
    Long environment = nextId();
    Long receipt = nextId();
    UUID operation = UUID.randomUUID();
    UUID remoteNode = UUID.randomUUID();
    String publicKey = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
    var expected =
        new FileGrants.Result(environment, UUID.randomUUID().toString(), "daemon-key", null);
    var routes = mock(RelayGrants.class);
    var clusterNodes = mock(EnvironmentOwnerRoutes.class);
    var rpc = mock(NodeRpc.class);
    var authorization = mock(TempRelayAuthorization.class);
    when(authorization.authorizeRead(user, space, receipt))
        .thenReturn(
            new Reference(
                UUID.randomUUID(),
                environment,
                "/work",
                "entry",
                "f",
                "text/plain",
                1,
                "00".repeat(32)));
    when(clusterNodes.route(new EnvironmentId(environment)))
        .thenReturn(Optional.of(ClusterOwnerRoute.remote(remoteNode)));
    when(rpc.call(eq(remoteNode), any(), any(), eq(Duration.ofSeconds(15)))).thenReturn(expected);
    var server = mock(EnvironmentDaemonServer.class);
    var provider = mock(ObjectProvider.class);
    var grants =
        new FileGrants(
            routes,
            clusterNodes,
            rpc,
            authorization,
            new BrowserGrants(mock(StudioAccountService.class), provider),
            server,
            mock(SystemSettingsSnapshot.class),
            mock(NotificationBus.class),
            mock(ScheduledExecutorService.class));

    var result =
        grants.issue(
            new BrowserSource(user, holder),
            loginSession,
            space,
            null,
            publicKey,
            new FileGrants.Request(null, operation, null, null, null, null, receipt));

    assertEquals(expected, result);
    DomainException denied =
        assertThrows(
            DomainException.class,
            () ->
                grants.issue(
                    new BrowserSource(user, holder),
                    null,
                    space,
                    null,
                    publicKey,
                    new FileGrants.Request(null, operation, null, null, null, null, receipt)));
    assertEquals("TEMP_RELAY_DENIED", denied.reason());
    ArgumentCaptor<FileGrants.IssueRequest> request =
        ArgumentCaptor.forClass(FileGrants.IssueRequest.class);
    verify(rpc).call(eq(remoteNode), any(), request.capture(), eq(Duration.ofSeconds(15)));
    assertEquals(user, request.getValue().userId());
    assertEquals(loginSession, request.getValue().loginSessionId());
    assertEquals(holder, request.getValue().holderId());
    assertEquals(operation, request.getValue().request().operationId());
    verify(provider, never()).getObject();
    verify(server, never()).grantRegistry();
    var absent =
        new FileGrants.HolderRequest(
            environment, expected.daemonInstanceId(), user, loginSession, holder);
    when(rpc.call(eq(remoteNode), any(), eq(absent), eq(Duration.ofSeconds(15)))).thenReturn(true);
    grants.holderDisconnected(new BrowserSource(user, holder), loginSession);
    verify(rpc).call(eq(remoteNode), any(), eq(absent), eq(Duration.ofSeconds(15)));
  }

  @Test
  void rechecksFileAuthorizationOnChatSpaceAndArchiveHints() {
    Long user = nextId();
    UUID loginSession = UUID.randomUUID();
    UUID holder = UUID.randomUUID();
    Long space = nextId();
    Long environment = nextId();
    Long receiptId = nextId();
    UUID operation = UUID.randomUUID();
    UUID managedEntry = UUID.randomUUID();
    byte[] browserKey = new byte[32];
    String publicKey = Base64.getUrlEncoder().withoutPadding().encodeToString(browserKey);
    Daemon target =
        new Daemon(
            environment,
            UUID.randomUUID(),
            UUID.randomUUID(),
            RelayTypes.encodePublicKey(new byte[32]));
    RelayGrants routes = mock(RelayGrants.class);
    when(routes.requireReadyDaemon(environment)).thenReturn(target);
    EnvironmentOwnerRoutes clusterNodes = mock(EnvironmentOwnerRoutes.class);
    when(clusterNodes.route(new EnvironmentId(environment)))
        .thenReturn(Optional.of(ClusterOwnerRoute.local(UUID.randomUUID())));
    NodeRpc rpc = mock(NodeRpc.class);
    TempRelayAuthorization authorization = mock(TempRelayAuthorization.class);
    Reference reference =
        new Reference(
            managedEntry,
            environment,
            "/workspace",
            "entry",
            "file.txt",
            "text/plain",
            1,
            "00".repeat(32));
    when(authorization.authorizeRead(user, space, receiptId)).thenReturn(reference);
    var provider = mock(ObjectProvider.class);
    EnvironmentDaemonServer server = mock(EnvironmentDaemonServer.class);
    DaemonGrantRegistry registry = mock(DaemonGrantRegistry.class);
    when(provider.getObject()).thenReturn(server);

    when(server.grantRegistry()).thenReturn(registry);
    when(registry.upsert(any(EnvironmentId.class), any(String.class), any(), any()))
        .thenReturn(CompletableFuture.completedFuture(null));
    Queue<Runnable> pending = new ArrayDeque<>();
    var chatAccess = new AtomicReference<Consumer<String>>();
    var environmentArchived = new AtomicReference<Consumer<String>>();
    NotificationBus notifications = mock(NotificationBus.class);
    SystemSettingsSnapshot settings = mock(SystemSettingsSnapshot.class);
    when(settings.get()).thenReturn(SystemSettingsTestFixture.DEFAULT);
    doAnswer(
            invocation -> {
              String topic = invocation.getArgument(0);
              Consumer<String> listener = invocation.getArgument(1);
              if (topic.equals("chat_space_access")) {
                chatAccess.set(listener);
              } else if (topic.equals("environment_deleted")) {
                environmentArchived.set(listener);
              }
              return null;
            })
        .when(notifications)
        .subscribe(any(String.class), any(), any());
    StudioAccountService accounts = mock(StudioAccountService.class);
    when(accounts.activeLoginSessionIds(user)).thenReturn(Set.of(loginSession));
    var grants =
        new FileGrants(
            routes,
            clusterNodes,
            rpc,
            authorization,
            new BrowserGrants(accounts, provider),
            server,
            settings,
            notifications,
            manualWorker(pending));

    grants.issue(
        new BrowserSource(user, holder),
        loginSession,
        space,
        null,
        publicKey,
        new FileGrants.Request(null, operation, null, null, null, null, receiptId));
    when(authorization.authorizeRead(user, space, receiptId))
        .thenThrow(DomainException.forbidden("TEMP_RELAY_DENIED", "authorization revoked"));
    when(registry.revoke(any(), any(), any())).thenReturn(CompletableFuture.completedFuture(null));
    chatAccess.get().accept(space + ":member:" + user);
    pending.remove().run();
    environmentArchived.get().accept(environment.toString());
    pending.remove().run();

    verify(registry, times(2))
        .revoke(eq(new EnvironmentId(environment)), eq(target.instanceId().toString()), any());
  }

  @Test
  void blockedFileCheckCoalescesHintsAndCloseCancelsQueuedWork() throws Exception {
    var worker = new ScheduledThreadPoolExecutor(1);
    var f = files(worker, null);
    var started = new CountDownLatch(1);
    var stopped = new CountDownLatch(1);
    try {
      f.grants.issue(f.source, f.login, f.space, null, f.target.publicKey(), f.read);
      when(f.authorization.authorizeRead(f.source.userId(), f.space, f.read.receiptId()))
          .thenAnswer(
              call -> {
                started.countDown();
                try {
                  new CountDownLatch(1).await(5, TimeUnit.SECONDS);
                  throw new AssertionError("worker was not interrupted on shutdown");
                } catch (InterruptedException closed) {
                  stopped.countDown();
                  throw new IllegalStateException(closed);
                }
              });
      var hint = ArgumentCaptor.<Runnable>captor();
      verify(f.bus).subscribe(eq("chat_space_access"), any(), hint.capture());
      CompletableFuture.runAsync(hint.getValue()).get(2, TimeUnit.SECONDS);
      assertTrue(started.await(2, TimeUnit.SECONDS));
      for (int i = 0; i < 20; i++) {
        hint.getValue().run();
      }
      assertEquals(2, worker.getQueue().size()); // one periodic task and one queued hint
      f.grants.close();
      hint.getValue().run();
      assertTrue(stopped.await(2, TimeUnit.SECONDS));
      assertTrue(worker.awaitTermination(2, TimeUnit.SECONDS));
      verify(f.authorization, times(3))
          .authorizeRead(f.source.userId(), f.space, f.read.receiptId());
      verify(f.registry, never()).revoke(any(), any(), any());
    } finally {
      f.grants.close();
    }
  }

  @Test
  void periodicCheckRevokesAnActiveFileWithoutAnAccessNotification() {
    var f = files();
    f.grants.issue(f.source, f.login, f.space, null, f.target.publicKey(), f.read);
    when(f.authorization.authorizeRead(f.source.userId(), f.space, f.read.receiptId()))
        .thenThrow(DomainException.forbidden("TEMP_RECEIPT_READ_FORBIDDEN", "access revoked"));
    when(f.registry.revoke(any(), any(), any()))
        .thenReturn(CompletableFuture.completedFuture(null));

    f.grants.reconcileFileGrants();

    verify(f.registry).setHolderPresent(any(), eq(false));
    verify(f.registry)
        .revoke(
            eq(new EnvironmentId(f.target.environmentId())),
            eq(f.target.instanceId().toString()),
            any());
  }

  @Test
  void issuesAcknowledgedReadGrantForTheAuthorizedReceiptAndOperation() throws Exception {
    Long user = nextId();
    UUID loginSession = UUID.randomUUID();
    UUID holder = UUID.randomUUID();
    Long space = nextId();
    Long environment = nextId();
    Long receiptId = nextId();
    UUID managedEntry = UUID.randomUUID();
    UUID operation = UUID.randomUUID();
    byte[] browserKey = new byte[32];
    String publicKey = Base64.getUrlEncoder().withoutPadding().encodeToString(browserKey);
    Daemon target =
        new Daemon(
            environment,
            UUID.randomUUID(),
            UUID.randomUUID(),
            RelayTypes.encodePublicKey(new byte[32]));

    RelayGrants routes = mock(RelayGrants.class);
    when(routes.requireReadyDaemon(environment)).thenReturn(target);
    EnvironmentOwnerRoutes clusterNodes = mock(EnvironmentOwnerRoutes.class);
    when(clusterNodes.route(new EnvironmentId(environment)))
        .thenReturn(Optional.of(ClusterOwnerRoute.local(UUID.randomUUID())));
    NodeRpc rpc = mock(NodeRpc.class);
    TempRelayAuthorization authorization = mock(TempRelayAuthorization.class);
    when(authorization.authorizeRead(user, space, receiptId))
        .thenReturn(
            new Reference(
                managedEntry,
                environment,
                "/workspace",
                "entry",
                "file.txt",
                "text/plain",
                1,
                "00".repeat(32)));
    ObjectProvider<EnvironmentDaemonServer> provider = mock(ObjectProvider.class);
    EnvironmentDaemonServer server = mock(EnvironmentDaemonServer.class);
    DaemonGrantRegistry registry = mock(DaemonGrantRegistry.class);
    when(provider.getObject()).thenReturn(server);
    when(server.grantRegistry()).thenReturn(registry);
    when(registry.upsert(
            eq(new EnvironmentId(environment)), eq(target.instanceId().toString()), any(), any()))
        .thenReturn(CompletableFuture.completedFuture(null));
    SystemSettingsSnapshot snapshot = mock(SystemSettingsSnapshot.class);
    SystemSettings settings = mock(SystemSettings.class);
    when(snapshot.get()).thenReturn(settings);
    when(settings.mux()).thenReturn(new SystemSettings.Mux(List.of(), 0));

    StudioAccountService accounts = mock(StudioAccountService.class);
    when(accounts.activeLoginSessionIds(user)).thenReturn(Set.of(loginSession));
    FileGrants grants =
        new FileGrants(
            routes,
            clusterNodes,
            rpc,
            authorization,
            new BrowserGrants(accounts, provider),
            server,
            snapshot,
            mock(NotificationBus.class),
            mock(ScheduledExecutorService.class));
    var result =
        grants.issue(
            new BrowserSource(user, holder),
            loginSession,
            space,
            null,
            publicKey,
            new FileGrants.Request(null, operation, null, null, null, null, receiptId));

    assertEquals(environment, result.environmentId());
    assertEquals(target.instanceId().toString(), result.daemonInstanceId());
    assertEquals(target.publicKey(), result.daemonPublicKey());
    assertNull(result.p2p());
    var grantCaptor = ArgumentCaptor.forClass(Grant.class);
    var ownerCaptor = ArgumentCaptor.forClass(DaemonGrantRegistry.Owner.class);
    verify(registry)
        .upsert(
            eq(new EnvironmentId(environment)),
            eq(target.instanceId().toString()),
            ownerCaptor.capture(),
            grantCaptor.capture());
    assertEquals(user, ownerCaptor.getValue().userId());
    assertEquals(loginSession, ownerCaptor.getValue().loginSessionId());
    assertNotEquals(holder, ownerCaptor.getValue().holderId());
    Grant grant = grantCaptor.getValue();
    assertEquals("file", grant.getKey().getStreamType());
    assertEquals(operation.toString(), grant.getKey().getReference());
    assertEquals(ByteString.copyFrom(browserKey), grant.getKey().getSubjectKey());
    assertEquals(
        managedEntry.toString(),
        FileStreamGrant.parseFrom(grant.getParams()).getRead().getManagedEntryId());

    // Renewal loses its login between the preflight read and the ACK.
    when(accounts.activeLoginSessionIds(user)).thenReturn(Set.of(loginSession), Set.of());
    var env = new EnvironmentId(environment);
    String instance = target.instanceId().toString();
    when(registry.entries())
        .thenReturn(
            List.of(new DaemonGrantRegistry.Entry(env, instance, ownerCaptor.getValue(), grant)));
    when(registry.revoke(eq(env), eq(instance), any()))
        .thenReturn(CompletableFuture.completedFuture(null));
    var denied =
        assertThrows(
            DomainException.class,
            () ->
                grants.issue(
                    new BrowserSource(user, holder),
                    loginSession,
                    space,
                    null,
                    publicKey,
                    new FileGrants.Request(null, operation, null, null, null, null, receiptId)));
    assertEquals("TEMP_RELAY_DENIED", denied.reason());
    verify(registry, times(2)).upsert(eq(env), eq(instance), any(), any());
    verify(registry).setHoldersPresent(Map.of(ownerCaptor.getValue(), false));
    verify(registry).revoke(eq(env), eq(instance), any());
  }

  private record Files(
      FileGrants grants,
      BrowserSource source,
      UUID login,
      Long space,
      Daemon target,
      FileGrants.Request upload,
      FileGrants.Request read,
      TempRelayAuthorization authorization,
      DaemonGrantRegistry registry,
      NotificationBus bus,
      Queue<Runnable> pending) {}

  private static ScheduledExecutorService manualWorker(Queue<Runnable> pending) {
    var worker = mock(ScheduledExecutorService.class);
    doAnswer(
            call -> {
              pending.add(call.getArgument(0));
              return null;
            })
        .when(worker)
        .execute(any(Runnable.class));
    return worker;
  }

  private Files files() {
    Queue<Runnable> pending = new ArrayDeque<>();
    return files(manualWorker(pending), pending);
  }

  private Files files(ScheduledExecutorService worker, Queue<Runnable> pending) {
    Long user = nextId();
    UUID login = UUID.randomUUID();
    Long space = nextId();
    Long environment = nextId();
    var source = new BrowserSource(user, UUID.randomUUID());
    var target =
        new Daemon(
            environment,
            UUID.randomUUID(),
            UUID.randomUUID(),
            RelayTypes.encodePublicKey(new byte[32]));
    var routes = mock(RelayGrants.class);
    when(routes.requireReadyDaemon(environment)).thenReturn(target);
    var nodes = mock(EnvironmentOwnerRoutes.class);
    when(nodes.route(new EnvironmentId(environment)))
        .thenReturn(Optional.of(ClusterOwnerRoute.local(UUID.randomUUID())));
    var authorization = mock(TempRelayAuthorization.class);
    var upload =
        new FileGrants.Request(
            environment, UUID.randomUUID(), "/work", nextId(), nextId(), null, null);
    var read = new FileGrants.Request(null, UUID.randomUUID(), null, null, null, null, nextId());
    var grant = mock(TempRelayAuthorization.UploadGrant.class);
    when(grant.cwd()).thenReturn(upload.cwd());
    when(grant.operationKey()).thenReturn(upload.operationId().toString());
    when(authorization.authorizeUpload(
            user,
            space,
            target,
            upload.cwd(),
            upload.sessionId(),
            upload.threadId(),
            null,
            upload.operationId()))
        .thenReturn(grant);
    var receipt = mock(Reference.class);
    when(receipt.environmentId()).thenReturn(environment);
    when(receipt.managedEntryId()).thenReturn(UUID.randomUUID());
    when(authorization.authorizeRead(user, space, read.receiptId())).thenReturn(receipt);
    var accounts = mock(StudioAccountService.class);
    when(accounts.activeLoginSessionIds(user)).thenReturn(Set.of(login));
    ObjectProvider<EnvironmentDaemonServer> provider = mock(ObjectProvider.class);
    var server = mock(EnvironmentDaemonServer.class);
    var registry = mock(DaemonGrantRegistry.class);
    when(provider.getObject()).thenReturn(server);

    doAnswer(
            invocation -> {
              Consumer<EnvironmentDaemonServer> callback = invocation.getArgument(0);
              callback.accept(server);
              return null;
            })
        .when(provider)
        .ifAvailable(any());
    when(server.grantRegistry()).thenReturn(registry);
    when(registry.upsert(any(), any(), any(), any()))
        .thenReturn(CompletableFuture.completedFuture(null));
    var snapshot = mock(SystemSettingsSnapshot.class);
    when(snapshot.get()).thenReturn(SystemSettingsTestFixture.DEFAULT);
    var bus = mock(NotificationBus.class);
    var grants =
        spy(
            new FileGrants(
                routes,
                nodes,
                mock(NodeRpc.class),
                authorization,
                new BrowserGrants(accounts, provider),
                server,
                snapshot,
                bus,
                worker));
    return new Files(
        grants, source, login, space, target, upload, read, authorization, registry, bus, pending);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void rejectsAccessLostBeforeFirstAck(boolean upload) {
    var f = files();
    var request = upload ? f.upload : f.read;
    var denied =
        DomainException.forbidden(
            upload ? "TEMP_RELAY_DENIED" : "TEMP_RECEIPT_READ_FORBIDDEN",
            "Access lost during upsert");
    var committed = new AtomicReference<DaemonGrantRegistry.Entry>();
    var removed = new AtomicReference<DaemonGrantRegistry.Entry>();
    var hint = ArgumentCaptor.<Consumer<String>>captor();
    verify(f.bus)
        .subscribe(eq(upload ? "chat_space_access" : "environment_deleted"), hint.capture(), any());
    when(f.registry.revoke(any(), any(), any()))
        .thenAnswer(
            call -> {
              Predicate<DaemonGrantRegistry.Entry> matches = call.getArgument(2);
              var entry = committed.get();
              if (entry != null && matches.test(entry)) {
                removed.set(entry);
              }
              return CompletableFuture.completedFuture(null);
            });
    when(f.registry.upsert(any(), any(), any(), any()))
        .thenAnswer(
            call -> {
              if (upload) {
                when(f.authorization.authorizeUpload(
                        f.source.userId(),
                        f.space,
                        f.target,
                        request.cwd(),
                        request.sessionId(),
                        request.threadId(),
                        null,
                        request.operationId()))
                    .thenThrow(denied);
              } else {
                when(f.authorization.authorizeRead(f.source.userId(), f.space, request.receiptId()))
                    .thenThrow(denied);
              }
              // The only notification arrives before the pending grant is visible to revoke.
              hint.getValue().accept(f.target.environmentId().toString());
              f.pending.remove().run();
              assertNull(removed.get());
              committed.set(
                  new DaemonGrantRegistry.Entry(
                      call.getArgument(0),
                      call.getArgument(1),
                      call.getArgument(2),
                      call.getArgument(3)));
              return CompletableFuture.completedFuture(null);
            });
    assertSame(
        denied,
        assertThrows(
            DomainException.class,
            () ->
                f.grants.issue(
                    f.source,
                    f.login,
                    f.space,
                    request.environmentId(),
                    f.target.publicKey(),
                    request)));
    var entry = committed.get();
    assertSame(entry, removed.get());
    verify(f.registry, times(2)).setHolderPresent(entry.owner(), false);
    verify(f.authorization, never()).trackUpload(any());
    var filter = ArgumentCaptor.<Predicate<DaemonGrantRegistry.Entry>>captor();
    verify(f.registry, times(2))
        .revoke(eq(entry.environmentId()), eq(entry.daemonInstanceId()), filter.capture());
    var matches = filter.getValue();
    assertTrue(matches.test(entry));
    var replacement = new DaemonGrantRegistry.Owner(f.source.userId(), f.login, UUID.randomUUID());
    assertFalse(
        matches.test(
            new DaemonGrantRegistry.Entry(
                entry.environmentId(), entry.daemonInstanceId(), replacement, entry.grant())));
    var other =
        entry.grant().toBuilder()
            .setKey(entry.grant().getKey().toBuilder().setReference(UUID.randomUUID().toString()))
            .build();
    assertFalse(
        matches.test(
            new DaemonGrantRegistry.Entry(
                entry.environmentId(), entry.daemonInstanceId(), entry.owner(), other)));
  }

  @Test
  void accessLossStopsRenewalEvenWhenRevocationCannotBeQueued() {
    var f = files();
    f.grants.issue(f.source, f.login, f.space, null, f.target.publicKey(), f.read);
    var owner = ArgumentCaptor.forClass(DaemonGrantRegistry.Owner.class);
    verify(f.registry).upsert(any(), any(), owner.capture(), any());
    when(f.authorization.authorizeRead(f.source.userId(), f.space, f.read.receiptId()))
        .thenThrow(DomainException.forbidden("TEMP_RELAY_DENIED", "Access revoked"));
    when(f.registry.revoke(any(), any(), any()))
        .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("Queue full")));
    var hint = ArgumentCaptor.<Consumer<String>>captor();
    verify(f.bus).subscribe(eq("chat_space_access"), hint.capture(), any());
    hint.getValue().accept(f.space + ":member:" + f.source.userId());
    f.pending.remove().run();
    verify(f.registry).revoke(any(), any(), any());
    verify(f.registry).setHolderPresent(owner.getValue(), false);
  }

  @Test
  void preservesPostAckFailureWhenTheRevocationRouteDisappears() {
    var f = files();
    var cause = new IllegalStateException("Receipt store unavailable");
    var failure =
        DomainException.unavailable("TEMP_RECEIPT_UNAVAILABLE", "Receipt unavailable", cause);
    when(f.registry.upsert(any(), any(), any(), any()))
        .thenAnswer(
            call -> {
              when(f.authorization.authorizeRead(f.source.userId(), f.space, f.read.receiptId()))
                  .thenThrow(failure);
              return CompletableFuture.completedFuture(null);
            });
    when(f.registry.revoke(any(), any(), any())).thenThrow(new IllegalStateException("Route lost"));
    var denied =
        assertThrows(
            DomainException.class,
            () -> f.grants.issue(f.source, f.login, f.space, null, f.target.publicKey(), f.read));
    assertSame(failure, denied);
    assertSame(cause, denied.getCause());
    verify(f.registry).setHolderPresent(any(), eq(false));
    verify(f.registry).revoke(any(), any(), any());
  }

  @Test
  void onlyReissuedFilesStayPresentAndReconnectReplacesTheOldConnection() {
    var f = files();
    var grants = f.grants;
    var source = f.source;
    var user = source.userId();
    var login = f.login;
    var space = f.space;
    var target = f.target;
    var environment = target.environmentId();
    var upload = f.upload;
    var read = f.read;
    var authorization = f.authorization;
    var registry = f.registry;
    var bus = f.bus;
    when(grants.nowNanos()).thenReturn(0L);
    String key = target.publicKey();
    grants.issue(source, login, space, environment, key, upload);
    grants.issue(source, login, space, null, key, read);
    for (long seconds : List.of(60L, 120L)) {
      when(grants.nowNanos()).thenReturn(Duration.ofSeconds(seconds).toNanos());
      grants.issue(source, login, space, null, key, read);
      grants.expireDormantHolders();
    }
    verify(registry, never()).setHolderPresent(any(), eq(false));
    when(grants.nowNanos()).thenReturn(Duration.ofSeconds(125).toNanos());
    grants.expireDormantHolders();
    var owners = ArgumentCaptor.forClass(DaemonGrantRegistry.Owner.class);
    var streams = ArgumentCaptor.forClass(Grant.class);
    verify(registry, times(4)).upsert(any(), any(), owners.capture(), streams.capture());
    var completed = owners.getAllValues().getFirst();
    var active = owners.getValue();
    verify(registry).setHolderPresent(completed, false);
    assertNotEquals(completed, active);
    assertEquals(List.of(completed, active, active, active), owners.getAllValues());
    verify(registry, never()).setHolderPresent(active, false);
    verify(authorization, never()).forgetUpload(any(), any());

    var reconnect = new BrowserSource(user, UUID.randomUUID());
    grants.issue(reconnect, login, space, null, key, read);
    verify(registry, times(5)).upsert(any(), any(), owners.capture(), any());
    var replacement = owners.getValue();
    assertNotEquals(active, replacement);
    var revoked = ArgumentCaptor.<Consumer<DaemonGrantRegistry.Entry>>captor();
    verify(registry).addRevocationListener(revoked.capture());
    revoked
        .getValue()
        .accept(
            new DaemonGrantRegistry.Entry(
                new EnvironmentId(environment),
                target.instanceId().toString(),
                active,
                streams.getValue()));
    grants.holderDisconnected(source, login);
    verify(registry, never()).setHolderPresent(replacement, false);
    grants.holderDisconnected(reconnect, login);
    verify(registry).setHolderPresent(replacement, false);
    verify(registry, never()).revoke(any(), any(), any());

    var recheck = ArgumentCaptor.<Runnable>captor();
    verify(bus).subscribe(eq("chat_space_access"), any(), recheck.capture());
    for (long seconds : List.of(724L, 725L)) {
      when(grants.nowNanos()).thenReturn(Duration.ofSeconds(seconds).toNanos());
      grants.expireDormantHolders();
      recheck.getValue().run();
      f.pending.remove().run();
      // Only the first check still sees the dormant upload; cleanup never revokes its receipt.
      verify(authorization, times(3))
          .authorizeUpload(
              user,
              space,
              target,
              upload.cwd(),
              upload.sessionId(),
              upload.threadId(),
              null,
              upload.operationId());
      verify(authorization, never()).forgetUpload(any(), any());
    }
  }

  // 标记离开尚未写入注册表时，续期必须排在其后；否则元数据与注册表的在场状态会相反。
  @Test
  void renewalCannotInterleaveWithMarkingItsHolderAbsent() throws Exception {
    var f = files();
    when(f.grants.nowNanos()).thenReturn(0L);
    String key = f.target.publicKey();
    f.grants.issue(f.source, f.login, f.space, null, key, f.read);
    CountDownLatch marking = new CountDownLatch(1);
    CountDownLatch resume = new CountDownLatch(1);
    CountDownLatch marked = new CountDownLatch(1);
    when(f.registry.upsert(any(), any(), any(), any()))
        .thenAnswer(
            invocation -> {
              assertEquals(0L, marked.getCount(), "renewal overtook an unfinished absence update");
              return CompletableFuture.completedFuture(null);
            });
    doAnswer(
            invocation -> {
              marking.countDown();
              assertTrue(resume.await(5, TimeUnit.SECONDS));
              marked.countDown();
              return null;
            })
        .when(f.registry)
        .setHolderPresent(any(), eq(false));
    when(f.grants.nowNanos()).thenReturn(Duration.ofSeconds(125).toNanos());
    var expiry = new FutureTask<Void>(f.grants::expireDormantHolders, null);
    var renewal =
        new FutureTask<>(() -> f.grants.issue(f.source, f.login, f.space, null, key, f.read));
    var threads = ManagementFactory.getThreadMXBean();
    Thread expiring = Thread.ofPlatform().daemon().start(expiry);
    Thread renewing = Thread.ofPlatform().daemon().unstarted(renewal);
    try {
      assertTrue(marking.await(5, TimeUnit.SECONDS));
      renewing.start();
      long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500);
      boolean contended = false;
      while (!renewal.isDone() && System.nanoTime() < deadline) {
        var info = threads.getThreadInfo(renewing.threadId());
        if (info != null
            && info.getLockOwnerId() == expiring.threadId()
            && info.getThreadState() == Thread.State.WAITING) {
          contended = true;
          break;
        }
        Thread.yield();
      }
      assertTrue(contended, "renewal must wait on the absence updater's lock");
      verify(f.registry, times(1)).upsert(any(), any(), any(), any());
    } finally {
      resume.countDown();
      try {
        expiry.get(5, TimeUnit.SECONDS);
      } finally {
        if (renewing.getState() != Thread.State.NEW) {
          renewal.get(5, TimeUnit.SECONDS);
        }
      }
    }
    verify(f.registry, times(2)).upsert(any(), any(), any(), any());
  }

  @Test
  void issuesStudioUploadWithoutRequiringABrowserLogin() {
    Long user = nextId();
    UUID holder = UUID.randomUUID();
    Long space = nextId();
    Long environment = nextId();
    Long session = nextId();
    Long threadId = nextId();
    UUID operation = UUID.randomUUID();
    Daemon target =
        new Daemon(
            environment,
            UUID.randomUUID(),
            UUID.randomUUID(),
            RelayTypes.encodePublicKey(new byte[32]));
    RelayGrants routes = mock(RelayGrants.class);
    when(routes.requireReadyDaemon(environment)).thenReturn(target);
    EnvironmentOwnerRoutes clusterNodes = mock(EnvironmentOwnerRoutes.class);
    when(clusterNodes.route(new EnvironmentId(environment)))
        .thenReturn(Optional.of(ClusterOwnerRoute.local(UUID.randomUUID())));
    TempRelayAuthorization authorization = mock(TempRelayAuthorization.class);
    var upload = mock(TempRelayAuthorization.UploadGrant.class);
    when(upload.cwd()).thenReturn("/workspace");
    when(upload.operationKey()).thenReturn(operation.toString());
    when(authorization.authorizeUpload(
            user, space, target, "/workspace", session, threadId, null, operation))
        .thenReturn(upload);
    StudioAccountService accounts = mock(StudioAccountService.class);
    ObjectProvider<EnvironmentDaemonServer> provider = mock(ObjectProvider.class);
    EnvironmentDaemonServer server = mock(EnvironmentDaemonServer.class);
    DaemonGrantRegistry registry = mock(DaemonGrantRegistry.class);
    when(provider.getObject()).thenReturn(server);
    when(server.grantRegistry()).thenReturn(registry);
    when(registry.upsert(any(EnvironmentId.class), any(String.class), any(), any()))
        .thenReturn(CompletableFuture.completedFuture(null));
    SystemSettingsSnapshot snapshot = mock(SystemSettingsSnapshot.class);
    when(snapshot.get()).thenReturn(SystemSettingsTestFixture.DEFAULT);
    var grants =
        new FileGrants(
            routes,
            clusterNodes,
            mock(NodeRpc.class),
            authorization,
            new BrowserGrants(accounts, provider),
            server,
            snapshot,
            mock(NotificationBus.class),
            mock(ScheduledExecutorService.class));

    grants.issueSource(
        user,
        holder,
        space,
        Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]),
        new FileGrants.Request(
            environment, operation, "/workspace", session, threadId, null, null));

    verify(authorization).trackUpload(upload);
    ArgumentCaptor<DaemonGrantRegistry.Owner> owner =
        ArgumentCaptor.forClass(DaemonGrantRegistry.Owner.class);
    verify(registry)
        .upsert(
            eq(new EnvironmentId(environment)),
            eq(target.instanceId().toString()),
            owner.capture(),
            any());
    assertEquals(user, owner.getValue().userId());
    assertNull(owner.getValue().loginSessionId());
    assertNotEquals(holder, owner.getValue().holderId());
    verify(accounts, never()).activeLoginSessionIds(user);

    grants.holderDisconnected(new BrowserSource(user, holder), null);
    verify(registry).setHolderPresent(owner.getValue(), false);
  }

  @ParameterizedTest
  @MethodSource("definitiveAccessLosses")
  void definitiveAccessLossImmediatelyRevokesGrant(DomainException loss) {
    var f = files();
    f.grants.issue(f.source, f.login, f.space, null, f.target.publicKey(), f.read);
    var owner = ArgumentCaptor.forClass(DaemonGrantRegistry.Owner.class);
    verify(f.registry).upsert(any(), any(), owner.capture(), any());
    when(f.authorization.authorizeRead(f.source.userId(), f.space, f.read.receiptId()))
        .thenThrow(loss);
    when(f.registry.revoke(any(), any(), any()))
        .thenReturn(CompletableFuture.completedFuture(null));

    f.grants.reconcileFileGrants();

    verify(f.registry).setHolderPresent(owner.getValue(), false);
    verify(f.registry)
        .revoke(
            eq(new EnvironmentId(f.target.environmentId())),
            eq(f.target.instanceId().toString()),
            any());
  }

  private static Stream<DomainException> definitiveAccessLosses() {
    return Stream.of(
        DomainException.forbidden("TEMP_RELAY_DENIED", "Access denied"),
        DomainException.forbidden("TEMP_RECEIPT_READ_FORBIDDEN", "Read denied"),
        DomainException.unauthorized("NOT_AUTHENTICATED", "Login required"),
        DomainException.notFoundReason("TEMP_RECEIPT_EXPIRED", "Receipt expired"),
        DomainException.notFoundReason("RESOURCE_NOT_FOUND", "Resource deleted"),
        DomainException.conflict("SPACE_ARCHIVED", "ChatSpace archived"),
        DomainException.conflict("TEMP_RECEIPT_CONSUMED", "Receipt consumed"),
        DomainException.validation("cwd", "Expected an absolute host directory"),
        DomainException.inUse("environment", "Environment is not READY"));
  }

  @ParameterizedTest
  @MethodSource("transientRecheckFailures")
  void transientInfrastructureFailureStopsRenewalWithoutRevokingOrAffectingSiblingGrant(
      RuntimeException transientFailure) {
    var f = files();
    f.grants.issue(
        f.source, f.login, f.space, f.target.environmentId(), f.target.publicKey(), f.upload);
    f.grants.issue(f.source, f.login, f.space, null, f.target.publicKey(), f.read);
    var owners = ArgumentCaptor.forClass(DaemonGrantRegistry.Owner.class);
    verify(f.registry, times(2)).upsert(any(), any(), owners.capture(), any());
    DaemonGrantRegistry.Owner uploadOwner = owners.getAllValues().get(0);
    DaemonGrantRegistry.Owner readOwner = owners.getAllValues().get(1);
    assertNotEquals(uploadOwner, readOwner);
    when(f.authorization.authorizeUpload(
            f.source.userId(),
            f.space,
            f.target,
            f.upload.cwd(),
            f.upload.sessionId(),
            f.upload.threadId(),
            null,
            f.upload.operationId()))
        .thenThrow(transientFailure);

    f.grants.reconcileFileGrants();

    verify(f.registry, never()).revoke(any(), any(), any());
    verify(f.registry).setHolderPresent(uploadOwner, false);
    verify(f.registry, never()).setHolderPresent(readOwner, false);
  }

  private static Stream<RuntimeException> transientRecheckFailures() {
    return Stream.of(
        new TransientDataAccessResourceException("database pool exhausted"),
        new DataAccessResourceFailureException("connection refused"),
        new IllegalStateException("jdbc datasource unavailable"),
        DomainException.unavailable("DATABASE_UNAVAILABLE", "Database temporarily unavailable"),
        DomainException.upstream("storage", "Upstream temporarily unavailable"));
  }

  @Test
  void studioSourceGrantsWithSameHolderIsolateOwnerPresencePerOperation() {
    var f = files();
    UUID sharedHolder = UUID.randomUUID();
    UUID op1 = UUID.randomUUID();
    UUID op2 = UUID.randomUUID();
    var req1 =
        new FileGrants.Request(
            f.target.environmentId(),
            op1,
            "/work",
            f.upload.sessionId(),
            f.upload.threadId(),
            null,
            null);
    var req2 =
        new FileGrants.Request(
            f.target.environmentId(),
            op2,
            "/work",
            f.upload.sessionId(),
            f.upload.threadId(),
            null,
            null);
    var grant1 = mock(TempRelayAuthorization.UploadGrant.class);
    when(grant1.cwd()).thenReturn("/work");
    when(grant1.operationKey()).thenReturn(op1.toString());
    var grant2 = mock(TempRelayAuthorization.UploadGrant.class);
    when(grant2.cwd()).thenReturn("/work");
    when(grant2.operationKey()).thenReturn(op2.toString());
    when(f.authorization.authorizeUpload(
            f.source.userId(),
            f.space,
            f.target,
            "/work",
            f.upload.sessionId(),
            f.upload.threadId(),
            null,
            op1))
        .thenReturn(grant1);
    when(f.authorization.authorizeUpload(
            f.source.userId(),
            f.space,
            f.target,
            "/work",
            f.upload.sessionId(),
            f.upload.threadId(),
            null,
            op2))
        .thenReturn(grant2);

    f.grants.issueSource(f.source.userId(), sharedHolder, f.space, f.target.publicKey(), req1);
    f.grants.issueSource(f.source.userId(), sharedHolder, f.space, f.target.publicKey(), req2);
    var owners = ArgumentCaptor.forClass(DaemonGrantRegistry.Owner.class);
    verify(f.registry, times(2)).upsert(any(), any(), owners.capture(), any());
    DaemonGrantRegistry.Owner firstOwner = owners.getAllValues().get(0);
    DaemonGrantRegistry.Owner secondOwner = owners.getAllValues().get(1);
    assertNotEquals(firstOwner, secondOwner);

    when(f.authorization.authorizeUpload(
            f.source.userId(),
            f.space,
            f.target,
            "/work",
            f.upload.sessionId(),
            f.upload.threadId(),
            null,
            op1))
        .thenThrow(new TransientDataAccessResourceException("transient db error"));

    f.grants.reconcileFileGrants();

    verify(f.registry, never()).revoke(any(), any(), any());
    verify(f.registry).setHolderPresent(firstOwner, false);
    verify(f.registry, never()).setHolderPresent(secondOwner, false);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void staleRecheckFailureDoesNotOverwriteConcurrentReissuance(boolean definitiveLoss)
      throws Exception {
    var f = files();
    f.grants.issue(f.source, f.login, f.space, null, f.target.publicKey(), f.read);
    var recheckStarted = new CountDownLatch(1);
    var releaseStaleCheck = new CountDownLatch(1);
    var receipt = mock(Reference.class);
    when(receipt.environmentId()).thenReturn(f.target.environmentId());
    when(receipt.managedEntryId()).thenReturn(UUID.randomUUID());
    AtomicInteger calls = new AtomicInteger();
    when(f.authorization.authorizeRead(f.source.userId(), f.space, f.read.receiptId()))
        .thenAnswer(
            call -> {
              if (calls.incrementAndGet() == 1) {
                recheckStarted.countDown();
                assertTrue(releaseStaleCheck.await(5, TimeUnit.SECONDS));
                throw definitiveLoss
                    ? DomainException.forbidden("TEMP_RECEIPT_READ_FORBIDDEN", "stale denial")
                    : new TransientDataAccessResourceException("stale transient db error");
              }
              return receipt;
            });

    Thread staleRecheck = Thread.ofPlatform().daemon().start(f.grants::reconcileFileGrants);
    try {
      assertTrue(recheckStarted.await(5, TimeUnit.SECONDS));
      f.grants.issue(f.source, f.login, f.space, null, f.target.publicKey(), f.read);
    } finally {
      releaseStaleCheck.countDown();
    }
    staleRecheck.join(5_000);
    assertFalse(staleRecheck.isAlive());

    verify(f.registry, never()).setHolderPresent(any(), eq(false));
    verify(f.registry, never()).revoke(any(), any(), any());
  }

  @Test
  void postAckLoginVerificationDbFailureRevokesInstalledGrantAndDoesNotDeliver() {
    Long user = nextId();
    UUID login = UUID.randomUUID();
    Long space = nextId();
    Long environment = nextId();
    var source = new BrowserSource(user, UUID.randomUUID());
    var target =
        new Daemon(
            environment,
            UUID.randomUUID(),
            UUID.randomUUID(),
            RelayTypes.encodePublicKey(new byte[32]));
    var routes = mock(RelayGrants.class);
    when(routes.requireReadyDaemon(environment)).thenReturn(target);
    var nodes = mock(EnvironmentOwnerRoutes.class);
    when(nodes.route(new EnvironmentId(environment)))
        .thenReturn(Optional.of(ClusterOwnerRoute.local(UUID.randomUUID())));
    var authorization = mock(TempRelayAuthorization.class);
    var read = new FileGrants.Request(null, UUID.randomUUID(), null, null, null, null, nextId());
    var receipt = mock(Reference.class);
    when(receipt.environmentId()).thenReturn(environment);
    when(receipt.managedEntryId()).thenReturn(UUID.randomUUID());
    when(authorization.authorizeRead(user, space, read.receiptId())).thenReturn(receipt);
    var accounts = mock(StudioAccountService.class);
    var dbFailure = new TransientDataAccessResourceException("login db unavailable");
    when(accounts.activeLoginSessionIds(user)).thenReturn(Set.of(login)).thenThrow(dbFailure);
    ObjectProvider<EnvironmentDaemonServer> provider = mock(ObjectProvider.class);
    var server = mock(EnvironmentDaemonServer.class);
    var registry = mock(DaemonGrantRegistry.class);
    when(provider.getObject()).thenReturn(server);
    when(server.grantRegistry()).thenReturn(registry);
    when(registry.upsert(any(), any(), any(), any()))
        .thenReturn(CompletableFuture.completedFuture(null));
    when(registry.revoke(any(), any(), any())).thenReturn(CompletableFuture.completedFuture(null));
    var snapshot = mock(SystemSettingsSnapshot.class);
    when(snapshot.get()).thenReturn(SystemSettingsTestFixture.DEFAULT);
    var grants =
        new FileGrants(
            routes,
            nodes,
            mock(NodeRpc.class),
            authorization,
            new BrowserGrants(accounts, provider),
            server,
            snapshot,
            mock(NotificationBus.class),
            mock(ScheduledExecutorService.class));

    var thrown =
        assertThrows(
            TransientDataAccessResourceException.class,
            () -> grants.issue(source, login, space, null, target.publicKey(), read));

    assertSame(dbFailure, thrown);
    verify(registry).upsert(any(), any(), any(), any());
    verify(registry)
        .revoke(eq(new EnvironmentId(environment)), eq(target.instanceId().toString()), any());
  }

  @Test
  void postAckRecheckDbFailureRevokesInstalledGrantAndDoesNotDeliver() {
    var f = files();
    var dbFailure = new TransientDataAccessResourceException("recheck db unavailable");
    when(f.registry.upsert(any(), any(), any(), any()))
        .thenAnswer(
            call -> {
              when(f.authorization.authorizeRead(f.source.userId(), f.space, f.read.receiptId()))
                  .thenThrow(dbFailure);
              return CompletableFuture.completedFuture(null);
            });
    when(f.registry.revoke(any(), any(), any()))
        .thenReturn(CompletableFuture.completedFuture(null));

    var thrown =
        assertThrows(
            TransientDataAccessResourceException.class,
            () -> f.grants.issue(f.source, f.login, f.space, null, f.target.publicKey(), f.read));

    assertSame(dbFailure, thrown);
    verify(f.registry).setHolderPresent(any(), eq(false));
    verify(f.registry)
        .revoke(
            eq(new EnvironmentId(f.target.environmentId())),
            eq(f.target.instanceId().toString()),
            any());
  }

  @Test
  void transientFailureRecoversViaNormalReissueAndPreflightFailureNeverInstallsGrant() {
    var f = files();
    var preflightFailure = new TransientDataAccessResourceException("preflight db down");
    when(f.authorization.authorizeRead(f.source.userId(), f.space, f.read.receiptId()))
        .thenThrow(preflightFailure);

    var thrown =
        assertThrows(
            TransientDataAccessResourceException.class,
            () -> f.grants.issue(f.source, f.login, f.space, null, f.target.publicKey(), f.read));
    assertSame(preflightFailure, thrown);
    verify(f.registry, never()).upsert(any(), any(), any(), any());
    verify(f.registry, never()).revoke(any(), any(), any());

    var receipt = mock(Reference.class);
    when(receipt.environmentId()).thenReturn(f.target.environmentId());
    when(receipt.managedEntryId()).thenReturn(UUID.randomUUID());
    doReturn(receipt)
        .when(f.authorization)
        .authorizeRead(f.source.userId(), f.space, f.read.receiptId());

    f.grants.issue(f.source, f.login, f.space, null, f.target.publicKey(), f.read);
    var owner = ArgumentCaptor.forClass(DaemonGrantRegistry.Owner.class);
    verify(f.registry).upsert(any(), any(), owner.capture(), any());

    when(f.authorization.authorizeRead(f.source.userId(), f.space, f.read.receiptId()))
        .thenThrow(new TransientDataAccessResourceException("transient db down"));
    f.grants.reconcileFileGrants();
    verify(f.registry).setHolderPresent(owner.getValue(), false);
    verify(f.registry, never()).revoke(any(), any(), any());

    // Already marked absent; next periodic tick skips unverified entry without extending renewal.
    f.grants.reconcileFileGrants();
    verify(f.authorization, times(4)).authorizeRead(f.source.userId(), f.space, f.read.receiptId());

    // Normal re-issuance restores active state cleanly without special recovery paths.
    doReturn(receipt)
        .when(f.authorization)
        .authorizeRead(f.source.userId(), f.space, f.read.receiptId());
    f.grants.issue(f.source, f.login, f.space, null, f.target.publicKey(), f.read);
    f.grants.reconcileFileGrants();
    verify(f.registry, times(2)).upsert(any(), any(), eq(owner.getValue()), any());
    verify(f.authorization, times(7)).authorizeRead(f.source.userId(), f.space, f.read.receiptId());
    verify(f.registry, never()).revoke(any(), any(), any());
  }

  @Test
  void scheduledFileReconcileContinuesAfterRuntimeExceptionAndPropagatesJvmError()
      throws Exception {
    ScheduledExecutorService scheduler =
        Executors.newSingleThreadScheduledExecutor(
            task -> Thread.ofPlatform().daemon().name("file-grants-test-worker").unstarted(task));
    Long user = nextId();
    UUID login = UUID.randomUUID();
    Long space = nextId();
    Long environment = nextId();
    var source = new BrowserSource(user, UUID.randomUUID());
    var target =
        new Daemon(
            environment,
            UUID.randomUUID(),
            UUID.randomUUID(),
            RelayTypes.encodePublicKey(new byte[32]));
    var routes = mock(RelayGrants.class);
    when(routes.requireReadyDaemon(environment)).thenReturn(target);
    var nodes = mock(EnvironmentOwnerRoutes.class);
    when(nodes.route(new EnvironmentId(environment)))
        .thenReturn(Optional.of(ClusterOwnerRoute.local(UUID.randomUUID())));
    var authorization = mock(TempRelayAuthorization.class);
    var read = new FileGrants.Request(null, UUID.randomUUID(), null, null, null, null, nextId());
    var receipt = mock(Reference.class);
    when(receipt.environmentId()).thenReturn(environment);
    when(receipt.managedEntryId()).thenReturn(UUID.randomUUID());
    when(authorization.authorizeRead(user, space, read.receiptId())).thenReturn(receipt);
    var accounts = mock(StudioAccountService.class);
    when(accounts.activeLoginSessionIds(user)).thenReturn(Set.of(login));
    ObjectProvider<EnvironmentDaemonServer> provider = mock(ObjectProvider.class);
    var server = mock(EnvironmentDaemonServer.class);
    var registry = mock(DaemonGrantRegistry.class);
    when(provider.getObject()).thenReturn(server);
    AtomicInteger workerRegistryReads = new AtomicInteger();
    CountDownLatch secondTickReached = new CountDownLatch(1);
    when(server.grantRegistry())
        .thenAnswer(
            call -> {
              if ("file-grants-test-worker".equals(Thread.currentThread().getName())) {
                int count = workerRegistryReads.incrementAndGet();
                if (count == 1) {
                  throw new IllegalStateException("tick 1 unexpected failure");
                }
                if (count >= 2) {
                  secondTickReached.countDown();
                }
              }
              return registry;
            });
    when(registry.upsert(any(), any(), any(), any()))
        .thenReturn(CompletableFuture.completedFuture(null));
    var snapshot = mock(SystemSettingsSnapshot.class);
    when(snapshot.get()).thenReturn(SystemSettingsTestFixture.DEFAULT);
    var grants =
        new FileGrants(
            routes,
            nodes,
            mock(NodeRpc.class),
            authorization,
            new BrowserGrants(accounts, provider),
            server,
            snapshot,
            mock(NotificationBus.class),
            scheduler,
            Duration.ofMillis(10));
    try {
      grants.issue(source, login, space, null, target.publicKey(), read);
      assertTrue(
          secondTickReached.await(2, TimeUnit.SECONDS),
          "periodic reconcileFileGrants stopped after a RuntimeException");
    } finally {
      grants.close();
      scheduler.shutdownNow();
    }

    var errorFixture = files();
    errorFixture.grants.issue(
        errorFixture.source,
        errorFixture.login,
        errorFixture.space,
        null,
        errorFixture.target.publicKey(),
        errorFixture.read);
    when(errorFixture.authorization.authorizeRead(
            errorFixture.source.userId(), errorFixture.space, errorFixture.read.receiptId()))
        .thenThrow(new AssertionError("fatal jvm error"));
    assertThrows(AssertionError.class, errorFixture.grants::reconcileFileGrants);
  }
}
