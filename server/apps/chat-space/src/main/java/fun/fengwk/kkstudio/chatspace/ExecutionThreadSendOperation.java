package fun.fengwk.kkstudio.chatspace;

import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.number.DecimalLongs;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;

/** Execution-scoped {@code thread.send} operation (start or append, never both). */
@Component
public class ExecutionThreadSendOperation extends ChatSpaceDelegationOperation {
  private static final Set<String> REQUIRED = Set.of("--key", "--message");
  private static final Set<String> OPTIONAL =
      Set.of("--head", "--agent", "--control", "--model", "--attachments");

  ExecutionThreadSendOperation(ChatSpaceDelegationService delegations, ObjectMapper json) {
    super(delegations, json);
  }

  @Override
  public String name() {
    return "thread.send";
  }

  @Override
  protected Object invoke(Execution execution, List<String> args, BooleanSupplier authorized) {
    Long thread = DelegationFlags.thread(args);
    Map<String, String> flags =
        DelegationFlags.parse(args.subList(1, args.size()), REQUIRED, OPTIONAL);
    Long head = DelegationFlags.optionalId(flags, "--head");
    Long agent = DelegationFlags.optionalId(flags, "--agent");
    Long control = DelegationFlags.optionalId(flags, "--control");
    boolean start = head != null && agent != null && control == null;
    boolean append =
        control != null && head == null && agent == null && !flags.containsKey("--model");
    if (!start && !append) {
      throw new IllegalArgumentException("Require (--head and --agent) or --control");
    }
    return delegations.threadSend(
        execution,
        new ChatSpaceDelegationService.Send(
            DelegationFlags.uuid(flags, "--key"),
            thread,
            DelegationFlags.text(flags, "--message"),
            head,
            agent,
            control,
            flags.containsKey("--model") ? DelegationFlags.text(flags, "--model") : null,
            flags.containsKey("--attachments")
                ? Arrays.stream(flags.get("--attachments").split(",", -1))
                    .map(value -> DecimalLongs.parsePositive(value, "attachments"))
                    .toList()
                : List.of()),
        authorized);
  }
}
