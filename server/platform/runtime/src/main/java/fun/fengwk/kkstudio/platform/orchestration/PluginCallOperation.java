package fun.fengwk.kkstudio.platform.orchestration;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.resource.ResourceRef;
import fun.fengwk.kkstudio.common.schema.ArraySchema;
import fun.fengwk.kkstudio.common.schema.EnumSchema;
import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.common.schema.SchemaElement;
import fun.fengwk.kkstudio.common.schema.StringSchema;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.daemon.protocol.PluginTransfer;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.orchestration.PluginTransferLedger.Binding;
import fun.fengwk.kkstudio.platform.orchestration.PluginTransferLedger.Entry;
import fun.fengwk.kkstudio.platform.orchestration.PluginTransferLedger.Phase;
import fun.fengwk.kkstudio.platform.plugin.PluginRegistry;
import fun.fengwk.kkstudio.platform.plugin.PluginTool;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogRuntime;
import fun.fengwk.kkstudio.platform.pluginhost.resource.PluginExecutionStorage;
import fun.fengwk.kkstudio.platform.pluginhost.resource.PluginResourceScope;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;

/** Executes an actor-owned tool with one lease and a verified operation-scoped resource set. */
@Slf4j
@Component
final class PluginCallOperation implements ExecutionOperations.Operation {
  private static final int MAX_LOGGED_FRAMES = 32;

  private final PluginCatalogRuntime runtime;
  private final PluginRegistry plugins;
  private final ObjectMapper json;
  private final PluginExecutionStorage storage;
  private final PluginTransferLedger transfers;

  PluginCallOperation(
      PluginCatalogRuntime runtime,
      PluginRegistry plugins,
      ObjectMapper json,
      PluginExecutionStorage storage) {
    this.runtime = runtime;
    this.plugins = plugins;
    this.json = json;
    this.storage = storage;
    this.transfers = new PluginTransferLedger(storage);
  }

  @PreDestroy
  void stop() {
    transfers.stop();
  }

  @Override
  public String name() {
    return "plugin.call";
  }

  @Override
  public ExecutionResult execute(Execution execution, List<String> args) {
    return execute(execution, args, null);
  }

  @Override
  public ExecutionResult execute(Execution execution, List<String> args, String operationId) {
    return execute(execution, args, operationId, null, null, () -> true);
  }

  @Override
  public ExecutionResult execute(
      Execution execution,
      List<String> args,
      String invocationId,
      Long executionId,
      PluginTransfer transfer,
      BooleanSupplier authorized) {
    if (args.isEmpty()) {
      return invalid();
    }
    String target = args.getFirst();
    var parameters = args.subList(1, args.size());
    if (transfer == null) {
      String requestId = invocationId == null ? UUID.randomUUID().toString() : invocationId;
      return withTool(
          execution,
          target,
          (pluginId, tool) ->
              invoke(pluginId, tool, execution, parameters, requestId, null, authorized).result());
    }
    var operation = UUID.fromString(transfer.getOperationId());
    var binding = new Binding(executionId, execution, target);
    return switch (transfer.getPhase()) {
      case PLUGIN_TRANSFER_RESERVE -> withTool(
          execution,
          target,
          (pluginId, tool) ->
              reserve(operation, binding, tool.definition().inputSchema(), parameters));
      case PLUGIN_TRANSFER_INVOKE -> invokeTransfer(operation, binding, parameters, authorized);
      case PLUGIN_TRANSFER_ABORT -> abort(operation, binding);
      case PLUGIN_TRANSFER_STATUS -> status(operation, binding);
      default -> invalid();
    };
  }

  private ExecutionResult reserve(
      UUID operation, Binding binding, InputSchema schema, List<String> args) {
    var files = new ArrayList<FileArgument>();
    var keys = new LinkedHashSet<String>();
    try {
      if (args.isEmpty() || args.size() > 32) {
        return invalid();
      }
      for (String arg : args) {
        FileArgument file =
            json.readerFor(FileArgument.class)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .readValue(arg);
        if (file == null || !keys.add(file.key()) || !isFileArgument(schema, file.key())) {
          return invalid();
        }
        files.add(file);
      }
    } catch (JacksonException failure) {
      return invalid();
    }
    var entry = transfers.begin(operation, binding);
    if (entry == null) {
      return issue("plugin transfer is unavailable");
    }
    try {
      var signed = new ArrayList<Map<String, Object>>();
      for (var file : files) {
        var upload = storage.reserve(file.name(), file.mediaType(), file.size(), file.sha256());
        entry.uploads.put(file.key(), upload.id());
        var ticket = new LinkedHashMap<String, Object>();
        ticket.put("key", file.key());
        ticket.put("url", upload.url());
        ticket.put("headers", upload.headers());
        signed.add(ticket);
      }
      var response = success(Map.of("uploads", signed));
      synchronized (entry) {
        entry.phase = Phase.RESERVED;
      }
      return response;
    } catch (RuntimeException failure) {
      var result = issue("plugin file reservation failed");
      transfers.settle(entry, result, false);
      return result;
    }
  }

