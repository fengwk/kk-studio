package fun.fengwk.kkstudio.platform.daemon.server;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;

import java.util.Objects;
import java.util.UUID;

/** Registration identity combining protected request fields with transport-observed facts. */
public record DaemonRegistration(
    EnvironmentId environmentId,
    String token,
    UUID daemonInstanceId,
    byte[] peerStatic,
    UUID expectedGeneration) {
  public DaemonRegistration {
    Objects.requireNonNull(environmentId);
    Objects.requireNonNull(daemonInstanceId);
    if (token.isBlank() || peerStatic.length != 32) {
      throw new IllegalArgumentException("Invalid registration credentials");
    }
    peerStatic = peerStatic.clone();
  }

  @Override
  public byte[] peerStatic() {
    return peerStatic.clone();
  }

  @Override
  public String toString() {
    return "DaemonRegistration[environmentId="
        + environmentId
        + ", daemonInstanceId="
        + daemonInstanceId
        + "]";
  }
}
