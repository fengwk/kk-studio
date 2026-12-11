package fun.fengwk.kkstudio.ide.cluster;

import fun.fengwk.kkstudio.ide.browser.ConnectionIdentity;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUse;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUseIntentQuery;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUseIntentReply;
import fun.fengwk.kkstudio.ide.browser.IdeOpenAdmission;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeChangeDirectoryDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeCloseViewDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeManagedWindowDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeOpenViewDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeViewBindingDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeViewDTO;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.cluster.NodeRpc;

import java.util.List;
import java.util.UUID;

/** Typed IDE commands and browser-use proof operations carried by authenticated node RPC. */
public final class IdeNodeRpc {

  private static final int METADATA_REQUEST_BYTES = IdeInternalPaths.MAX_METADATA_BODY_BYTES;
  private static final int METADATA_RESPONSE_BYTES = IdeNodeRpcLimits.MAX_METADATA_RESPONSE_BYTES;
  private static final int PROOF_REQUEST_BYTES = IdeNodeRpcLimits.MAX_PROOF_REQUEST_BYTES;
  private static final int PROOF_RESPONSE_BYTES = IdeNodeRpcLimits.MAX_PROOF_RESPONSE_BYTES;
  private static final int ADMISSION_REQUEST_BYTES = IdeNodeRpcLimits.MAX_ADMISSION_REQUEST_BYTES;

  public static final NodeRpc.Procedure<OpenView, EnvironmentIdeViewDTO> OPEN_VIEW =
      new NodeRpc.Procedure<>(
          "ide.open-view",
          OpenView.class,
          EnvironmentIdeViewDTO.class,
          METADATA_REQUEST_BYTES,
          METADATA_RESPONSE_BYTES);
  public static final NodeRpc.Procedure<ChangeDirectory, EnvironmentIdeViewDTO> CHANGE_DIRECTORY =
      new NodeRpc.Procedure<>(
          "ide.change-directory",
          ChangeDirectory.class,
          EnvironmentIdeViewDTO.class,
          METADATA_REQUEST_BYTES,
          METADATA_RESPONSE_BYTES);
  public static final NodeRpc.Procedure<ListWindows, WindowList> LIST_WINDOWS =
      new NodeRpc.Procedure<>(
          "ide.list-windows",
          ListWindows.class,
          WindowList.class,
          METADATA_REQUEST_BYTES,
          METADATA_RESPONSE_BYTES);
  public static final NodeRpc.Procedure<BindingCommand, Empty> FOCUS_TERMINAL =
      new NodeRpc.Procedure<>(
          "ide.focus-terminal",
          BindingCommand.class,
          Empty.class,
          METADATA_REQUEST_BYTES,
          METADATA_RESPONSE_BYTES);
  public static final NodeRpc.Procedure<AttachmentCommand, Empty> OPEN_ATTACHMENT =
      new NodeRpc.Procedure<>(
          "ide.open-attachment",
          AttachmentCommand.class,
          Empty.class,
          METADATA_REQUEST_BYTES,
          METADATA_RESPONSE_BYTES);
  public static final NodeRpc.Procedure<BindingCommand, Empty> COLLAPSE_MOBILE =
      new NodeRpc.Procedure<>(
          "ide.collapse-mobile",
          BindingCommand.class,
          Empty.class,
          METADATA_REQUEST_BYTES,
          METADATA_RESPONSE_BYTES);
  public static final NodeRpc.Procedure<CloseView, Empty> CLOSE_VIEW =
      new NodeRpc.Procedure<>(
          "ide.close-view",
          CloseView.class,
          Empty.class,
          METADATA_REQUEST_BYTES,
          METADATA_RESPONSE_BYTES);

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

  private IdeNodeRpc() {}

  public record OpenView(
      UUID environmentId,
      String viewId,
      EnvironmentIdeOpenViewDTO command,
      StudioPrincipal principal) {}

  public record ChangeDirectory(
      UUID environmentId,
      String viewId,
      EnvironmentIdeChangeDirectoryDTO command,
      StudioPrincipal principal) {}

  public record ListWindows(UUID environmentId, UUID principalUserId) {}

  public record WindowList(List<EnvironmentIdeManagedWindowDTO> windows) {}

  public record BindingCommand(
      UUID environmentId,
      String viewId,
      EnvironmentIdeViewBindingDTO command,
      StudioPrincipal principal) {}

  public record AttachmentCommand(
      UUID environmentId,
      String viewId,
      String sessionId,
      String resourceId,
      EnvironmentIdeViewBindingDTO command,
      StudioPrincipal principal) {}

  public record CloseView(
      UUID environmentId,
      String viewId,
      EnvironmentIdeCloseViewDTO command,
      StudioPrincipal principal) {}

  public record Empty() {}

  public record ProofQuery(ConnectionIdentity identity, UUID browserSessionId) {}

  public record ProofReply(
      boolean present,
      ConnectionIdentity identity,
      UUID browserSessionId,
      UUID userId,
      IdeBrowserUse usage) {}
}
