package fun.fengwk.kkstudio.chatspace;

import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;

/** Execution-scoped {@code thread.branch} operation. */
@Component
public class ExecutionThreadBranchOperation extends ChatSpaceDelegationOperation {
  private static final Set<String> REQUIRED = Set.of("--key", "--at", "--name", "--message");

  ExecutionThreadBranchOperation(ChatSpaceDelegationService delegations, ObjectMapper json) {
    super(delegations, json);
  }

  @Override
  public String name() {
    return "thread.branch";
  }

  @Override
  protected Object invoke(Execution execution, List<String> args, BooleanSupplier authorized) {
    Long thread = DelegationFlags.thread(args);
    Map<String, String> flags =
        DelegationFlags.parse(args.subList(1, args.size()), REQUIRED, Set.of());
    return delegations.threadBranch(
        execution,
        new ChatSpaceDelegationService.Branch(
            DelegationFlags.uuid(flags, "--key"),
            thread,
            DelegationFlags.text(flags, "--name"),
            DelegationFlags.text(flags, "--message"),
            DelegationFlags.id(flags, "--at")),
        authorized);
  }
}
