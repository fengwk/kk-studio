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
  private static final Set<String> REQUIRED = Set.of("--thread", "--sequence");

  ExecutionThreadWaitOperation(ChatSpaceDelegationService delegations, ObjectMapper json) {
    super(delegations, json);
  }

  @Override
  public String name() {
    return "thread.wait";
  }

  @Override
  protected Object invoke(Execution execution, List<String> args, BooleanSupplier authorized) {
    Map<String, String> flags = DelegationFlags.parse(args, REQUIRED, Set.of("--timeout"));
    long timeout =
        flags.containsKey("--timeout")
            ? DelegationFlags.timeoutSeconds(flags, "--timeout")
            : DEFAULT_TIMEOUT_SECONDS;
    if (timeout > ChatSpaceDelegationService.MAX_WAIT_SECONDS) {
      throw new IllegalArgumentException("--timeout must be between 0 and 15 seconds");
    }
    return delegations.threadWait(
        execution,
        new ChatSpaceDelegationService.Wait(
            DelegationFlags.uuid(flags, "--thread"),
            DelegationFlags.positiveLong(flags, "--sequence"),
            timeout),
        authorized);
  }
}
