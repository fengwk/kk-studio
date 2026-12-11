package fun.fengwk.kkstudio.web.daemon;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.protobuf.ByteString;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.cluster.ClusterNodeRegistry;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.cluster.NodeRpc;
import fun.fengwk.kkstudio.platform.cluster.RelayGrants;
import fun.fengwk.kkstudio.platform.cluster.TempRelayAuthorization;
import fun.fengwk.kkstudio.platform.daemon.protocol.FileStreamGrant;
import fun.fengwk.kkstudio.platform.daemon.protocol.Grant;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes.BrowserSource;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes.Daemon;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonGrantRegistry;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.platform.settings.SystemSettings;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsSnapshot;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsTestFixture;
import fun.fengwk.kkstudio.platform.storage.service.model.TempUploadReceipt.Reference;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

class FileGrantsTest {
  @Test
  void routesIssueToRemoteOwnerWithoutStoringCallerNodeMetadata() throws Exception {
    UUID user = UUID.randomUUID();
    UUID loginSession = UUID.randomUUID();
    UUID holder = UUID.randomUUID();
    UUID space = UUID.randomUUID();
    UUID environment = UUID.randomUUID();
    UUID receipt = UUID.randomUUID();
    UUID operation = UUID.randomUUID();
    UUID remoteNode = UUID.randomUUID();
    String publicKey = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
    var expected =
        new FileGrants.Result(environment, UUID.randomUUID().toString(), "daemon-key", null);
    var routes = mock(RelayGrants.class);
    var clusterNodes = mock(ClusterNodeRegistry.class);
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
                "00".repeat(32),
                Instant.now()));
    when(clusterNodes.route(new EnvironmentId(environment)))
        .thenReturn(Optional.of(ClusterOwnerRoute.remote(remoteNode, URI.create("https://node"))));
    when(rpc.call(eq(remoteNode), any(), any(), eq(Duration.ofSeconds(15)))).thenReturn(expected);
    var provider = mock(ObjectProvider.class);
    var grants =
        new FileGrants(
            routes,
            clusterNodes,
            rpc,
            authorization,
            mock(StudioAccountService.class),
            provider,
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
            new FileGrants.Request(null, operation, null, null, null, receipt));

    assertEquals(expected, result);
    ArgumentCaptor<FileGrants.IssueRequest> request =
        ArgumentCaptor.forClass(FileGrants.IssueRequest.class);
    verify(rpc).call(eq(remoteNode), any(), request.capture(), eq(Duration.ofSeconds(15)));
    assertEquals(user, request.getValue().userId());
    assertEquals(loginSession, request.getValue().loginSessionId());
    assertEquals(holder, request.getValue().holderId());
    assertEquals(operation, request.getValue().request().operationId());
    verify(provider, never()).getObject();
  }

  @Test
  void rechecksFileAuthorizationOnChatSpaceAndArchiveHints() {
    UUID user = UUID.randomUUID();
    UUID loginSession = UUID.randomUUID();
    UUID holder = UUID.randomUUID();
    UUID space = UUID.randomUUID();
    UUID environment = UUID.randomUUID();
    UUID receiptId = UUID.randomUUID();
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
    ClusterNodeRegistry clusterNodes = mock(ClusterNodeRegistry.class);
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
            "00".repeat(32),
            Instant.now());
    when(authorization.authorizeRead(user, space, receiptId)).thenReturn(reference);
    var provider = mock(ObjectProvider.class);
    EnvironmentDaemonServer server = mock(EnvironmentDaemonServer.class);
    DaemonGrantRegistry registry = mock(DaemonGrantRegistry.class);
    when(provider.getObject()).thenReturn(server);
    doAnswer(
            invocation -> {
              Consumer<EnvironmentDaemonServer> consumer = invocation.getArgument(0);
              consumer.accept(server);
              return null;
            })
        .when(provider)
        .ifAvailable(any());
    when(server.grantRegistry()).thenReturn(registry);
    when(registry.upsert(any(EnvironmentId.class), any(String.class), any(), any()))
        .thenReturn(CompletableFuture.completedFuture(null));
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
              } else if (topic.equals("environment_archived")) {
                environmentArchived.set(listener);
              }
              return null;
            })
        .when(notifications)
        .subscribe(any(String.class), any(), any());
    var grants =
        new FileGrants(
            routes,
            clusterNodes,
            rpc,
            authorization,
            mock(StudioAccountService.class),
            provider,
            settings,
            notifications,
            mock(ScheduledExecutorService.class));

    grants.issue(
        new BrowserSource(user, holder),
        loginSession,
        space,
        null,
        publicKey,
        new FileGrants.Request(null, operation, null, null, null, receiptId));
    when(authorization.authorizeRead(user, space, receiptId))
        .thenThrow(DomainException.forbidden("TEMP_RELAY_DENIED", "authorization revoked"));
    chatAccess.get().accept(space + ":member:" + user);
    environmentArchived.get().accept(environment.toString());

    verify(registry, times(2))
        .revoke(eq(new EnvironmentId(environment)), eq(target.instanceId().toString()), any());
  }

  @Test
  void accountStatusHintsAreSubscribedOnceAndAppliedOnTheLocalOwner() {
    UUID user = UUID.randomUUID();
    var provider = mock(ObjectProvider.class);
    var server = mock(EnvironmentDaemonServer.class);
    var registry = mock(DaemonGrantRegistry.class);
    var accounts = mock(StudioAccountService.class);
    when(provider.getIfAvailable()).thenReturn(server);
    when(server.grantRegistry()).thenReturn(registry);
    when(registry.trackedUserIds()).thenReturn(Set.of(user));
    when(accounts.summaries(List.of(user)))
        .thenReturn(List.of(new StudioAccountService.UserSummary(user, "alice", false)));
    doAnswer(
            invocation -> {
              Consumer<EnvironmentDaemonServer> consumer = invocation.getArgument(0);
              consumer.accept(server);
              return null;
            })
        .when(provider)
        .ifAvailable(any());
    var disabledHint = new AtomicReference<Consumer<String>>();
    var enabledHint = new AtomicReference<Consumer<String>>();
    var accountResync = new AtomicReference<Runnable>();
    NotificationBus notifications = mock(NotificationBus.class);
    doAnswer(
            invocation -> {
              String topic = invocation.getArgument(0);
              Consumer<String> listener = invocation.getArgument(1);
              Runnable resync = invocation.getArgument(2);
              if (topic.equals("studio_account_disabled")) {
                disabledHint.set(listener);
                accountResync.set(resync);
              } else if (topic.equals("studio_account_enabled")) {
                enabledHint.set(listener);
              }
              return null;
            })
        .when(notifications)
        .subscribe(any(String.class), any(), any());
    var grants =
        new FileGrants(
            mock(RelayGrants.class),
            mock(ClusterNodeRegistry.class),
            mock(NodeRpc.class),
            mock(TempRelayAuthorization.class),
            accounts,
            provider,
            mock(SystemSettingsSnapshot.class),
            notifications,
            mock(ScheduledExecutorService.class));

    disabledHint.get().accept(user.toString());
    enabledHint.get().accept(user.toString());
    disabledHint.get().accept("not-a-uuid");
    accountResync.get().run();

    verify(notifications, times(1)).subscribe(eq("studio_account_disabled"), any(), any());
    verify(notifications, times(1)).subscribe(eq("studio_account_enabled"), any(), any());
    verify(registry, times(2)).disableUser(user);
    verify(registry).enableUser(user);
    verify(accounts).summaries(List.of(user));
  }

  @Test
  void issuesAcknowledgedReadGrantForTheAuthorizedReceiptAndOperation() throws Exception {
    UUID user = UUID.randomUUID();
    UUID loginSession = UUID.randomUUID();
    UUID holder = UUID.randomUUID();
    UUID space = UUID.randomUUID();
    UUID environment = UUID.randomUUID();
    UUID receiptId = UUID.randomUUID();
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
    ClusterNodeRegistry clusterNodes = mock(ClusterNodeRegistry.class);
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
                "00".repeat(32),
                Instant.now()));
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

    FileGrants grants =
        new FileGrants(
            routes,
            clusterNodes,
            rpc,
            authorization,
            mock(StudioAccountService.class),
            provider,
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
            new FileGrants.Request(null, operation, null, null, null, receiptId));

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
    assertEquals(new DaemonGrantRegistry.Owner(user, loginSession, holder), ownerCaptor.getValue());
    Grant grant = grantCaptor.getValue();
    assertEquals("file", grant.getKey().getStreamType());
    assertEquals(operation.toString(), grant.getKey().getReference());
    assertEquals(ByteString.copyFrom(browserKey), grant.getKey().getSubjectKey());
    assertEquals(
        managedEntry.toString(),
        FileStreamGrant.parseFrom(grant.getParams()).getRead().getManagedEntryId());
  }
}
