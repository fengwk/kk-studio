package fun.fengwk.kkstudio.platform.orchestration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionCall;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionIdentity;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.daemon.server.ExecutionCallHandler;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations.ExecutionRequest;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

class ExecutionInvocationDispatchTest {
  @Test
  void forwardsEachInvocationIdToTheAdmittedOperation() {
    var active = new Execution(2L, 3L, 4L, 4L, 5L, 6L, 7L, "/work", 8L);
    var requests = new ArrayList<ExecutionRequest>();
    var result = ExecutionResult.newBuilder().setResultJson("{}").build();
    var operation =
        new ExecutionOperations.Operation() {
          @Override
          public String name() {
            return "mcp.call";
          }

          @Override
          public ExecutionResult execute(ExecutionRequest request) {
            requests.add(request);
            return result;
          }
        };
    ExecutionCallHandler handler =
        new ExecutionOperations(
            ExecutionTestRequests.grants("COLLABORATE"),
            id -> id.equals(1L) ? Optional.of(active) : Optional.empty(),
            List.of(operation));
    var call =
        ExecutionCall.newBuilder()
            .setExecution(
                ExecutionIdentity.newBuilder().setExecutionId(1L).setControlId(2L).setCwd("/work"))
            .setOperation("mcp.call")
            .addAllArgs(List.of("user:fixture", "--tool", "fixture", "--text", "hello"))
            .build();
    var ids =
        List.of("11111111-2222-4333-8444-555555555555", "11111111-2222-4333-8444-555555555556");
    for (String id : ids) {
      assertSame(result, handler.handle(EnvironmentId.of(7L), id, call));
    }
    assertEquals(ids, requests.stream().map(ExecutionRequest::invocationId).toList());
  }
}
