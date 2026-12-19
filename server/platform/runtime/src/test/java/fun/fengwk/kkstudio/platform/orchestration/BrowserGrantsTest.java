package fun.fengwk.kkstudio.platform.orchestration;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.daemon.protocol.Grant;
import fun.fengwk.kkstudio.platform.daemon.protocol.GrantKey;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonGrantRegistry;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonGrantRegistry.Entry;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonGrantRegistry.Owner;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Predicate;

class BrowserGrantsTest {
  @Test
  void missingLoginCannotApplyAndFailedPostAckCheckStopsRenewal() {
    var accounts = mock(StudioAccountService.class);
    var server = mock(EnvironmentDaemonServer.class);
    ObjectProvider<EnvironmentDaemonServer> provider = mock(ObjectProvider.class);
    when(provider.getObject()).thenReturn(server);
    var registry = mock(DaemonGrantRegistry.class);
    when(server.grantRegistry()).thenReturn(registry);
    var grants = new BrowserGrants(accounts, provider, mock(NotificationBus.class));
    var owner = new Owner(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
    var apply = mock(Runnable.class);
    assertThrows(
        DomainException.class,
        () -> grants.issue(new Owner(owner.userId(), null, owner.holderId()), apply));
    verify(apply, never()).run();
    when(accounts.activeLoginSessionIds(owner.userId()))
        .thenReturn(Set.of(owner.loginSessionId()))
        .thenThrow(new IllegalStateException("database unavailable"));
    assertThrows(IllegalStateException.class, () -> grants.issue(owner, apply));
    verify(apply).run();
    verify(registry).setHolderPresent(owner, false);
    verify(registry, never()).revoke(any(), any(), any());
  }

  @ParameterizedTest
  @ValueSource(strings = {"logout", "resync", "periodic"})
  void checksStopOnlyInvalidHoldersOnEveryRoute(String trigger) throws Exception {
    var accounts = mock(StudioAccountService.class);
    var notifications = mock(NotificationBus.class);
    var server = mock(EnvironmentDaemonServer.class);
    ObjectProvider<EnvironmentDaemonServer> provider = mock(ObjectProvider.class);
    when(provider.getObject()).thenReturn(server);
    var registry = mock(DaemonGrantRegistry.class);
    when(server.grantRegistry()).thenReturn(registry);
    UUID user = UUID.randomUUID();
    UUID login = UUID.randomUUID();
    var file = new Owner(user, login, UUID.randomUUID());
    var ide = new Owner(user, login, UUID.randomUUID());
    var active = new Owner(user, UUID.randomUUID(), file.holderId());
    var other = new Owner(UUID.randomUUID(), UUID.randomUUID(), file.holderId());
    var studio = new Owner(user, null, file.holderId());
    when(accounts.activeLoginSessionIds(user)).thenReturn(Set.of(active.loginSessionId()));
    when(accounts.activeLoginSessionIds(other.userId())).thenReturn(Set.of(other.loginSessionId()));
    var env = new EnvironmentId(UUID.randomUUID());
    var first = new Entry(env, "first", file, grant("file"));
    var second = new Entry(env, "second", ide, grant("ide-data"));
    var keep =
        List.of(
            new Entry(env, "first", active, grant("file")),
            new Entry(env, "first", other, grant("file")),
            new Entry(env, "first", studio, grant("file")));
    var worker = new CompletableFuture<Thread>();
    when(registry.entries())
        .thenAnswer(
            call -> {
              worker.complete(Thread.currentThread());
              return List.of(first, second, keep.get(0), keep.get(1), keep.get(2));
            });
    // A disappearing route must not prevent other routes from being revoked.
    when(registry.revoke(any(), any(), any()))
        .thenThrow(new IllegalStateException("route gone"))
        .thenReturn(CompletableFuture.completedFuture(null));
    when(provider.getIfAvailable()).thenReturn(server);
    var grants = new BrowserGrants(accounts, provider, notifications);
    ArgumentCaptor<Consumer<String>> logout = ArgumentCaptor.captor();
    ArgumentCaptor<Runnable> reconnect = ArgumentCaptor.captor();
    verify(notifications)
        .subscribe(eq("studio_account_logout"), logout.capture(), reconnect.capture());
    if ("periodic".equals(trigger)) {
      grants.reconcile(registry, registry.entries());
    } else {
      if ("resync".equals(trigger)) {
        reconnect.getValue().run();
      } else {
        logout.getValue().accept(login.toString());
      }
      Thread thread = worker.get(2, TimeUnit.SECONDS);
      assertNotSame(Thread.currentThread(), thread);
      assertTrue(thread.join(Duration.ofSeconds(2)));
    }
    if (!"logout".equals(trigger)) {
      verify(accounts).activeLoginSessionIds(user);
      verify(accounts).activeLoginSessionIds(other.userId());
    }
    for (var entry : List.of(first, second)) {
      verify(registry).setHolderPresent(entry.owner(), false);
      ArgumentCaptor<Predicate<Entry>> predicate = ArgumentCaptor.captor();
      verify(registry).revoke(eq(env), eq(entry.daemonInstanceId()), predicate.capture());
      assertTrue(predicate.getValue().test(entry));
      for (var retained : keep) {
        assertFalse(predicate.getValue().test(retained));
      }
    }
    for (var retained : keep) {
      verify(registry, never()).setHolderPresent(retained.owner(), false);
    }
  }

  @Test
  void periodicLookupFailureStopsRenewalWithoutSkippingOtherAccounts() {
    var accounts = mock(StudioAccountService.class);
    var registry = mock(DaemonGrantRegistry.class);
    var grants =
        new BrowserGrants(accounts, mock(ObjectProvider.class), mock(NotificationBus.class));
    var failed = new Owner(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
    var active = new Owner(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
    when(accounts.activeLoginSessionIds(failed.userId())).thenThrow(new IllegalStateException());
    when(accounts.activeLoginSessionIds(active.userId()))
        .thenReturn(Set.of(active.loginSessionId()));
    var env = EnvironmentId.of(UUID.randomUUID());
    grants.reconcile(
        registry,
        List.of(
            new Entry(env, "instance", failed, grant("file")),
            new Entry(env, "instance", failed, grant("ide-data")),
            new Entry(env, "instance", active, grant("ide-data"))));

    verify(accounts).activeLoginSessionIds(failed.userId());
    verify(registry).setHolderPresent(failed, false);
    verify(registry, never()).setHolderPresent(eq(active), anyBoolean());
    verify(registry, never()).revoke(any(), any(), any());
  }

  private static Grant grant(String type) {
    return Grant.newBuilder()
        .setKey(
            GrantKey.newBuilder().setStreamType(type).setReference(UUID.randomUUID().toString()))
        .build();
  }
}
