package fun.fengwk.kkstudio.platform.harness.http;

import static fun.fengwk.kkstudio.platform.harness.HarnessTestIds.nextTestId;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.TurnStopCommand;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntimeReader;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.harness.access.HarnessTurnAuthorization;
import fun.fengwk.kkstudio.platform.harness.access.HarnessVisibility;
import fun.fengwk.kkstudio.platform.harness.access.ThreadOperationAdmission;
import fun.fengwk.kkstudio.platform.harness.local.LocalRuntimeCapabilityProjection;
import fun.fengwk.kkstudio.platform.harness.local.LocalSubagentQuery;
import fun.fengwk.kkstudio.platform.harness.response.HarnessResponseCatalog;
import fun.fengwk.kkstudio.platform.harness.store.HarnessThreadTreeActorQuery;
import fun.fengwk.kkstudio.platform.harness.thread.query.EnvironmentWaitProjectionService;
import fun.fengwk.kkstudio.platform.harness.thread.query.UsageCostProjectionService;

import java.util.Optional;
import java.util.UUID;

class HarnessThreadStopTest {
  @Test
  void authorizesOnPublicRootButKeepsExactChildCommandAndControl() {
    var actor = new StudioPrincipal(nextTestId(), StudioRole.USER);
    Long rootId = nextTestId();
    Long childId = nextTestId();
    Long controlId = nextTestId();
    var command = new TurnStopCommand(childId, actor.userId(), controlId, UUID.randomUUID(), 7L);
    var target = mock(TurnIdentity.class);
    var runtime = mock(HarnessRuntime.class);
    var authorization = mock(HarnessTurnAuthorization.class);
    var transactions = mock(PlatformTransactionManager.class);
    when(transactions.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
    when(runtime.requireThreadTurnIdentity(childId, controlId)).thenReturn(target);
    when(runtime.findRootThreadId(childId)).thenReturn(Optional.of(rootId));
    var stale = DomainException.conflict("STALE_VERSION", "child version changed");
    when(runtime.stopTurn(command)).thenThrow(stale);
    var service =
        new HarnessThreadService(
            runtime,
            mock(UsageCostProjectionService.class),
            mock(EnvironmentWaitProjectionService.class),
            mock(HarnessThreadTreeActorQuery.class),
            mock(HarnessVisibility.class),
            authorization,
            mock(AgentRuntimeReader.class),
            mock(HarnessResponseCatalog.class),
            mock(HarnessTurnSubmissionService.class),
            mock(LocalRuntimeCapabilityProjection.class),
            mock(EnvironmentHostQueries.class),
            mock(LocalSubagentQuery.class),
            transactions,
            mock(ThreadOperationAdmission.class));

    assertSame(stale, assertThrows(DomainException.class, () -> service.stop(actor, command)));
    var order = inOrder(runtime, authorization);
    order.verify(runtime).requireThreadTurnIdentity(childId, controlId);
    order.verify(runtime).findRootThreadId(childId);
    order.verify(authorization).lockActiveForStop(actor.userId(), rootId, target);
    order.verify(runtime).stopTurn(command);
  }
}
