package fun.fengwk.kkstudio.ide.http;

import jakarta.servlet.http.HttpServletRequest;
import lombok.AllArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.ide.cluster.IdeOwnerRouter;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeChangeDirectoryDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeCloseViewDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeOpenViewDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeViewBindingDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeViewDTO;
import fun.fengwk.kkstudio.ide.dto.IdeRecoveryRequestDTO;
import fun.fengwk.kkstudio.ide.dto.IdeRecoveryResponseDTO;
import fun.fengwk.kkstudio.ide.gateway.IdeGatewayOrigins;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioSessionDigest;

import java.util.UUID;

/**
 * Environment IDE 视图控制 API：把 Studio pane 的 view 生命周期翻译为对 Daemon 的 IDE 命令。
 *
 * <p>{@code OPEN_VIEW} 返回独立 IDE origin 上的 entryUrl；{@code CHANGE_DIRECTORY} 明确拒绝 dirty（由 Daemon
 * 判定）；{@code CLOSE_VIEW} 幂等清理该 view，不影响其它 view 或 Agent。 目录选择只发生在 VS Code 工作台内，Studio 不提供目录枚举 API。
 */
@AllArgsConstructor
@RequestMapping("/api/ide/environments/{environmentId}")
@RestController
public class EnvironmentIdeController {

  private final IdeOwnerRouter ideOwnerRouter;
  private final IdeGatewayOrigins ideGatewayOrigins;

  @PostMapping("/recovery")
  public IdeRecoveryResponseDTO recovery(
      @PathVariable String environmentId,
      @RequestAttribute(StudioBrowserSession.PRINCIPAL_ATTRIBUTE) StudioPrincipal principal,
      @RequestBody IdeRecoveryRequestDTO request) {
    return ideOwnerRouter.recovery(parseEnvironmentId(environmentId), request, principal);
  }

  @PutMapping("/views/{viewId}")
  public EnvironmentIdeViewDTO openView(
      @PathVariable String environmentId,
      @PathVariable String viewId,
      @RequestAttribute(StudioBrowserSession.PRINCIPAL_ATTRIBUTE) StudioPrincipal principal,
      @RequestBody EnvironmentIdeOpenViewDTO openRequest,
      HttpServletRequest request) {
    String studioOrigin = IdeGatewayOrigins.requestOrigin(request);
    String ideOrigin = ideGatewayOrigins.ideOrigin(request);
    if (ideOrigin == null) {
      throw DomainException.unavailable("IDE_ORIGIN_UNAVAILABLE", "IDE origin is unavailable");
    }
    StudioSessionDigest studioSessionDigest =
        StudioAccountService.sessionDigest(StudioBrowserSession.token(request));
    return ideOwnerRouter.openView(
        parseEnvironmentId(environmentId),
        viewId,
        openRequest,
        principal,
        studioSessionDigest,
        studioOrigin,
        ideOrigin);
  }

  @PutMapping("/views/{viewId}/directory")
  public EnvironmentIdeViewDTO changeDirectory(
      @PathVariable String environmentId,
      @PathVariable UUID viewId,
      @RequestAttribute(StudioBrowserSession.PRINCIPAL_ATTRIBUTE) StudioPrincipal principal,
      @RequestBody EnvironmentIdeChangeDirectoryDTO request) {
    return ideOwnerRouter.changeDirectory(
        parseEnvironmentId(environmentId), viewId.toString(), request, principal);
  }

  @PostMapping("/views/{viewId}/apply-mobile-layout")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void collapseMobile(
      @PathVariable String environmentId,
      @PathVariable UUID viewId,
      @RequestAttribute(StudioBrowserSession.PRINCIPAL_ATTRIBUTE) StudioPrincipal principal,
      @RequestBody EnvironmentIdeViewBindingDTO request) {
    ideOwnerRouter.collapseMobile(
        parseEnvironmentId(environmentId), viewId.toString(), request, principal);
  }

  @PostMapping("/views/{viewId}/close")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void closeView(
      @PathVariable String environmentId,
      @PathVariable UUID viewId,
      @RequestAttribute(StudioBrowserSession.PRINCIPAL_ATTRIBUTE) StudioPrincipal principal,
      @RequestBody EnvironmentIdeCloseViewDTO request) {
    ideOwnerRouter.closeView(
        parseEnvironmentId(environmentId), viewId.toString(), request, principal);
  }

  private static EnvironmentId parseEnvironmentId(String value) {
    try {
      return EnvironmentId.parse(value);
    } catch (IllegalArgumentException error) {
      throw DomainException.validation(
          "environmentId", "environmentId must be a positive decimal ID");
    }
  }
}
