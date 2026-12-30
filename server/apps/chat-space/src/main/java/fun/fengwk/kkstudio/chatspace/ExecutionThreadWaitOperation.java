package fun.fengwk.kkstudio.chatspace;

import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;

/** Execution-scoped {@code thread.wait} operation. */
@Component
public class ExecutionThreadWaitOperation extends ChatSpaceDelegationOperation {
  private static final long DEFAULT_TIMEOUT_SECONDS = 10;
  private static final Set<String> REQUIRED = Set.of("--key");

  ExecutionThreadWaitOperation(ChatSpaceDelegationService delegations, ObjectMapper json) {
    super(delegations, json);
  }

  @Override
  public String name() {
    return "thread.wait";
  }

  @Override
  protected Object invoke(Execution execution, List<String> args, BooleanSupplier authorized) {
    Long thread = DelegationFlags.thread(args);
    Map<String, String> flags =
        DelegationFlags.parse(args.subList(1, args.size()), REQUIRED, Set.of("--timeout"));
    long timeout =
        flags.containsKey("--timeout")
            ? DelegationFlags.timeoutSeconds(flags, "--timeout")
            : DEFAULT_TIMEOUT_SECONDS;
    return delegations.threadWait(
        execution,
        new ChatSpaceDelegationService.Wait(thread, DelegationFlags.uuid(flags, "--key"), timeout),
        authorized);
  }
}
