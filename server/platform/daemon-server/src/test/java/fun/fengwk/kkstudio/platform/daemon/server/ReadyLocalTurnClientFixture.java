package fun.fengwk.kkstudio.platform.daemon.server;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.daemon.DaemonConnectionIdentity;
import fun.fengwk.kkstudio.platform.daemon.ide.EnvironmentIdeStream;
import fun.fengwk.kkstudio.platform.daemon.localturn.AgentTurnSubscription;
import fun.fengwk.kkstudio.platform.daemon.localturn.EnvironmentAgentTurnStreams;
import fun.fengwk.kkstudio.platform.daemon.localturn.EnvironmentLocalTurnClient;
import fun.fengwk.kkstudio.platform.daemon.protocol.AgentTurnOpen;
import fun.fengwk.kkstudio.platform.daemon.protocol.Envelope;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeStreamOpen;
import fun.fengwk.kkstudio.platform.daemon.protocol.MessageType;

import java.io.IOException;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Test adapter that provides a real READY server route while forwarding only local-turn control.
 */
public final class ReadyLocalTurnClientFixture implements AutoCloseable {
  private final EnvironmentDaemonServerTestSupport.Fixture fixture;
  private final DaemonSession session;
  private final EnvironmentLocalTurnClient client;
  private final AtomicBoolean closed = new AtomicBoolean();

  public ReadyLocalTurnClientFixture(
      UUID environmentId,
      String daemonInstanceId,
      DaemonControlChannel control,
      EnvironmentAgentTurnStreams agentTurnStreams) {
    Objects.requireNonNull(environmentId, "environmentId");
    Objects.requireNonNull(daemonInstanceId, "daemonInstanceId");
    Objects.requireNonNull(control, "control");
    Objects.requireNonNull(agentTurnStreams, "agentTurnStreams");
    fixture = new EnvironmentDaemonServerTestSupport.Fixture(EnvironmentId.of(environmentId));
    session =
        fixture.connectReady(
            EnvironmentId.of(environmentId),
            daemonInstanceId,
            new LocalTurnControlChannel(control),
            new AgentTurnIdeStream(
                EnvironmentId.of(environmentId), daemonInstanceId, agentTurnStreams));
    client = fixture.server.localTurn(environmentId).orElseThrow();
  }

  public EnvironmentLocalTurnClient client() {
    return client;
  }

  /** Dispatch a decoded production control frame into the actual READY daemon session. */
  public void receive(Envelope envelope) {
    session.receive(Objects.requireNonNull(envelope, "envelope"));
  }

  @Override
  public void close() {
    if (closed.compareAndSet(false, true)) {
      session.closed();
      fixture.server.drain();
    }
  }

  private static final class LocalTurnControlChannel implements DaemonControlChannel {
    private final DaemonControlChannel delegate;

    private LocalTurnControlChannel(DaemonControlChannel delegate) {
      this.delegate = delegate;
    }

    @Override
    public DaemonOfferResult offer(Envelope envelope) {
      return envelope.getMessageType() == MessageType.LOCAL_TURN_CONTROL
          ? delegate.offer(envelope)
          : DaemonOfferResult.ACCEPTED;
    }

    @Override
    public void drain() {
      delegate.drain();
    }

    @Override
    public void closeAfterFlush() {
      delegate.closeAfterFlush();
    }

    @Override
    public void close() {
      delegate.close();
    }
  }

  private static final class AgentTurnIdeStream
      implements EnvironmentIdeStream, EnvironmentAgentTurnStreams {
    private final DaemonConnectionIdentity identity;
    private final EnvironmentAgentTurnStreams agentTurns;

    private AgentTurnIdeStream(
        EnvironmentId environmentId,
        String daemonInstanceId,
        EnvironmentAgentTurnStreams agentTurns) {
      identity = new DaemonConnectionIdentity(environmentId, daemonInstanceId);
      this.agentTurns = agentTurns;
    }

    @Override
    public DaemonConnectionIdentity identity() {
      return identity;
    }

    @Override
    public Exchange open(IdeStreamOpen request) throws IOException {
      throw new UnsupportedOperationException("IDE is not part of the local-turn fixture");
    }

    @Override
    public AgentTurnSubscription openAgentTurn(AgentTurnOpen open) throws IOException {
      return agentTurns.openAgentTurn(open);
    }
  }
}
