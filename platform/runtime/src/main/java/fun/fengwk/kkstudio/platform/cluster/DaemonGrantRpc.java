package fun.fengwk.kkstudio.platform.cluster;

import fun.fengwk.kkstudio.platform.daemon.server.DaemonGrantRegistry;

import java.util.UUID;

/** Typed owner-node procedures for applying and revoking a Daemon stream grant. */
public final class DaemonGrantRpc {

  public static final NodeRpc.Procedure<UpsertRequest, Ack> UPSERT =
      new NodeRpc.Procedure<>("daemon-grant.upsert", UpsertRequest.class, Ack.class, 65_536, 16);
  public static final NodeRpc.Procedure<RevokeRequest, Ack> REVOKE =
      new NodeRpc.Procedure<>("daemon-grant.revoke", RevokeRequest.class, Ack.class, 1024, 16);
  public static final NodeRpc.Procedure<EndExecutionRequest, Ack> END_EXECUTION =
      new NodeRpc.Procedure<>(
          "daemon-grant.end-execution", EndExecutionRequest.class, Ack.class, 1024, 16);

  private DaemonGrantRpc() {}

  public record UpsertRequest(
      UUID environmentId,
      String daemonInstanceId,
      DaemonGrantRegistry.Owner owner,
      byte[] subjectKey,
      String streamType,
      String reference,
      byte[] params) {}

  public record RevokeRequest(
      UUID environmentId,
      String daemonInstanceId,
      UUID holderId,
      String streamType,
      String reference) {}

  public record EndExecutionRequest(
      UUID environmentId, String daemonInstanceId, DaemonGrantRegistry.Owner owner) {}

  public record Ack(boolean applied) {}
}
