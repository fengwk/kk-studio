package fun.fengwk.kkstudio.platform.harness.local;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.JsonNodeFactory;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessToolApprovalDTO;

import java.util.UUID;

class LocalInteractionControllerTest {

  @Test
  void rejectsInvalidPathIdsBeforeCallingService() {
    var service = mock(LocalInteractionService.class);
    var controller = new LocalInteractionController(service);
    var actor = new StudioPrincipal(1L, StudioRole.USER);
    var key = new UUID(0, 1);
    var answer =
        new LocalInteractionController.AnswerRequest(
            key, "question-1", JsonNodeFactory.instance.objectNode());
    var decision =
        new LocalInteractionController.DecisionRequest(
            key, HarnessToolApprovalDTO.Decision.ALLOW, null);

    var invalidThread =
        assertThrows(DomainException.class, () -> controller.answer("0257", "258", answer, actor));
    assertEquals(DomainErrorCode.VALIDATION, invalidThread.code());
    assertEquals("threadId must be a canonical positive decimal: 0257", invalidThread.getMessage());

    var invalidRun =
        assertThrows(
            DomainException.class,
            () -> controller.decide("257", "9223372036854775808", "approval-1", decision, actor));
    assertEquals(DomainErrorCode.VALIDATION, invalidRun.code());
    assertEquals("runId exceeds long range: 9223372036854775808", invalidRun.getMessage());
    verifyNoInteractions(service);
  }
}
