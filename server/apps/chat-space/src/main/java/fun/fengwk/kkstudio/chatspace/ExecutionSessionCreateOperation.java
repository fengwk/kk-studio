package fun.fengwk.kkstudio.chatspace;

import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;

/** Execution-scoped {@code session.create} operation. */
@Component
public class ExecutionSessionCreateOperation extends ChatSpaceDelegationOperation {
  private static final Set<String> REQUIRED =
      Set.of("--key", "--agent", "--environment", "--title", "--message", "--workspace-mode");
  private static final Set<String> OPTIONAL = Set.of("--cwd");

  ExecutionSessionCreateOperation(ChatSpaceDelegationService delegations, ObjectMapper json) {
    super(delegations, json);
  }

  @Override
  public String name() {
    return "session.create";
  }

  @Override
  protected Object invoke(Execution execution, List<String> args, BooleanSupplier authorized) {
    Map<String, String> flags = DelegationFlags.parse(args, REQUIRED, OPTIONAL);
    String cwd = flags.containsKey("--cwd") ? flags.get("--cwd") : null;
    WorkspaceMode mode = WorkspaceMode.valueOf(flags.get("--workspace-mode"));
    return delegations.sessionCreate(
        execution,
        new ChatSpaceDelegationService.SessionCreate(
            DelegationFlags.uuid(flags, "--key"),
            DelegationFlags.uuid(flags, "--agent"),
            DelegationFlags.uuid(flags, "--environment"),
            DelegationFlags.text(flags, "--title"),
            DelegationFlags.text(flags, "--message"),
            mode,
            cwd == null || cwd.isEmpty() ? null : cwd));
  }
}