  private ExecutionResult invokeTransfer(
      UUID operation, Binding binding, List<String> args, BooleanSupplier authorized) {
    var entry = transfers.find(operation, binding);
    if (entry == null) {
      return unknown();
    }
    synchronized (entry) {
      if (entry.phase != Phase.RESERVED) {
        return entry.receipt == null ? unknown() : entry.receipt;
      }
      entry.phase = Phase.RUNNING;
    }
    boolean[] retain = {false};
    var result =
        withTool(
            binding.execution(),
            binding.target(),
            (pluginId, tool) -> {
              Outcome outcome =
                  invoke(
                      pluginId,
                      tool,
                      binding.execution(),
                      args,
                      operation.toString(),
                      entry,
                      authorized);
              retain[0] = outcome.unknown();
              return outcome.result();
            });
    transfers.settle(entry, result, retain[0]);
    return result;
  }

  private ExecutionResult abort(UUID operation, Binding binding) {
    var entry = transfers.find(operation, binding);
    if (entry == null) {
      return success(Map.of());
    }
    synchronized (entry) {
      if (entry.phase != Phase.RESERVED) {
        return success(Map.of());
      }
      entry.phase = Phase.SETTLED;
    }
    transfers.settle(entry, issue("plugin transfer was cancelled"), false);
    return success(Map.of());
  }

  private ExecutionResult status(UUID operation, Binding binding) {
    var entry = transfers.find(operation, binding);
    if (entry != null) {
      synchronized (entry) {
        if (entry.receipt != null) {
          return entry.receipt;
        }
      }
    }
    return unknown();
  }

