package fun.fengwk.kkstudio.platform.orchestration.thread;

import org.springframework.beans.factory.ObjectProvider;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.number.DecimalLongs;
import fun.fengwk.kkstudio.harness.api.ManualCompactionAvailability.DisabledReason;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.access.HarnessThreadExecutionAccess;
import fun.fengwk.kkstudio.platform.harness.access.HarnessThreadExecutionAccess.Target;
import fun.fengwk.kkstudio.platform.harness.http.HarnessThreadService;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Wire grammar and bounded responses for the six public Thread control/settings adapters. */
abstract class ExecutionThreadOperation implements ExecutionOperations.Operation {
  static final int MAX_RESULT_BYTES = 64 * 1024;
  private final String name;
  private final List<Option> options;
  private final ObjectProvider<HarnessThreadService> threads;
  private final HarnessThreadExecutionAccess access;
  private final ObjectMapper json;

  ExecutionThreadOperation(
      String name,
      ObjectProvider<HarnessThreadService> threads,
      HarnessThreadExecutionAccess access,
      ObjectMapper json,
      Option... options) {
    this.name = name;
    this.threads = threads;
    this.access = access;
    this.json = json;
    this.options = List.of(options);
  }

  enum Option {
    HEAD("--head"),
    EXECUTION("--execution"),
    CONTROL("--control"),
    JOB("--job"),
    ENABLED("--enabled"),
    EXPECT_VERSION("--expect-version");

    private final String flag;

    Option(String flag) {
      this.flag = flag;
    }

    void validate(String text) {
      switch (this) {
        case ENABLED -> {
          if (!"true".equals(text) && !"false".equals(text)) {
            throw new IllegalArgumentException("invalid boolean");
          }
        }
        case EXPECT_VERSION -> DecimalLongs.parseNonNegative(text, flag);
        default -> DecimalLongs.parsePositive(text, flag);
      }
    }
  }

  record Arguments(Long threadId, Map<Option, String> options) {
    Long number(Option option) {
      return Long.valueOf(options.get(option));
    }

    boolean enabled() {
      return "true".equals(options.get(Option.ENABLED));
    }
  }

  @Override
  public final String name() {
    return name;
  }

  final HarnessThreadService threads() {
    return threads.getObject();
  }

  @Override
  public final ExecutionResult execute(Execution execution, List<String> args) {
    // This path has no exact source execution generation to revalidate.
    return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_FORBIDDEN);
  }

  @Override
  public final ExecutionResult execute(
      Execution execution, Long executionId, List<String> args, String invocationId) {
    Arguments input;
    try {
      input = parse(execution, args);
    } catch (IllegalArgumentException invalid) {
      return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS);
    }
    if (executionId == null || executionId <= 0) {
      return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_FORBIDDEN);
    }
    Target target = access.target(execution, executionId, input.threadId());
    try {
      var result = ExecutionOperations.success(json, invoke(target, input));
      if (options.isEmpty()) {
        // Do not return a captured projection after the turn or target visibility was revoked.
        target.requireCurrent();
      }
      if (result.getResultJson().getBytes(StandardCharsets.UTF_8).length > MAX_RESULT_BYTES) {
        return issue("RESULT_TOO_LARGE", "Thread result exceeds the CLI response limit");
      }
      return result;
    } catch (DomainException failure) {
      return failure(failure);
    }
  }

  abstract Object invoke(Target target, Arguments args);

  private Arguments parse(Execution execution, List<String> args) {
    if (options.isEmpty() && args.isEmpty()) {
      return new Arguments(execution.rootThread(), Map.of());
    }
    if (args.size() != 1 + 2 * options.size()) {
      throw new IllegalArgumentException("invalid Thread arguments");
    }
    Long thread = DecimalLongs.parsePositive(args.getFirst(), "thread");
    var values = new HashMap<Option, String>();
    for (int i = 1; i < args.size(); i += 2) {
      String flag = args.get(i);
      var option =
          options.stream()
              .filter(key -> key.flag.equals(flag))
              .findFirst()
              .orElseThrow(() -> new IllegalArgumentException("unknown Thread option"));
      String value = args.get(i + 1);
      if (values.putIfAbsent(option, value) != null) {
        throw new IllegalArgumentException("duplicate Thread option");
      }
      option.validate(value);
    }
    return new Arguments(thread, values);
  }

  private ExecutionResult failure(DomainException failure) {
    String reason = failure.reason();
    if ("YOLO_ENABLE_REQUIRES_USER".equals(reason)) {
      return issue(reason, "Enable YOLO from the Web UI");
    }
    if ("TURN_AUTHORIZATION_CHANGED".equals(reason)) {
      return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_FORBIDDEN);
    }
    if ("MANUAL_COMPACTION_UNAVAILABLE".equals(reason)) {
      String message = "Manual compaction is unavailable for this thread";
      for (var disabled : DisabledReason.values()) {
        if (disabled.name().equals(failure.getMessage())) {
          return ExecutionOperations.success(
              json, Map.of("code", reason, "message", message, "disabledReason", disabled.name()));
        }
      }
      return issue(reason, message);
    }
    String code = reason != null ? reason : failure.code().name();
    return switch (failure.code()) {
      case NOT_FOUND, FORBIDDEN, UNAUTHORIZED -> ExecutionOperations.failure(
          ExecutionErrorCode.EXECUTION_FORBIDDEN);
      case VALIDATION -> ExecutionOperations.failure(
          ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS);
      default -> issue(
          code,
          switch (code) {
            case "TURN_TARGET_INACTIVE" -> "The specified turn is no longer active";
            case "TURN_HEAD_CHANGED" -> "The thread head no longer matches";
            case "STALE_VERSION", "VERSION_CONFLICT" -> "The thread version no longer matches";
            default -> "Thread operation rejected";
          });
    };
  }

  private ExecutionResult issue(String code, String message) {
    // kk-cli already recognizes code + message as a business failure, not a success payload.
    return ExecutionOperations.success(json, Map.of("code", code, "message", message));
  }
}
