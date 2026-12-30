package fun.fengwk.kkstudio.studio;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.json.StrictJson;
import fun.fengwk.kkstudio.common.number.DecimalLongs;
import fun.fengwk.kkstudio.platform.account.CliConfirmations;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations.ExecutionRequest;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations.Operation;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceScheduleDraftDTO;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceSchedulePatchDTO;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceScheduleTargetDTO;
import fun.fengwk.kkstudio.studio.dto.ScheduleTriggerDTO;
import fun.fengwk.kkstudio.studio.schedule.ScheduleTargetType;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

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
          "--space",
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
  Operation scheduleRun(ChatSpaceScheduleDispatcher dispatcher) {
    return new Command(
        "schedule.run",
        true,
        Set.of("--key"),
        Set.of(),
        (scope, id, f) ->
            scope.run(id, () -> ChatSpaceInput.uuid(f.get("--key")), dispatcher, this::success));
  }

  @Bean
  Operation scheduleHistory() {
    return new Command(
        "schedule.history",
        true,
        Set.of(),
        Set.of("--from", "--limit"),
        (scope, id, f) ->
            scope.history(
                id,
                () -> page(f),
                page ->
                    success(
                        page.olderCursor() == null
                            ? Map.of("items", page.items())
                            : Map.of("items", page.items(), "nextFrom", page.olderCursor()))));
  }

  @Bean
  Operation scheduleCreate() {
    return new Command(
        "schedule.create",
        false,
        Set.of("--key", "--title", "--message", "--trigger", "--time-zone", "--agent", "--target"),
        Set.of(
            "--enabled",
            "--space",
            "--thread",
            "--parent",
            "--environment",
            "--workspace-mode",
            "--cwd"),
        (scope, id, f) -> scope.create(() -> creation(f, scope.space()), this::success));
  }

  private static ExecutionTransactions.ScheduleCreation creation(
      Map<String, String> f, Long space) {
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
            target(f, space)));
  }

  @Bean
  Operation scheduleModify() {
    return new Command(
        "schedule.modify",
        true,
        VERSION,
        EDIT,
        (scope, id, f) -> scope.patch(id, () -> patch(f, scope.space()), this::success));
  }

  private static ChatSpaceSchedulePatchDTO patch(Map<String, String> f, Long space) {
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
        target(f, space));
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
  Operation scheduleRemove(CliConfirmations confirmations) {
    return new Command(
        "schedule.remove",
        true,
        VERSION,
        Set.of("--confirmation"),
        (scope, id, f) -> {
          String confirmation = null;
          if (f.containsKey("--confirmation")) {
            if (!"--expect-version".equals(f.keySet().iterator().next())) {
              throw new IllegalArgumentException();
            }
            confirmation = DelegationFlags.uuid(f, "--confirmation").toString();
          }
          return scope.remove(
              id,
              () -> ChatSpaceInput.version(f.get("--expect-version")),
              confirmations,
              confirmation,
              this::success,
              removed -> success(Map.of("id", removed)));
        });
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

  private static ChatSpaceScheduleTargetDTO target(Map<String, String> flags, Long space) {
    if (!flags.containsKey("--target")) {
      if (List.of("--space", "--thread", "--parent", "--environment", "--workspace-mode", "--cwd")
          .stream()
          .anyMatch(flags::containsKey)) {
        throw new IllegalArgumentException();
      }
      return null;
    }
    var type = ScheduleTargetType.valueOf(flags.get("--target"));
    if (type != ScheduleTargetType.NEW_SESSION
        && (flags.containsKey("--parent") || flags.containsKey("--space"))) {
      throw new IllegalArgumentException();
    }
    String mode = flags.get("--workspace-mode");
    return new ChatSpaceScheduleTargetDTO(
        type,
        type != ScheduleTargetType.NEW_SESSION
            ? null
            : flags.containsKey("--space") ? optionalId(flags, "--space") : space,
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
    public ExecutionResult execute(ExecutionRequest input) {
      var args = input.args();
      try {
        if (subject && args.isEmpty()) {
          throw new IllegalArgumentException();
        }
        Long id = subject ? DecimalLongs.parsePositive(args.getFirst(), "schedule") : null;
        var flags =
            DelegationFlags.parse(
                subject ? args.subList(1, args.size()) : args, required, optional);
        return action
            .apply(transactions.schedules(input), id, flags)
            .orElseGet(() -> ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_FORBIDDEN));
      } catch (DomainException failure) {
        return ExecutionOperations.businessFailure(failure, args);
      } catch (IllegalArgumentException invalid) {
        return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS);
      }
    }
  }
}
