package fun.fengwk.kkstudio.platform.account;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import org.junit.jupiter.api.Test;
import org.postgresql.PGConnection;
import org.springframework.beans.factory.annotation.Autowired;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonGrantRegistry.Owner;
import fun.fengwk.kkstudio.platform.harness.persistence.postgresql.PostgresSchemaSupport;
import fun.fengwk.kkstudio.platform.orchestration.BrowserGrants;
import fun.fengwk.kkstudio.platform.persistence.test.PostgresSpringTestSupport;

import java.util.Set;
import java.util.UUID;

class StudioAccountPasswordRevocationPostgresIntegrationTest extends PostgresSpringTestSupport {
  @Autowired private StudioAccountService accounts;
  @Autowired private BrowserGrants grants;

  @Test
  void passwordChangeNotifiesRevokedLoginsAndPreservesTheChangingLogin() throws Exception {
    String username = "password-revoke";
    Long user = accounts.create(username, "old-password", StudioRole.USER).id();
    String current = accounts.login(username, "old-password").token();
    String revoked = accounts.login(username, "old-password").token();
    UUID oldLogin = StudioAccountService.loginSessionId(revoked);
    var owner = new Owner(user, oldLogin, TestIds.key(1).toString());
    var principal = accounts.authenticate(current).orElseThrow();
    try (var connection = PostgresSchemaSupport.newConnection();
        var statement = connection.createStatement()) {
      statement.execute("listen studio_account_logout");
      accounts.changePassword(principal, current, "old-password", "new-password");
      var events = connection.unwrap(PGConnection.class).getNotifications(3000);
      assertEquals(1, events.length);
      assertEquals(oldLogin.toString(), events[0].getParameter());
    }
    assertEquals(
        Set.of(StudioAccountService.loginSessionId(current)), accounts.activeLoginSessionIds(user));
    assertTrue(accounts.authenticate(revoked).isEmpty());
    Runnable apply = mock(Runnable.class);
    assertThrows(DomainException.class, () -> grants.issue(owner, apply));
    verifyNoInteractions(apply);
    grants.issue(
        new Owner(user, StudioAccountService.loginSessionId(current), owner.holderId()), apply);
    verify(apply).run();
  }
}
