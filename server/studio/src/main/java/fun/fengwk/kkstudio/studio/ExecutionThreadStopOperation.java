package fun.fengwk.kkstudio.studio;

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
  private static final Set<String> REQUIRED = Set.of("--key", "--control");

  ExecutionThreadStopOperation(ChatSpaceDelegationService delegations, ObjectMapper json) {
    super(delegations, json);
  }

  @Override
  public String name() {
    return "thread.stop";
  }

  @Override
  protected Object invoke(Execution execution, List<String> args, BooleanSupplier authorized) {
    Long thread = DelegationFlags.thread(args);
    Map<String, String> flags =
        DelegationFlags.parse(args.subList(1, args.size()), REQUIRED, Set.of());
    return delegations.threadStop(
        execution,
        new ChatSpaceDelegationService.Stop(
            DelegationFlags.uuid(flags, "--key"), thread, DelegationFlags.id(flags, "--control")),
        authorized);
  }
}
