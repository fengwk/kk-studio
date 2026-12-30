package fun.fengwk.kkstudio.platform.harness.local;

import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessToolApprovalDTO;
import fun.fengwk.kkstudio.platform.harness.http.HarnessRuntimeRequestMapper;

import java.util.UUID;

/** Authenticated HTTP boundary for native Local questions and approvals. */
@RestController
@RequestMapping("/api/harness/threads/{threadId}/local-turns/{runId}")
public class LocalInteractionController {
  private final LocalInteractionService service;

  public LocalInteractionController(LocalInteractionService service) {
    this.service = service;
  }

  @PostMapping("/question")
  public LocalAnswerReceiptDTO answer(
      @PathVariable("threadId") String threadIdText,
      @PathVariable("runId") String runIdText,
      @RequestBody AnswerRequest request,
      StudioPrincipal actor) {
    Long threadId = HarnessRuntimeRequestMapper.parseId(threadIdText, "threadId");
    Long runId = HarnessRuntimeRequestMapper.parseId(runIdText, "runId");
    return service.answer(
        actor, threadId, runId, request.requestId(), request.questionId(), request.answer());
  }

  @PutMapping("/approvals/{approvalId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void decide(
      @PathVariable("threadId") String threadIdText,
      @PathVariable("runId") String runIdText,
      @PathVariable String approvalId,
      @RequestBody DecisionRequest request,
      StudioPrincipal actor) {
    Long threadId = HarnessRuntimeRequestMapper.parseId(threadIdText, "threadId");
    Long runId = HarnessRuntimeRequestMapper.parseId(runIdText, "runId");
    if (request.decision() == null) {
      throw DomainException.validation("decision", "decision is required");
    }
    service.decide(
        actor,
        threadId,
        runId,
        approvalId,
        request.decisionId(),
        request.decision() == HarnessToolApprovalDTO.Decision.ALLOW,
        request.reason());
  }

  public record DecisionRequest(
      UUID decisionId, HarnessToolApprovalDTO.Decision decision, @Nullable String reason) {}

  public record AnswerRequest(UUID requestId, String questionId, JsonNode answer) {}
}
