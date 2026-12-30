package fun.fengwk.kkstudio.platform.harness.http;

import static fun.fengwk.kkstudio.platform.harness.HarnessTestIds.nextTestId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.thread.CompactThreadCommand;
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

class HarnessThreadCompactionGuardTest {
  @Test
  void occupiedThreadRejectsActiveCompactionAfterAuthorizationAndBeforeRuntime() {
    Long actorId = nextTestId();
    Long threadId = nextTestId();
    Long controlId = nextTestId();
    HarnessRuntime runtime = mock(HarnessRuntime.class);
    HarnessTurnAuthorization authorization = mock(HarnessTurnAuthorization.class);
    ThreadOperationAdmission admission = mock(ThreadOperationAdmission.class);
    TurnIdentity active = mock(TurnIdentity.class);
    when(active.controlId()).thenReturn(controlId);
    when(runtime.findActiveTurn(threadId)).thenReturn(Optional.of(active));
    when(runtime.findRootThreadId(threadId)).thenReturn(Optional.of(threadId));
    PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    when(transactions.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
    doThrow(DomainException.conflict("WORKSPACE_OPERATION_CONFLICT", "occupied"))
        .when(admission)
        .requireFree(threadId);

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
            admission);

    DomainException error =
        assertThrows(
            DomainException.class,
            () ->
                service.compact(
                    new StudioPrincipal(actorId, StudioRole.USER),
                    new HarnessRuntimeRequestMapper.ManualCompactionTarget(
                        threadId, null, controlId)));

    assertEquals("WORKSPACE_OPERATION_CONFLICT", error.reason());
    var order = inOrder(authorization, admission);
    order.verify(authorization).lockActive(actorId, threadId, active);
    order.verify(admission).requireFree(threadId);
    verify(runtime, never()).compactThread(any(CompactThreadCommand.Active.class));
  }
}
