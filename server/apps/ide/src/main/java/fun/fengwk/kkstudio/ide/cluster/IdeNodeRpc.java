package fun.fengwk.kkstudio.ide.cluster;

import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeChangeDirectoryDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeCloseViewDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeManagedWindowDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeViewBindingDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeViewDTO;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.cluster.NodeRpc;

import java.util.List;
import java.util.UUID;

/** Typed IDE commands carried by authenticated node RPC. */
public final class IdeNodeRpc {

  private static final int METADATA_REQUEST_BYTES = 16 * 1024;
  private static final int METADATA_RESPONSE_BYTES = 64 * 1024;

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

  private IdeNodeRpc() {}

  public record OpenView(
      UUID environmentId, String viewId, IdeOpenViewCommand command, StudioPrincipal principal) {}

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
}
