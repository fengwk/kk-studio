package fun.fengwk.kkstudio.platform.harness.http;

import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessTurnReceiptDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessTurnSubmissionDTO;

@RestController
@RequestMapping("/api/harness/threads/{threadId}/turns")
public class HarnessTurnController {
  private final HarnessTurnSubmissionService service;

  public HarnessTurnController(HarnessTurnSubmissionService service) {
    this.service = service;
  }

  @PostMapping
  public HarnessTurnReceiptDTO submit(
      @PathVariable String threadId,
      @RequestHeader("Idempotency-Key") String key,
      @RequestBody HarnessTurnSubmissionDTO request,
      StudioPrincipal actor) {
    var input = HarnessRuntimeRequestMapper.toTurnSubmission(threadId, key, request);
    var receipt = service.submit(actor.userId(), input);
    return new HarnessTurnReceiptDTO(
        receipt.sessionId().toString(),
        receipt.threadId().toString(),
        receipt.commandSequence(),
        receipt.controlId().toString());
  }
}
