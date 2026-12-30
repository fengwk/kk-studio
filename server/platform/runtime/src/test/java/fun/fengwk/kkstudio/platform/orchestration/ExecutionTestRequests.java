package fun.fengwk.kkstudio.platform.orchestration;

import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import fun.fengwk.kkstudio.platform.catalog.definition.AgentShareService;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations.ExecutionRequest;

import java.util.List;

public final class ExecutionTestRequests {
  private ExecutionTestRequests() {}

  public static AgentShareService grants(String... permissions) {
    var service = mock(AgentShareService.class);
    when(service.effectiveCliPermissions(anyLong(), anyLong(), eq(true)))
        .thenReturn(List.of(permissions));
    return service;
  }

  static ExecutionRequest admitted(Execution execution, List<String> args) {
    return new ExecutionRequest(
        execution, OrchestrationTestIds.nextId(), args, null, null, () -> true);
  }
}
