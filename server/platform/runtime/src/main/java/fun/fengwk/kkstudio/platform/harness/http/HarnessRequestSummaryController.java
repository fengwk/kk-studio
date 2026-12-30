package fun.fengwk.kkstudio.platform.harness.http;

import static fun.fengwk.kkstudio.platform.harness.http.request.HarnessRequestIds.parseId;

import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.harness.access.HarnessVisibility;
import fun.fengwk.kkstudio.platform.harness.builtin.query.RequestSummaryService;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessProviderRequestPreviewDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessRequestSummaryDTO;

import java.util.Objects;

/** 已授权 Thread 与历史模型输出的只读请求摘要。 */
@RestController
@RequestMapping("/api/harness/builtin")
public class HarnessRequestSummaryController {

  private final RequestSummaryService requestSummaryService;
  private final HarnessVisibility visibility;

  public HarnessRequestSummaryController(
      RequestSummaryService requestSummaryService, HarnessVisibility visibility) {
    this.requestSummaryService =
        Objects.requireNonNull(requestSummaryService, "requestSummaryService");
    this.visibility = Objects.requireNonNull(visibility, "visibility");
  }

  @GetMapping("/threads/{threadId}/request-summary")
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public HarnessRequestSummaryDTO getThreadRequestSummary(
      @PathVariable("threadId") String threadIdText, StudioPrincipal principal) {
    Long threadId = parseId(threadIdText, "threadId");
    visibility.requireThread(principal, threadId);
    return requestSummaryService.getThreadRequestSummary(principal.userId(), threadId);
  }

  @GetMapping("/sessions/{sessionId}/entries/{entryId}/provider-request")
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public HarnessProviderRequestPreviewDTO getProviderRequest(
      @PathVariable("sessionId") String sessionIdText,
      @PathVariable("entryId") String entryIdText,
      StudioPrincipal principal) {
    Long sessionId = parseId(sessionIdText, "sessionId");
    Long entryId = parseId(entryIdText, "entryId");
    visibility.requireSession(principal, sessionId);
    return requestSummaryService.previewHistorical(principal.userId(), sessionId, entryId);
  }
}
