package fun.fengwk.kkstudio.ide.cluster;

import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeChangeDirectoryDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeCloseViewDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeViewBindingDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeViewDTO;
import fun.fengwk.kkstudio.ide.dto.IdeRecoveryRequestDTO;
import fun.fengwk.kkstudio.ide.dto.IdeRecoveryResponseDTO;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.cluster.NodeRpc;

/** Typed IDE commands carried by authenticated node RPC. */
public final class IdeNodeRpc {

  private static final int METADATA_REQUEST_BYTES = 16 * 1024;
  // A valid directory adds up to 4096 four-byte UTF-8 code points to the JSON metadata.
  private static final int DIRECTORY_REQUEST_BYTES = METADATA_REQUEST_BYTES + 4096 * 4;
  private static final int METADATA_RESPONSE_BYTES = 64 * 1024;

  public static final NodeRpc.Procedure<OpenView, EnvironmentIdeViewDTO> OPEN_VIEW =
      new NodeRpc.Procedure<>(
          "ide.open-view",
          OpenView.class,
          EnvironmentIdeViewDTO.class,
          DIRECTORY_REQUEST_BYTES,
          METADATA_RESPONSE_BYTES);
  public static final NodeRpc.Procedure<ChangeDirectory, EnvironmentIdeViewDTO> CHANGE_DIRECTORY =
      new NodeRpc.Procedure<>(
          "ide.change-directory",
          ChangeDirectory.class,
          EnvironmentIdeViewDTO.class,
          DIRECTORY_REQUEST_BYTES,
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

  public record Recovery(
      Long environmentId, IdeRecoveryRequestDTO command, StudioPrincipal principal) {}

  public static final NodeRpc.Procedure<Recovery, IdeRecoveryResponseDTO> RECOVERY =
      new NodeRpc.Procedure<>(
          "ide.recovery",
          Recovery.class,
          IdeRecoveryResponseDTO.class,
          METADATA_REQUEST_BYTES,
          512 * 1024);

  private IdeNodeRpc() {}

  public record OpenView(
      Long environmentId, String viewId, IdeOpenViewCommand command, StudioPrincipal principal) {}

  public record ChangeDirectory(
      Long environmentId,
      String viewId,
      EnvironmentIdeChangeDirectoryDTO command,
      StudioPrincipal principal) {}

  public record BindingCommand(
      Long environmentId,
      String viewId,
      EnvironmentIdeViewBindingDTO command,
      StudioPrincipal principal) {}

  public record CloseView(
      Long environmentId,
      String viewId,
      EnvironmentIdeCloseViewDTO command,
      StudioPrincipal principal) {}

  public record Empty() {}
}
