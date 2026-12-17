package fun.fengwk.kkstudio.platform.harness.http;

import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.harness.builtin.query.ProviderRequestPreviewService;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessProviderRequestPreviewDTO;
import fun.fengwk.kkstudio.platform.orchestration.HarnessVisibility;

import java.util.Objects;
import java.util.UUID;

/** 历史模型输出的请求摘要；从可见账本读取，不构造 Provider 请求。 */
@RestController
@RequestMapping("/api/harness/builtin/sessions")
public class HarnessProviderRequestController {

  private final ProviderRequestPreviewService previewService;
  private final HarnessVisibility visibility;

  public HarnessProviderRequestController(
      ProviderRequestPreviewService previewService, HarnessVisibility visibility) {
    this.previewService = Objects.requireNonNull(previewService, "previewService");
    this.visibility = Objects.requireNonNull(visibility, "visibility");
  }

  @GetMapping("/{sessionId}/entries/{entryId}/provider-request")
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public HarnessProviderRequestPreviewDTO getProviderRequest(
      @PathVariable UUID sessionId, @PathVariable UUID entryId, StudioPrincipal principal) {
    visibility.requireSession(principal, sessionId);
    return previewService.previewHistorical(principal.userId(), sessionId, entryId);
  }
}
