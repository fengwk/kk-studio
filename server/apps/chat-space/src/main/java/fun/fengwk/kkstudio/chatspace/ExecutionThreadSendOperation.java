package fun.fengwk.kkstudio.chatspace;

import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/** Execution-scoped {@code thread.send} operation (start or append, never both). */
@Component
public class ExecutionThreadSendOperation extends ChatSpaceDelegationOperation {
  private static final Set<String> REQUIRED = Set.of("--key", "--thread", "--message");
  private static final Set<String> OPTIONAL = Set.of("--head", "--agent", "--control");

  ExecutionThreadSendOperation(ChatSpaceDelegationService delegations, ObjectMapper json) {
    super(delegations, json);
  }

  @Override
  public String name() {
    return "thread.send";
  }

  @Override
  protected Object invoke(Execution execution, List<String> args, BooleanSupplier authorized) {
    Map<String, String> flags = DelegationFlags.parse(args, REQUIRED, OPTIONAL);
    UUID head = DelegationFlags.optionalUuid(flags, "--head");
    UUID agent = DelegationFlags.optionalUuid(flags, "--agent");
    UUID control = DelegationFlags.optionalUuid(flags, "--control");
    boolean start = head != null && agent != null && control == null;
    boolean append = control != null && head == null && agent == null;
    if (!start && !append) {
      throw new IllegalArgumentException("Require (--head and --agent) or --control");
    }
    return delegations.threadSend(
        execution,
        new ChatSpaceDelegationService.Send(
            DelegationFlags.uuid(flags, "--key"),
            DelegationFlags.uuid(flags, "--thread"),
            DelegationFlags.text(flags, "--message"),
            head,
            agent,
            control));
  }
}
