package fun.fengwk.kkstudio.platform.daemon.relay;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.BrowserSource;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.Daemon;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.DaemonSource;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.ExecScope;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.FileIntent;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.Operation;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

class RelayTicketsTest {
  private static final String KEY = RelayTickets.encode(new byte[32]);
  private final AtomicLong now = new AtomicLong(10_000);
  private final RelayTickets tickets =
      new RelayTickets(
          new Clock() {
            @Override
            public Instant instant() {
              return Instant.ofEpochMilli(now.get());
            }

            @Override
            public ZoneId getZone() {
              return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(ZoneId zone) {
              throw new UnsupportedOperationException();
            }
          });
  private final Daemon target = new Daemon(id(), id(), id(), KEY);

  @Test
  void reservesOnlyForBoundSourceAndDestinationAndOnlyOnce() {
    // An old route or a guessed reference must not steal the valid carrier reservation.
    var daemon = new Daemon(id(), id(), id(), KEY);
    var stale = new Daemon(daemon.environmentId(), daemon.instanceId(), id(), KEY);
    var source = new DaemonSource(daemon, id());
    var scope = new ExecScope(source.executionId(), id(), id(), "/repo", false, 20_000);
    var ticket = tickets.issueExec(source, id(), id(), KEY, target, scope);
    assertNotEquals(ticket.ticket(), ticket.ticketRef());
    assertNull(
        tickets.reserve(ticket.ticketRef(), target.environmentId(), new DaemonSource(stale, null)));
    assertNull(tickets.reserve(ticket.ticketRef(), id(), source));
    var reserved = tickets.reserve(ticket.ticketRef(), target.environmentId(), source);
    assertEquals(Operation.EXEC, reserved.operation());
    assertEquals(scope, reserved.execScope());
    assertNull(tickets.reserve(ticket.ticketRef(), target.environmentId(), source));
  }

  @Test
  void relocationConsumesTheRefusedGrantAndPreservesItsScopeAndDeadline() {
    var source = new DaemonSource(new Daemon(id(), id(), id(), KEY), id());
    var replacement = new Daemon(target.environmentId(), id(), id(), KEY);
    var scope = new ExecScope(source.executionId(), id(), id(), "/repo", false, 20_000);
    var ticket = tickets.issueExec(source, id(), id(), KEY, target, scope);
    var reserved = tickets.reserve(ticket.ticketRef(), target.environmentId(), source);
    assertNull(tickets.takeRelocated(ticket.ticketRef(), source, Operation.EXEC));

    tickets.markRelocated(reserved);
    assertNull(
        tickets.takeRelocated(
            ticket.ticketRef(), new DaemonSource(source.daemon(), id()), Operation.EXEC));
    assertNull(tickets.takeRelocated(ticket.ticketRef(), source, Operation.FILE));
    var previous = tickets.takeRelocated(ticket.ticketRef(), source, Operation.EXEC);
    assertEquals(reserved, previous);
    assertNull(tickets.takeRelocated(ticket.ticketRef(), source, Operation.EXEC));
    now.addAndGet(1_000);
    var fresh = tickets.replace(previous, replacement);
    assertNotEquals(ticket.ticketRef(), fresh.ticketRef());
    var reopened = tickets.reserve(fresh.ticketRef(), target.environmentId(), source);
    assertEquals(replacement, reopened.target());
    assertEquals(scope, reopened.execScope());
    assertEquals(reserved.expiresAt(), reopened.expiresAt());
    tickets.markRelocated(reopened);
    assertNull(tickets.takeRelocated(fresh.ticketRef(), source, Operation.EXEC));
  }

  @Test
  void daemonExecRequiresExplicitScope() {
    var daemon = new Daemon(id(), id(), id(), KEY);
    var source = new DaemonSource(daemon, id());
    assertThrows(
        IllegalArgumentException.class,
        () -> tickets.issue(source, id(), id(), KEY, target, Operation.EXEC, null));
    assertThrows(
        NullPointerException.class, () -> tickets.issueExec(source, id(), id(), KEY, target, null));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            tickets.issueExec(
                source,
                id(),
                id(),
                KEY,
                target,
                new ExecScope(id(), id(), id(), "/repo", false, 20_000)));
  }

  @Test
  void browserCannotRequestExecAndExpiryIsExclusive() {
    var source = new BrowserSource(id(), id());
    assertThrows(
        IllegalArgumentException.class,
        () -> tickets.issue(source, source.userId(), null, KEY, target, Operation.EXEC, null));
    var ticket =
        tickets.issue(
            source,
            source.userId(),
            id(),
            KEY,
            target,
            Operation.FILE,
            new FileIntent(id(), "/repo", id(), null, null));
    assertNull(
        tickets.reserve(
            ticket.ticketRef(), target.environmentId(), new BrowserSource(source.userId(), id())));
    now.addAndGet(30_000);
    assertNull(tickets.reserve(ticket.ticketRef(), target.environmentId(), source));
  }

  private static UUID id() {
    return UUID.randomUUID();
  }
}
