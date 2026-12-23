package fun.fengwk.kkstudio.platform.harness.http;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.dto.StudioRole;
import fun.fengwk.kkstudio.platform.harness.builtin.realtime.HarnessStreamCatchupService;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadStreamCatchupDTO;

import java.util.UUID;

class HarnessThreadStreamCatchupControllerTest {

  @Test
  void forwardsAuthenticatedPrincipalAndCatchupRequest() {
    HarnessStreamCatchupService service = mock(HarnessStreamCatchupService.class);
    HarnessThreadStreamCatchupController controller =
        new HarnessThreadStreamCatchupController(service);
    StudioPrincipal principal = new StudioPrincipal(new UUID(0L, 1L), "alice", StudioRole.USER);
    UUID threadId = new UUID(0L, 2L);
    UUID invocationId = new UUID(0L, 3L);
    HarnessThreadStreamCatchupDTO request = new HarnessThreadStreamCatchupDTO();
    request.setInvocationId(invocationId);
    request.setAttempt(4);

    controller.catchUp(threadId, request, principal);

    verify(service).catchUp(principal, threadId, invocationId, 4);
  }
}
