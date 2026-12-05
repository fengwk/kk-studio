package fun.fengwk.kkstudio.ide.gateway;

import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.eclipse.jetty.io.Connection;
import org.eclipse.jetty.io.EndPoint;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioRole;

import java.util.Optional;
import java.util.UUID;

class IdeStudioSessionMonitorTest {

  @Test
  void onlyChecksConnectionsBetweenOpenAndClose() {
    // Failed handovers and connections that close while opening must not retain a registration.
    StudioAccountService accounts = mock(StudioAccountService.class);
    IdeStudioSessionMonitor monitor = new IdeStudioSessionMonitor(accounts);
    try {
      var listener = monitor.listener("fixture", UUID.randomUUID());
      monitor.tick();
      verifyNoInteractions(accounts);

      Connection connection = connection(true);
      listener.onOpened(connection);
      monitor.tick();
      verify(accounts).authenticate("fixture");
      listener.onClosed(connection);

      clearInvocations(accounts);
      listener.onOpened(connection(false));
      monitor.tick();
      verifyNoInteractions(accounts);
      monitor.start();
    } finally {
      monitor.stop();
    }
  }

  @Test
  void sharesChecksOnlyWithinEachScanAndOnlyForTheSameTokenAndUser() {
    // Two tabs share a lookup; a different user or another login must not reuse its result.
    StudioAccountService accounts = mock(StudioAccountService.class);
    IdeStudioSessionMonitor monitor = new IdeStudioSessionMonitor(accounts);
    UUID userId = UUID.randomUUID();
    var principal = new StudioPrincipal(userId, "fixture", StudioRole.USER);
    when(accounts.authenticate("shared")).thenReturn(Optional.of(principal));
    when(accounts.authenticate("other-login")).thenReturn(Optional.of(principal));
    Connection first = connection(true);
    Connection second = connection(true);
    Connection differentUser = connection(true);
    Connection otherLogin = connection(true);
    monitor.listener("shared", userId).onOpened(first);
    monitor.listener("shared", userId).onOpened(second);
    var differentUserListener = monitor.listener("shared", UUID.randomUUID());
    differentUserListener.onOpened(differentUser);
    monitor.listener("other-login", userId).onOpened(otherLogin);

    monitor.tick();
    verify(accounts, times(2)).authenticate("shared");
    verify(accounts).authenticate("other-login");
    verify(first, never()).close();
    verify(second, never()).close();
    verify(differentUser).close();
    differentUserListener.onClosed(differentUser);

    when(accounts.authenticate("shared")).thenReturn(Optional.empty());
    clearInvocations(accounts);
    monitor.tick();
    verify(accounts).authenticate("shared");
    verify(first).close();
    verify(second).close();
    verify(otherLogin, never()).close();
  }

  @Test
  void closesConnectionsWhenViewAuthorizationIsRevokedOrUnavailable() {
    // A still-valid Studio login cannot keep a view socket alive after its binding is revoked.
    StudioAccountService accounts = mock(StudioAccountService.class);
    IdeStudioSessionMonitor monitor = new IdeStudioSessionMonitor(accounts);
    UUID userId = UUID.randomUUID();
    when(accounts.authenticate("revoked"))
        .thenReturn(Optional.of(new StudioPrincipal(userId, "fixture", StudioRole.USER)));
    when(accounts.authenticate("unavailable"))
        .thenReturn(Optional.of(new StudioPrincipal(userId, "fixture", StudioRole.USER)));
    Connection revoked = connection(true);
    Connection unavailable = connection(true);
    Connection ownerSide = connection(true);
    monitor.listener("revoked", userId, () -> false).onOpened(revoked);
    monitor
        .listener(
            "unavailable",
            userId,
            () -> {
              throw new IllegalStateException("authorization unavailable");
            })
        .onOpened(unavailable);
    monitor.authorizationListener(() -> false).onOpened(ownerSide);

    monitor.tick();

    verify(revoked).close();
    verify(unavailable).close();
    verify(ownerSide).close();
    verify(accounts, never()).authenticate(null);
  }

  @Test
  void releasesRegistrationsOnShutdown() {
    // The server owns connection shutdown; late Jetty callbacks must not retain sessions.
    StudioAccountService accounts = mock(StudioAccountService.class);
    IdeStudioSessionMonitor monitor = new IdeStudioSessionMonitor(accounts);
    var listener = monitor.listener("fixture", UUID.randomUUID());
    listener.onOpened(connection(true));
    monitor.stop();
    listener.onOpened(connection(true));
    monitor.tick();
    verifyNoInteractions(accounts);
  }

  @Test
  void failsClosedOnUnavailableAuthenticationAndOnDifferentUser() {
    // A lookup failure closes that connection without cancelling checks of other connections.
    StudioAccountService accounts = mock(StudioAccountService.class);
    IdeStudioSessionMonitor monitor = new IdeStudioSessionMonitor(accounts);
    UUID userId = UUID.randomUUID();
    Connection unavailable = connection(true);
    Connection changed = connection(true);
    when(accounts.authenticate("unavailable")).thenThrow(new IllegalStateException());
    when(accounts.authenticate("changed"))
        .thenReturn(Optional.of(new StudioPrincipal(UUID.randomUUID(), "other", StudioRole.USER)));
    monitor.listener("unavailable", userId).onOpened(unavailable);
    monitor.listener("changed", userId).onOpened(changed);

    monitor.tick();

    verify(unavailable).close();
    verify(changed).close();
  }

  private static Connection connection(boolean open) {
    Connection connection = mock(Connection.class);
    EndPoint endPoint = mock(EndPoint.class);
    when(connection.getEndPoint()).thenReturn(endPoint);
    when(endPoint.isOpen()).thenReturn(open);
    return connection;
  }
}
