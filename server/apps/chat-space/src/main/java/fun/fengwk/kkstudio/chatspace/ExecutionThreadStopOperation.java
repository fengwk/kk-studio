package fun.fengwk.kkstudio.chatspace;

import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;

/** Execution-scoped {@code thread.stop} operation. */
@Component
public class ExecutionThreadStopOperation extends ChatSpaceDelegationOperation {
  private static final Set<String> REQUIRED = Set.of("--key", "--thread", "--control");

  ExecutionThreadStopOperation(ChatSpaceDelegationService delegations, ObjectMapper json) {
    super(delegations, json);
  }

  @Override
  public String name() {
    return "thread.stop";
  }

  @Override
  protected Object invoke(Execution execution, List<String> args, BooleanSupplier authorized) {
    Map<String, String> flags = DelegationFlags.parse(args, REQUIRED, Set.of());
    return delegations.threadStop(
        execution,
        new ChatSpaceDelegationService.Stop(
            DelegationFlags.uuid(flags, "--key"),
            DelegationFlags.uuid(flags, "--thread"),
            DelegationFlags.uuid(flags, "--control")));
  }
}
