package fun.fengwk.kkstudio.chatspace;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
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
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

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
  private final ChatSpaceSchedules schedules;
  private final ObjectMapper json;
  private final TransactionTemplate writes;

  ExecutionScheduleOperations(
      ChatSpaceSchedules schedules, ObjectMapper json, PlatformTransactionManager transactions) {
    this.schedules = schedules;
    this.json = json;
    writes = new TransactionTemplate(transactions);
    writes.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
  }

  @Bean
  Operation scheduleList() {
    return new Command(
        "schedule.list",
        false,
        false,
        Set.of(),
        Set.of("--from", "--limit"),
        (e, id, f) -> {
          long limit = DecimalLongs.parsePositive(f.getOrDefault("--limit", "20"), "limit");
          if (limit > 100) {
            throw new IllegalArgumentException();
          }
          Long from = optionalId(f, "--from");
          var rows =
              schedules.list(e.actor(), e.space()).stream()
                  .filter(s -> from == null || s.id() > from)
                  .limit(limit + 1)
                  .toList();
          if (rows.size() <= limit) {
            return Map.of("items", rows);
          }
          return Map.of(
              "items", rows.subList(0, (int) limit), "nextFrom", rows.get((int) limit - 1).id());
        });
  }

  @Bean
  Operation scheduleInfo() {
    return new Command(
        "schedule.info",
        true,
        false,
        Set.of(),
        Set.of(),
        (e, id, f) -> schedules.info(e.actor(), e.space(), id));
  }

  @Bean
  Operation scheduleCreate() {
    return new Command(
        "schedule.create",
        false,
        true,
        Set.of("--key", "--title", "--message", "--trigger", "--time-zone", "--agent", "--target"),
        Set.of("--enabled", "--thread", "--parent", "--environment", "--workspace-mode", "--cwd"),
        (e, id, f) -> {
          boolean enabled =
              switch (f.getOrDefault("--enabled", "true")) {
                case "true" -> true;
                case "false" -> false;
                default -> throw new IllegalArgumentException();
              };
          return schedules.create(
              e.actor(),
              e.space(),
              ChatSpaceInput.uuid(f.get("--key")),
              new ChatSpaceScheduleDraftDTO(
                  f.get("--title"),
                  f.get("--message"),
                  enabled,
                  trigger(f),
                  f.get("--time-zone"),
                  optionalId(f, "--agent"),
                  target(f)));
        });
  }

  @Bean
  Operation scheduleModify() {
    return new Command(
        "schedule.modify",
        true,
        true,
        VERSION,
        EDIT,
        (e, id, f) -> {
          if (f.size() == 1) {
            throw new IllegalArgumentException();
          }
          return schedules.patch(
              e.actor(),
              e.space(),
              id,
              new ChatSpaceSchedulePatchDTO(
                  f.get("--expect-version"),
                  f.get("--title"),
                  f.get("--message"),
                  null,
                  trigger(f),
                  f.get("--time-zone"),
                  optionalId(f, "--agent"),
                  target(f)));
        });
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
        true,
        VERSION,
        Set.of(),
        (e, id, f) ->
            schedules.patch(
                e.actor(),
                e.space(),
                id,
                new ChatSpaceSchedulePatchDTO(
                    f.get("--expect-version"), null, null, enabled, null, null, null, null)));
  }

  @Bean
  Operation scheduleRemove() {
    return new Command(
        "schedule.remove",
        true,
        true,
        VERSION,
        Set.of(),
        (e, id, f) -> {
          schedules.delete(
              e.actor(), e.space(), id, ChatSpaceInput.version(f.get("--expect-version")));
          return Map.of("id", id);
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
    Object apply(Execution execution, Long id, Map<String, String> flags);
  }

  private final class Command implements Operation {
    private final String name;
    private final boolean subject;
    private final boolean write;
    private final Set<String> required;
    private final Set<String> optional;
    private final Action action;

    Command(
        String name,
        boolean subject,
        boolean write,
        Set<String> required,
        Set<String> optional,
        Action action) {
      this.name = name;
      this.subject = subject;
      this.write = write;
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
        if (!authorized.getAsBoolean()) {
          return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_FORBIDDEN);
        }
        // A wait on membership, target or schedule locks can outlive the execution handle.
        Supplier<ExecutionResult> checked =
            () -> {
              Object result = action.apply(execution, id, flags);
              if (!authorized.getAsBoolean()) {
                throw DomainException.forbidden(
                    "SOURCE_EXECUTION_ENDED", "Source execution is no longer authorized");
              }
              return ExecutionOperations.success(json, result);
            };
        return write ? writes.execute(status -> checked.get()) : checked.get();
      } catch (DomainException failure) {
        return ExecutionOperations.failure(
            switch (failure.code()) {
              case VALIDATION -> ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS;
              case NOT_FOUND, FORBIDDEN, UNAUTHORIZED -> ExecutionErrorCode.EXECUTION_FORBIDDEN;
              case UNAVAILABLE, UPSTREAM_FAILED -> ExecutionErrorCode.EXECUTION_UNAVAILABLE;
              default -> ExecutionErrorCode.EXECUTION_FAILED;
            });
      } catch (IllegalArgumentException invalid) {
        return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS);
      }
    }
  }
}
