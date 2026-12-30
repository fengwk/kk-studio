package fun.fengwk.kkstudio.chatspace;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceScheduleDraftDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceSchedulePatchDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceScheduleTargetDTO;
import fun.fengwk.kkstudio.chatspace.dto.ScheduleTriggerDTO;
import fun.fengwk.kkstudio.chatspace.schedule.ScheduleTargetType;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.json.StrictJson;
import fun.fengwk.kkstudio.common.number.DecimalLongs;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.daemon.protocol.PluginTransfer;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations.Operation;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BooleanSupplier;

@Configuration(proxyBeanMethods = false)
class ExecutionScheduleOperations {
  private static final StrictJson TRIGGERS =
      StrictJson.create(
          builder -> builder.disable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES));
  private static final Set<String> VERSION = Set.of("--expect-version");
  private static final Set<String> EDIT =
      Set.of(
          "--title",
          "--message",
          "--trigger",
          "--time-zone",
          "--agent",
          "--target",
          "--thread",
          "--environment",
          "--workspace-mode",
          "--cwd",
          "--parent");
  private final ObjectMapper json;
  private final ExecutionTransactions transactions;

  ExecutionScheduleOperations(ExecutionTransactions transactions, ObjectMapper json) {
    this.json = json;
    this.transactions = transactions;
  }

  private ExecutionResult success(Object value) {
    return ExecutionOperations.success(json, value);
  }

  @Bean
  Operation scheduleList() {
    return new Command(
        "schedule.list",
        false,
        Set.of(),
        Set.of("--from", "--limit"),
        (scope, id, f) ->
            scope.list(
                () -> page(f),
                page ->
                    success(
                        page.nextFrom() == null
                            ? Map.of("items", page.items())
                            : Map.of("items", page.items(), "nextFrom", page.nextFrom()))));
  }

  private static ExecutionTransactions.SchedulePageRequest page(Map<String, String> f) {
    long limit = DecimalLongs.parsePositive(f.getOrDefault("--limit", "20"), "limit");
    if (limit > 100) {
      throw new IllegalArgumentException();
    }
    return new ExecutionTransactions.SchedulePageRequest(optionalId(f, "--from"), (int) limit);
  }

  @Bean
  Operation scheduleInfo() {
    return new Command(
        "schedule.info", true, Set.of(), Set.of(), (scope, id, f) -> scope.info(id, this::success));
  }

  @Bean
  Operation scheduleCreate() {
    return new Command(
        "schedule.create",
        false,
        Set.of("--key", "--title", "--message", "--trigger", "--time-zone", "--agent", "--target"),
        Set.of("--enabled", "--thread", "--parent", "--environment", "--workspace-mode", "--cwd"),
        (scope, id, f) -> scope.create(() -> creation(f), this::success));
  }

  private static ExecutionTransactions.ScheduleCreation creation(Map<String, String> f) {
    boolean enabled =
        switch (f.getOrDefault("--enabled", "true")) {
          case "true" -> true;
          case "false" -> false;
          default -> throw new IllegalArgumentException();
        };
    return new ExecutionTransactions.ScheduleCreation(
        ChatSpaceInput.uuid(f.get("--key")),
        new ChatSpaceScheduleDraftDTO(
            f.get("--title"),
            f.get("--message"),
            enabled,
            trigger(f),
            f.get("--time-zone"),
            optionalId(f, "--agent"),
            target(f)));
  }

  @Bean
  Operation scheduleModify() {
    return new Command(
        "schedule.modify",
        true,
        VERSION,
        EDIT,
        (scope, id, f) -> scope.patch(id, () -> patch(f), this::success));
  }

  private static ChatSpaceSchedulePatchDTO patch(Map<String, String> f) {
    if (f.size() == 1) {
      throw new IllegalArgumentException();
    }
    return new ChatSpaceSchedulePatchDTO(
        f.get("--expect-version"),
        f.get("--title"),
        f.get("--message"),
        null,
        trigger(f),
        f.get("--time-zone"),
        optionalId(f, "--agent"),
        target(f));
  }

  @Bean
  Operation scheduleEnable() {
    return toggle("schedule.enable", true);
  }

  @Bean
  Operation scheduleDisable() {
    return toggle("schedule.disable", false);
  }

  private Operation toggle(String name, boolean enabled) {
    return new Command(
        name,
        true,
        VERSION,
        Set.of(),
        (scope, id, f) ->
            scope.patch(
                id,
                () ->
                    new ChatSpaceSchedulePatchDTO(
                        f.get("--expect-version"), null, null, enabled, null, null, null, null),
                this::success));
  }

  @Bean
  Operation scheduleRemove() {
    return new Command(
        "schedule.remove",
        true,
        VERSION,
        Set.of(),
        (scope, id, f) ->
            scope.remove(
                id,
                () -> ChatSpaceInput.version(f.get("--expect-version")),
                removed -> success(Map.of("id", removed))));
  }

  private static Long optionalId(Map<String, String> flags, String key) {
    return flags.containsKey(key) ? DecimalLongs.parsePositive(flags.get(key), key) : null;
  }

  private static ScheduleTriggerDTO trigger(Map<String, String> flags) {
    if (!flags.containsKey("--trigger")) {
      return null;
    }
    var trigger =
        TRIGGERS.read(flags.get("--trigger"), ScheduleTriggerDTO.class, "schedule trigger");
    if (trigger == null) {
      throw new IllegalArgumentException();
    }
    return trigger;
  }

  private static ChatSpaceScheduleTargetDTO target(Map<String, String> flags) {
    if (!flags.containsKey("--target")) {
      if (List.of("--thread", "--parent", "--environment", "--workspace-mode", "--cwd").stream()
          .anyMatch(flags::containsKey)) {
        throw new IllegalArgumentException();
      }
      return null;
    }
    var type = ScheduleTargetType.valueOf(flags.get("--target"));
    if (type != ScheduleTargetType.NEW_SESSION && flags.containsKey("--parent")) {
      throw new IllegalArgumentException();
    }
    String mode = flags.get("--workspace-mode");
    return new ChatSpaceScheduleTargetDTO(
        type,
        optionalId(flags, "--thread"),
        "root".equals(flags.get("--parent")) ? null : optionalId(flags, "--parent"),
        optionalId(flags, "--environment"),
        flags.get("--cwd"),
        mode == null ? null : WorkspaceMode.valueOf(mode));
  }

  private interface Action {
    Optional<ExecutionResult> apply(
        ExecutionTransactions.Schedules scope, Long id, Map<String, String> flags);
  }

  private final class Command implements Operation {
    private final String name;
    private final boolean subject;
    private final Set<String> required;
    private final Set<String> optional;
    private final Action action;

    Command(
        String name, boolean subject, Set<String> required, Set<String> optional, Action action) {
      this.name = name;
      this.subject = subject;
      this.required = required;
      this.optional = optional;
      this.action = action;
    }

    @Override
    public String name() {
      return name;
    }

    @Override
    public ExecutionResult execute(Execution execution, List<String> args) {
      return run(execution, args, () -> true);
    }

    @Override
    public ExecutionResult execute(
        Execution execution,
        List<String> args,
        String operationId,
        Long executionId,
        PluginTransfer transfer,
        BooleanSupplier authorized) {
      if (transfer != null) {
        return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS);
      }
      return run(execution, args, authorized);
    }

    private ExecutionResult run(
        Execution execution, List<String> args, BooleanSupplier authorized) {
      try {
        if (subject && args.isEmpty()) {
          throw new IllegalArgumentException();
        }
        Long id = subject ? DecimalLongs.parsePositive(args.getFirst(), "schedule") : null;
        var flags =
            DelegationFlags.parse(
                subject ? args.subList(1, args.size()) : args, required, optional);
        return action
            .apply(transactions.schedules(execution, authorized), id, flags)
            .orElseGet(() -> ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_FORBIDDEN));
      } catch (DomainException failure) {
        return ExecutionOperations.businessFailure(failure, args);
      } catch (IllegalArgumentException invalid) {
        return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS);
      }
    }
  }
}
