package fun.fengwk.kkstudio.ide.browser;

import fun.fengwk.kkstudio.platform.cluster.NodeRpc;

import java.util.UUID;

/** Browser-use proof operations carried by authenticated node RPC. */
public final class IdeBrowserUseRpc {

  private static final int PROOF_REQUEST_BYTES = 16 * 1024;
  private static final int PROOF_RESPONSE_BYTES = 64 * 1024;
  private static final int ADMISSION_REQUEST_BYTES = 64 * 1024;

  public static final NodeRpc.Procedure<IdeOpenAdmission.Request, IdeOpenAdmission.Result>
      CLAIM_OPEN_INTENT =
          new NodeRpc.Procedure<>(
              "ide.browser-use.claim-open-intent",
              IdeOpenAdmission.Request.class,
              IdeOpenAdmission.Result.class,
              ADMISSION_REQUEST_BYTES,
              PROOF_RESPONSE_BYTES);
  public static final NodeRpc.Procedure<IdeBrowserUseIntentQuery, IdeBrowserUseIntentReply>
      FIND_EXACT_INTENT =
          new NodeRpc.Procedure<>(
              "ide.browser-use.find-exact-intent",
              IdeBrowserUseIntentQuery.class,
              IdeBrowserUseIntentReply.class,
              PROOF_REQUEST_BYTES,
              PROOF_RESPONSE_BYTES);
  public static final NodeRpc.Procedure<ProofQuery, ProofReply> ACTIVE_BOUND_PROOFS =
      new NodeRpc.Procedure<>(
          "ide.browser-use.active-bound-proofs",
          ProofQuery.class,
          ProofReply.class,
          PROOF_REQUEST_BYTES,
          PROOF_RESPONSE_BYTES);

  private IdeBrowserUseRpc() {}

  public record ProofQuery(ConnectionIdentity identity, UUID browserSessionId) {}

  public record ProofReply(
      boolean present,
      ConnectionIdentity identity,
      UUID browserSessionId,
      UUID userId,
      IdeBrowserUse usage) {}
}
