package fun.fengwk.kkstudio.platform.daemon.server;

import static fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.DAEMON_VERSION;
import static fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.ENVIRONMENT_ID;
import static fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.INSTANCE_ID;
import static fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.TOKEN;
import static fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.readyEnvelope;
import static fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.registration;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import fun.fengwk.kkstudio.platform.daemon.DaemonConnectionIdentity;
import fun.fengwk.kkstudio.platform.daemon.DaemonRuntimeStatus;
import fun.fengwk.kkstudio.platform.daemon.ide.EnvironmentIdeStream;
import fun.fengwk.kkstudio.platform.daemon.localturn.EnvironmentLocalTurnClient;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.FakeControlChannel;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.Fixture;

import java.util.Set;

public final class LocalAgentOnlyRoute implements AutoCloseable {
  private final Fixture fixture = new Fixture();

  public DaemonConnectionIdentity identity() {
    return new DaemonConnectionIdentity(ENVIRONMENT_ID, INSTANCE_ID);
  }

  public DaemonSession connect(EnvironmentIdeStream streams) {
    var admission =
        assertInstanceOf(
            DaemonAdmission.Admitted.class,
            fixture.server.admit(registration(ENVIRONMENT_ID, TOKEN, INSTANCE_ID), () -> {}));
    var control = new FakeControlChannel("local-only");
    var session = fixture.server.open(admission, control, streams);
    session.receive(readyEnvelope(1L, new DaemonRuntimeStatus(DAEMON_VERSION, null)));
    assertTrue(session.applyCapabilities(control, Set.of("local-agent")));
    assertTrue(fixture.server.local(ENVIRONMENT_ID).isEmpty());
    return session;
  }

  public EnvironmentLocalTurnClient client() {
    return fixture.server.localTurn(ENVIRONMENT_ID.value()).orElseThrow();
  }

  @Override
  public void close() {
    fixture.server.drain();
  }
}
