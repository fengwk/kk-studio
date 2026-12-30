package fun.fengwk.kkstudio.chatspace;

import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;

/** Execution-scoped {@code session.fork} operation. */
@Component
public class ExecutionSessionForkOperation extends ChatSpaceDelegationOperation {
  private static final Set<String> REQUIRED =
      Set.of("--key", "--at", "--environment", "--title", "--workspace-mode");
  private static final Set<String> OPTIONAL = Set.of("--cwd", "--parent");

  ExecutionSessionForkOperation(ChatSpaceDelegationService delegations, ObjectMapper json) {
    super(delegations, json);
  }

  @Override
  public String name() {
    return "session.fork";
  }

  @Override
  protected Object invoke(Execution execution, List<String> args, BooleanSupplier authorized) {
    Long thread = DelegationFlags.thread(args);
    Map<String, String> flags =
        DelegationFlags.parse(args.subList(1, args.size()), REQUIRED, OPTIONAL);
    String cwd = flags.get("--cwd");
    WorkspaceMode mode = WorkspaceMode.valueOf(flags.get("--workspace-mode"));
    return delegations.sessionFork(
        execution,
        new ChatSpaceDelegationService.SessionFork(
            DelegationFlags.uuid(flags, "--key"),
            thread,
            DelegationFlags.id(flags, "--at"),
            DelegationFlags.id(flags, "--environment"),
            DelegationFlags.text(flags, "--title"),
            DelegationFlags.parent(flags),
            mode,
            cwd),
        authorized);
  }
}
