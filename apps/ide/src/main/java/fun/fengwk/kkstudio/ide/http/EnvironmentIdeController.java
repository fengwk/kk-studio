package fun.fengwk.kkstudio.ide.http;

import lombok.AllArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.ide.cluster.IdeOwnerRouter;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeChangeDirectoryDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeCloseViewDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeManagedWindowDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeOpenViewDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeReadViewDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeViewBindingDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeViewDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeViewSnapshotDTO;
import fun.fengwk.kkstudio.ide.view.IdeUuids;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;

import java.util.List;
import java.util.UUID;

/**
 * Environment IDE 视图控制 API：把 Studio pane 的 view 生命周期翻译为对 Daemon 的 IDE 命令。
 *
 * <p>{@code OPEN_VIEW} 返回受控的同源 entryUrl；{@code CHANGE_DIRECTORY} 明确拒绝 dirty（由 Daemon 判定）； {@code
 * FOCUS_TERMINAL} 只新建/显示人工终端，不模拟输入；{@code CLOSE_VIEW} 幂等清理该 view，不影响其它 view 或 Agent。 目录选择只发生在 VS
 * Code 工作台内，Studio 不提供目录枚举 API。
 */
@AllArgsConstructor
@RequestMapping("/api/ide/environments/{environmentId}")
@RestController
public class EnvironmentIdeController {

  private final IdeOwnerRouter ideOwnerRouter;

  @PutMapping("/views/{viewId}")
  public EnvironmentIdeViewDTO openView(
      @PathVariable UUID environmentId,
      @PathVariable String viewId,
      @RequestAttribute(StudioBrowserSession.PRINCIPAL_ATTRIBUTE) StudioPrincipal principal,
      @RequestBody EnvironmentIdeOpenViewDTO request) {
    return ideOwnerRouter.openView(EnvironmentId.of(environmentId), viewId, request, principal);
  }

  @GetMapping("/views")
  public List<EnvironmentIdeManagedWindowDTO> listManagedWindows(
      @PathVariable UUID environmentId,
      @RequestAttribute(StudioBrowserSession.PRINCIPAL_ATTRIBUTE) StudioPrincipal principal) {
    return ideOwnerRouter.listManagedWindows(EnvironmentId.of(environmentId), principal);
  }

  @GetMapping("/views/{viewId}")
  public EnvironmentIdeViewSnapshotDTO readView(
      @PathVariable UUID environmentId,
      @PathVariable UUID viewId,
      @RequestAttribute(StudioBrowserSession.PRINCIPAL_ATTRIBUTE) StudioPrincipal principal,
      @RequestParam("browserSessionId") UUID browserSessionId,
      @RequestParam("eventNodeId") UUID eventNodeId,
      @RequestParam("connectionId") UUID connectionId,
      @RequestParam("claimId") UUID claimId,
      @RequestParam(value = "expectedDaemonInstanceId", required = false)
          String expectedDaemonInstanceId) {
    EnvironmentIdeReadViewDTO request = new EnvironmentIdeReadViewDTO();
    request.setBrowserSessionId(browserSessionId.toString());
    request.setEventNodeId(eventNodeId.toString());
    request.setConnectionId(connectionId.toString());
    request.setClaimId(claimId.toString());
    request.setExpectedDaemonInstanceId(expectedDaemonInstanceId);
    return ideOwnerRouter.readView(
        EnvironmentId.of(environmentId), viewId.toString(), request, principal);
  }

  @PutMapping("/views/{viewId}/directory")
  public EnvironmentIdeViewDTO changeDirectory(
      @PathVariable UUID environmentId,
      @PathVariable UUID viewId,
      @RequestAttribute(StudioBrowserSession.PRINCIPAL_ATTRIBUTE) StudioPrincipal principal,
      @RequestBody EnvironmentIdeChangeDirectoryDTO request) {
    return ideOwnerRouter.changeDirectory(
        EnvironmentId.of(environmentId), viewId.toString(), request, principal);
  }

  @PostMapping("/views/{viewId}/focus-terminal")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void focusTerminal(
      @PathVariable UUID environmentId,
      @PathVariable UUID viewId,
      @RequestAttribute(StudioBrowserSession.PRINCIPAL_ATTRIBUTE) StudioPrincipal principal,
      @RequestBody EnvironmentIdeViewBindingDTO request) {
    ideOwnerRouter.focusTerminal(
        EnvironmentId.of(environmentId), viewId.toString(), request, principal);
  }

  @PostMapping("/views/{viewId}/attachments/{sessionId}/{resourceId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void openAttachment(
      @PathVariable String environmentId,
      @PathVariable String viewId,
      @PathVariable String sessionId,
      @PathVariable String resourceId,
      @RequestAttribute(StudioBrowserSession.PRINCIPAL_ATTRIBUTE) StudioPrincipal principal,
      @RequestBody EnvironmentIdeViewBindingDTO request) {
    UUID parsedEnvironmentId = IdeUuids.requireInput(environmentId, "environmentId");
    ideOwnerRouter.openAttachment(
        EnvironmentId.of(parsedEnvironmentId), viewId, sessionId, resourceId, principal, request);
  }

  @PostMapping("/views/{viewId}/apply-mobile-layout")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void collapseMobile(
      @PathVariable UUID environmentId,
      @PathVariable UUID viewId,
      @RequestAttribute(StudioBrowserSession.PRINCIPAL_ATTRIBUTE) StudioPrincipal principal,
      @RequestBody EnvironmentIdeViewBindingDTO request) {
    ideOwnerRouter.collapseMobile(
        EnvironmentId.of(environmentId), viewId.toString(), request, principal);
  }

  @PostMapping("/views/{viewId}/close")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void closeView(
      @PathVariable UUID environmentId,
      @PathVariable UUID viewId,
      @RequestAttribute(StudioBrowserSession.PRINCIPAL_ATTRIBUTE) StudioPrincipal principal,
      @RequestBody EnvironmentIdeCloseViewDTO request) {
    ideOwnerRouter.closeView(
        EnvironmentId.of(environmentId), viewId.toString(), request, principal);
  }
}
