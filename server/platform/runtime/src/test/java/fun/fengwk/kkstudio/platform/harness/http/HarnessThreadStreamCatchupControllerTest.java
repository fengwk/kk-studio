package fun.fengwk.kkstudio.platform.harness.http;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.harness.builtin.realtime.HarnessStreamCatchupService;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadStreamCatchupDTO;

class HarnessThreadStreamCatchupControllerTest {

  @Test
  void forwardsAuthenticatedPrincipalAndCatchupRequest() {
    HarnessStreamCatchupService service = mock(HarnessStreamCatchupService.class);
    HarnessThreadStreamCatchupController controller =
        new HarnessThreadStreamCatchupController(service);
    StudioPrincipal principal = new StudioPrincipal(Long.valueOf(1L), StudioRole.USER);
    Long threadId = 2L;
    Long invocationId = 3L;
    HarnessThreadStreamCatchupDTO request = new HarnessThreadStreamCatchupDTO();
    request.setInvocationId(invocationId.toString());
    request.setAttempt(4);

    controller.catchUp(threadId.toString(), request, principal);

    verify(service).catchUp(principal, threadId, invocationId, 4);
  }
}
