package fun.fengwk.kkstudio.chatspace;

import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/** Execution-scoped {@code thread.branch} operation. */
@Component
public class ExecutionThreadBranchOperation extends ChatSpaceDelegationOperation {
  private static final Set<String> REQUIRED =
      Set.of("--key", "--thread", "--agent", "--title", "--message", "--use-current-files");
  private static final Set<String> OPTIONAL = Set.of("--head", "--entry");

  ExecutionThreadBranchOperation(ChatSpaceDelegationService delegations, ObjectMapper json) {
    super(delegations, json);
  }

  @Override
  public String name() {
    return "thread.branch";
  }

  @Override
  protected Object invoke(Execution execution, List<String> args, BooleanSupplier authorized) {
    Map<String, String> flags = DelegationFlags.parse(args, REQUIRED, OPTIONAL);
    UUID head = DelegationFlags.optionalUuid(flags, "--head");
    UUID entry = DelegationFlags.optionalUuid(flags, "--entry");
    if ((head == null) == (entry == null)) {
      throw new IllegalArgumentException("Exactly one of --head or --entry is required");
    }
    String useCurrent = flags.get("--use-current-files");
    if (!"true".equals(useCurrent) && !"false".equals(useCurrent)) {
      throw new IllegalArgumentException("--use-current-files must be true or false");
    }
    return delegations.threadBranch(
        execution,
        new ChatSpaceDelegationService.Branch(
            DelegationFlags.uuid(flags, "--key"),
            DelegationFlags.uuid(flags, "--thread"),
            DelegationFlags.uuid(flags, "--agent"),
            DelegationFlags.text(flags, "--title"),
            DelegationFlags.text(flags, "--message"),
            head,
            entry,
            Boolean.parseBoolean(useCurrent)));
  }
}
