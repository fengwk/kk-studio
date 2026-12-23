package fun.fengwk.kkstudio.platform.environment.registry;

import java.util.Objects;
import java.util.UUID;

/** Current READY Environment route identity and the public key used to address its Daemon. */
public record EnvironmentReadyRoute(UUID daemonInstanceId, byte[] daemonPublicKey) {

  public EnvironmentReadyRoute {
    daemonInstanceId = Objects.requireNonNull(daemonInstanceId, "daemonInstanceId");
    daemonPublicKey = Objects.requireNonNull(daemonPublicKey, "daemonPublicKey").clone();
  }

  @Override
  public byte[] daemonPublicKey() {
    return daemonPublicKey.clone();
  }
}
