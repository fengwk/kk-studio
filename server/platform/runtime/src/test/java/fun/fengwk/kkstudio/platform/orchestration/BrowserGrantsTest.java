package fun.fengwk.kkstudio.platform.orchestration;

import static org.junit.jupiter.api.Assertions.assertFalse;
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
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioAccountService.GrantEligibility;
import fun.fengwk.kkstudio.platform.daemon.protocol.Grant;
import fun.fengwk.kkstudio.platform.daemon.protocol.GrantKey;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonGrantRegistry;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonGrantRegistry.Entry;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonGrantRegistry.Owner;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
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
    var grants = new BrowserGrants(accounts, provider);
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
  @ValueSource(strings = {"logout", "periodic"})
  void checksStopOnlyInvalidHoldersOnEveryRoute(String trigger) throws Exception {
    var accounts = mock(StudioAccountService.class);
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
    var env = new EnvironmentId(UUID.randomUUID());
    var first = new Entry(env, "first", file, grant("file"));
    var second = new Entry(env, "second", ide, grant("ide-data"));
    var keep =
        List.of(
            new Entry(env, "first", active, grant("file")),
            new Entry(env, "first", other, grant("file")),
            new Entry(env, "first", studio, grant("file")));
    var entries = List.of(first, second, keep.get(0), keep.get(1), keep.get(2));
    // A disappearing route must not prevent other routes from being revoked.
    when(registry.revoke(any(), any(), any()))
        .thenThrow(new IllegalStateException("route gone"))
        .thenReturn(CompletableFuture.completedFuture(null));
    when(provider.getIfAvailable()).thenReturn(server);
    var grants = new BrowserGrants(accounts, provider);
    if ("periodic".equals(trigger)) {
      grants.reconcile(
          registry,
          entries,
          Map.of(
              user,
              Optional.of(new GrantEligibility(true, Set.of(active.loginSessionId()))),
              other.userId(),
              Optional.of(new GrantEligibility(true, Set.of(other.loginSessionId())))));
    } else {
      when(registry.entries()).thenReturn(entries);
      grants.logout(login.toString());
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
    var grants = new BrowserGrants(accounts, mock(ObjectProvider.class));
    var failed = new Owner(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
    var active = new Owner(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
    var env = EnvironmentId.of(UUID.randomUUID());
    grants.reconcile(
        registry,
        List.of(
            new Entry(env, "instance", failed, grant("file")),
            new Entry(env, "instance", failed, grant("ide-data")),
            new Entry(env, "instance", active, grant("ide-data"))),
        Map.of(
            failed.userId(),
            Optional.empty(),
            active.userId(),
            Optional.of(new GrantEligibility(true, Set.of(active.loginSessionId())))));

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
