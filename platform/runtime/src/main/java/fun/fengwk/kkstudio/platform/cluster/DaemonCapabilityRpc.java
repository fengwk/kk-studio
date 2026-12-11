package fun.fengwk.kkstudio.platform.cluster;

import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes.Daemon;

import java.util.Objects;

/** Typed, bounded node RPC for checking a capability on an exact current Daemon connection. */
public final class DaemonCapabilityRpc {

  public static final NodeRpc.Procedure<Request, Response> SUPPORTS =
      new NodeRpc.Procedure<>("daemon-capability.supports", Request.class, Response.class, 512, 32);

  private DaemonCapabilityRpc() {}

  public record Request(Daemon daemon, String capability) {
    public Request {
      Objects.requireNonNull(daemon, "daemon");
      Objects.requireNonNull(capability, "capability");
      if (capability.isBlank()) {
        throw new IllegalArgumentException("capability must not be blank");
      }
    }
  }

  public record Response(boolean supported) {}
}