  private Outcome invoke(
      String pluginId,
      PluginTool tool,
      Execution execution,
      List<String> args,
      String operationId,
      Entry transfer,
      BooleanSupplier authorized) {
    Map<String, Long> uploads = transfer == null ? Map.of() : transfer.uploads;
    var inputIds = new LinkedHashSet<Long>();
    String arguments;
    try {
      var schema = tool.definition().inputSchema();
      var values = parseArguments(args, schema);
      for (String key : uploads.keySet()) {
        if (!isFileArgument(schema, key) || values.containsKey(key)) {
          return new Outcome(invalid(), false);
        }
      }
      for (var upload : uploads.entrySet()) {
        storage.verify(upload.getValue());
        inputIds.add(upload.getValue());
        String uri = ResourceRef.blobUploadUri(upload.getValue());
        values.put(
            upload.getKey(),
            schema.properties().get(upload.getKey()) instanceof ArraySchema ? List.of(uri) : uri);
      }
      arguments = json.writeValueAsString(values);
    } catch (IllegalArgumentException | JacksonException failure) {
      return new Outcome(invalid(), false);
    } catch (RuntimeException failure) {
      return new Outcome(issue("plugin file verification failed"), false);
    }
    if (!authorized.getAsBoolean()) {
      return new Outcome(
          ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_FORBIDDEN), false);
    }
    boolean unknown = false;
    try (var scope = PluginResourceScope.enter(execution.session(), inputIds)) {
      try {
        PluginTool.Result result;
        try {
          result =
              tool.execute(new PluginTool.Request(operationId, arguments, execution.session()));
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          unknown = true;
          logToolFailure(pluginId, tool, operationId, interrupted);
          return new Outcome(unknown(), true);
        } catch (RuntimeException failure) {
          unknown = true;
          logToolFailure(pluginId, tool, operationId, failure);
          return new Outcome(unknown(), true);
        }
        if (!authorized.getAsBoolean()) {
          return new Outcome(
              ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_FORBIDDEN), false);
        }
        return new Outcome(
            success(
                Map.of(
                    "contents",
                    storage.project(execution.session(), result),
                    "error",
                    result.error())),
            false);
      } catch (RuntimeException failure) {
        return new Outcome(issue("plugin result could not be materialized"), false);
      } finally {
        if (transfer != null) {
          // Hand over ownership before settlement publishes the receipt or makes the entry
          // sweepable.
          transfer.stagedOutputs.addAll(scope.stagedOutputIds());
        } else if (!unknown) {
          scope.stagedOutputIds().forEach(transfers::release);
        }
      }
    }
  }

  /** Logs code locations only: exception messages and causes may carry arguments or credentials. */
  private static void logToolFailure(
      String pluginId, PluginTool tool, String operationId, Exception failure) {
    var frames =
        Arrays.stream(failure.getStackTrace())
            .takeWhile(frame -> !PluginCallOperation.class.getName().equals(frame.getClassName()))
            .limit(MAX_LOGGED_FRAMES)
            .map(
                frame ->
                    frame.getClassName()
                        + "."
                        + frame.getMethodName()
                        + ":"
                        + frame.getLineNumber())
            .toList();
    log.warn(
        "plugin tool threw; pluginId={} tool={} operationId={} errorType={} stack={}",
        pluginId,
        tool.definition().name(),
        operationId,
        failure.getClass().getName(),
        frames);
  }

  private ExecutionResult withTool(
      Execution execution, String target, BiFunction<String, PluginTool, ExecutionResult> action) {
    String pluginId =
        plugins.plugins().stream()
            .map(plugin -> plugin.descriptor().pluginId())
            .filter(id -> target.startsWith(id + "."))
            .max(Comparator.comparingInt(String::length))
            .orElse(null);
    if (pluginId == null) {
      return issue("Plugin tool not found");
    }
    String toolName = target.substring(pluginId.length() + 1);
    try (var lease = runtime.acquire(execution.actor(), pluginId)) {
      return lease.snapshot().pluginTools(pluginId).stream()
          .filter(candidate -> candidate.definition().name().equals(toolName))
          .findFirst()
          .map(tool -> action.apply(pluginId, tool))
          .orElseGet(() -> issue("Plugin tool not found"));
    } catch (DomainException error) {
      return error.code() == DomainErrorCode.NOT_FOUND
          ? issue("Plugin tool not found")
          : ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_FAILED);
    } catch (RuntimeException error) {
      return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_FAILED);
    }
  }

  private static boolean isFileArgument(InputSchema schema, String key) {
    if (key == null || key.isBlank()) {
      return false;
    }
    var element = schema.properties().get(key);
    return element != null && !(element instanceof StringSchema || element instanceof EnumSchema);
  }

  private Map<String, Object> parseArguments(List<String> args, InputSchema schema) {
    if (args.size() == 2 && "--args".equals(args.getFirst())) {
      Map<String, Object> values =
          json.readerFor(Map.class)
              .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
              .readValue(args.get(1));
      if (values == null) {
        throw new IllegalArgumentException("arguments must be an object");
      }
      return values;
    }
    Map<String, Object> values = new LinkedHashMap<>();
    for (String argument : args) {
      int delimiter = argument.indexOf('=');
      if (delimiter <= 0) {
        throw new IllegalArgumentException("argument must be key=value");
      }
      String key = argument.substring(0, delimiter);
      if (values.containsKey(key)) {
        throw new IllegalArgumentException("duplicate argument");
      }
      values.put(
          key, convertCliScalar(argument.substring(delimiter + 1), schema.properties().get(key)));
    }
    return values;
  }

  private Object convertCliScalar(String value, SchemaElement element) {
    if (element instanceof EnumSchema || element == null || element instanceof StringSchema) {
      return value;
    }
    try {
      var scalar =
          json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(value);
      if (scalar != null && scalar.isNull()) {
        return null;
      }
      if (scalar != null && scalar.isNumber()) {
        return scalar.numberValue();
      }
      if (scalar != null && scalar.isBoolean()) {
        return scalar.booleanValue();
      }
    } catch (JacksonException ignored) {
      // Plain CLI text is a string unless it is a valid JSON scalar of a coercible type.
    }
    return value;
  }

  private static ExecutionResult invalid() {
    return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS);
  }

  private ExecutionResult success(Map<String, ?> result) {
    return ExecutionOperations.success(json, result);
  }

  private ExecutionResult issue(String issue) {
    return success(Map.of("issue", issue));
  }

  private ExecutionResult unknown() {
    return issue("tool result is unknown; call was not retried");
  }

  private record FileArgument(
      String key, String name, String mediaType, long size, String sha256) {}

  private record Outcome(ExecutionResult result, boolean unknown) {}
}
