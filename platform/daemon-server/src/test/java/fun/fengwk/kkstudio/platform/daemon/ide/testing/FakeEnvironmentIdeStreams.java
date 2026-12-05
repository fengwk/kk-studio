package fun.fengwk.kkstudio.platform.daemon.ide.testing;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.daemon.ide.EnvironmentIdeStream;
import fun.fengwk.kkstudio.platform.daemon.ide.EnvironmentIdeStreams;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonConnectionIdentity;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/** Test provider for connection-bound IDE stream fixtures. */
public final class FakeEnvironmentIdeStreams implements EnvironmentIdeStreams {
  private final Map<EnvironmentId, FakeEnvironmentIdeStream> streams = new HashMap<>();

  public FakeEnvironmentIdeStream register(DaemonConnectionIdentity identity) {
    FakeEnvironmentIdeStream stream = new FakeEnvironmentIdeStream(identity);
    streams.put(identity.environmentId(), stream);
    return stream;
  }

  public void set(EnvironmentId environmentId, EnvironmentIdeStream stream) {
    if (stream instanceof FakeEnvironmentIdeStream fake) {
      streams.put(environmentId, fake);
    } else {
      throw new IllegalArgumentException("test provider accepts fake IDE streams only");
    }
  }

  @Override
  public Optional<EnvironmentIdeStream> local(EnvironmentId environmentId) {
    return Optional.ofNullable(streams.get(environmentId));
  }
}
