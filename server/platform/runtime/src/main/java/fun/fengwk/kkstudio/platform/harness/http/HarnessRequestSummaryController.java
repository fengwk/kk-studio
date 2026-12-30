package fun.fengwk.kkstudio.platform.harness.http;

import static fun.fengwk.kkstudio.platform.harness.http.request.HarnessRequestIds.parseId;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.harness.builtin.query.RequestSummaryService;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessProviderRequestPreviewDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessRequestSummaryDTO;

import java.util.Objects;

/** 已授权 Thread 与历史模型输出的只读请求摘要。 */
@RestController
@RequestMapping("/api/harness/builtin")
public class HarnessRequestSummaryController {

  private final RequestSummaryService requestSummaryService;

  public HarnessRequestSummaryController(RequestSummaryService requestSummaryService) {
    this.requestSummaryService =
        Objects.requireNonNull(requestSummaryService, "requestSummaryService");
  }

  @GetMapping("/threads/{threadId}/request-summary")
  public HarnessRequestSummaryDTO getThreadRequestSummary(
      @PathVariable("threadId") String threadIdText, StudioPrincipal principal) {
    Long threadId = parseId(threadIdText, "threadId");
    return requestSummaryService.getThreadRequestSummary(principal, threadId);
  }

  @GetMapping("/sessions/{sessionId}/entries/{entryId}/provider-request")
  public HarnessProviderRequestPreviewDTO getProviderRequest(
      @PathVariable("sessionId") String sessionIdText,
      @PathVariable("entryId") String entryIdText,
      StudioPrincipal principal) {
    Long sessionId = parseId(sessionIdText, "sessionId");
    Long entryId = parseId(entryIdText, "entryId");
    return requestSummaryService.previewHistorical(principal, sessionId, entryId);
  }
}
