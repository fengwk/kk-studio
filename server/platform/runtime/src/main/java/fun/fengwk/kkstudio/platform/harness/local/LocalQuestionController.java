package fun.fengwk.kkstudio.platform.harness.local;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.platform.account.StudioPrincipal;

import java.util.UUID;

/** Authenticated HTTP boundary for native Local questions. */
@RestController
@RequestMapping("/api/harness/threads/{threadId}/local-turns/{runId}/question")
public class LocalQuestionController {
  private final LocalQuestionService service;

  public LocalQuestionController(LocalQuestionService service) {
    this.service = service;
  }

  @GetMapping
  public JsonNode get(
      @PathVariable UUID threadId, @PathVariable UUID runId, StudioPrincipal actor) {
    return service.get(actor, threadId, runId);
  }

  @PostMapping
  public LocalAnswerReceiptDTO answer(
      @PathVariable UUID threadId,
      @PathVariable UUID runId,
      @RequestBody AnswerRequest request,
      StudioPrincipal actor) {
    return service.answer(
        actor, threadId, runId, request.requestId(), request.questionId(), request.answer());
  }

  public record AnswerRequest(UUID requestId, String questionId, JsonNode answer) {}
}
