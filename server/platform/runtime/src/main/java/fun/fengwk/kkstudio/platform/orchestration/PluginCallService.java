package fun.fengwk.kkstudio.platform.orchestration;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.resource.ResourceRef;
import fun.fengwk.kkstudio.common.schema.ArraySchema;
import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.common.schema.InputValidator;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.orchestration.PluginTransferLedger.Binding;
import fun.fengwk.kkstudio.platform.orchestration.PluginTransferLedger.Decision;
import fun.fengwk.kkstudio.platform.orchestration.PluginTransferLedger.Entry;
import fun.fengwk.kkstudio.platform.orchestration.PluginTransferLedger.FileArgument;
import fun.fengwk.kkstudio.platform.orchestration.PluginTransferLedger.Receipt;
import fun.fengwk.kkstudio.platform.orchestration.PluginTransferLedger.Reply;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialUnavailableException;
import fun.fengwk.kkstudio.platform.plugin.PluginRegistry;
import fun.fengwk.kkstudio.platform.plugin.PluginTool;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogRuntime;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogSnapshot.ConfiguredPlugin;
import fun.fengwk.kkstudio.platform.pluginhost.resource.PluginExecutionStorage;
import fun.fengwk.kkstudio.platform.pluginhost.resource.PluginExecutionStorage.Upload;
import fun.fengwk.kkstudio.platform.pluginhost.resource.PluginResourceScope;

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;

/** Executes an actor-owned tool with one lease and a verified operation-scoped resource set. */
@Slf4j
@Service
final class PluginCallService {
  private static final int MAX_LOGGED_FRAMES = 32;
  private final PluginCatalogRuntime runtime;
  private final PluginRegistry plugins;
  private final ObjectMapper json;
  private final PluginExecutionStorage storage;
  private final PluginTransferLedger transfers;

  PluginCallService(
      PluginCatalogRuntime runtime,
      PluginRegistry plugins,
      ObjectMapper json,
      PluginExecutionStorage storage,
      PluginTransferLedger transfers) {
    this.runtime = runtime;
    this.plugins = plugins;
    this.json = json;
    this.storage = storage;
    this.transfers = transfers;
  }

  Reply reserve(
      Binding binding,
      UUID operation,
      BooleanSupplier authorized,
      Supplier<List<FileArgument>> files,
      Function<Map<String, Upload>, Receipt> project) {
    if (!authorized.getAsBoolean()) {
      return Decision.FORBIDDEN;
    }
    return withTool(
        binding,
        (plugin, tool) -> {
          if (!stillAuthorized(binding.execution(), plugin, authorized)) {
            return Decision.FORBIDDEN;
          }
          try {
            return transfers.reserve(
                operation,
                binding,
                plugin.config().revision(),
                tool.definition(),
                files.get(),
                project);
          } catch (JacksonException invalid) {
            return Decision.INVALID;
          }
        });
  }

  Reply abort(Binding binding, UUID operation, BooleanSupplier authorized) {
    return authorized.getAsBoolean() ? transfers.abort(operation, binding) : Decision.FORBIDDEN;
  }

  Reply status(Binding binding, UUID operation, BooleanSupplier authorized) {
    return authorized.getAsBoolean() ? transfers.status(operation, binding) : Decision.FORBIDDEN;
  }

  /** Decode against the leased schema only for a newly admitted call, never for a replay. */
  Reply invoke(
      Binding binding,
      UUID transfer,
      String invocationId,
      BooleanSupplier authorized,
      Function<InputSchema, Map<String, Object>> arguments,
      BiFunction<List<Map<String, Object>>, Boolean, Receipt> project) {
    if (!authorized.getAsBoolean()) {
      return Decision.FORBIDDEN;
    }
    String requestId =
        transfer != null
            ? transfer.toString()
            : invocationId == null ? UUID.randomUUID().toString() : invocationId;
    Function<Entry, Reply> call =
        entry ->
            withTool(
                binding,
                (plugin, tool) -> {
                  if (entry != null
                      && (plugin.config().revision() != entry.revision
                          || !tool.definition().equals(entry.definition))) {
                    return Decision.FORBIDDEN;
                  }
                  return execute(
                      plugin.descriptor().pluginId(),
                      tool,
                      binding.execution(),
                      arguments,
                      requestId,
                      entry,
                      () -> stillAuthorized(binding.execution(), plugin, authorized),
                      project);
                });
    return transfer == null ? call.apply(null) : transfers.invoke(transfer, binding, call);
  }

  private Reply execute(
      String pluginId,
      PluginTool tool,
      Execution execution,
      Function<InputSchema, Map<String, Object>> decode,
      String operationId,
      Entry transfer,
      BooleanSupplier authorized,
      BiFunction<List<Map<String, Object>>, Boolean, Receipt> project) {
    Map<String, Long> uploads = transfer == null ? Map.of() : transfer.uploads;
    var inputIds = new LinkedHashSet<Long>();
    String arguments;
    try {
      var schema = tool.definition().inputSchema();
      var values = decode.apply(schema);
      for (String key : uploads.keySet()) {
        if (!tool.definition().fileParameters().contains(key) || values.containsKey(key)) {
          return Decision.INVALID;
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
      InputValidator.validate(arguments, schema);
    } catch (IllegalArgumentException | JacksonException failure) {
      return Decision.INVALID;
    } catch (RuntimeException failure) {
      return Decision.VERIFICATION_FAILED;
    }
    if (!authorized.getAsBoolean()) {
      return Decision.FORBIDDEN;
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
          return Decision.UNKNOWN;
        } catch (RuntimeException failure) {
          unknown = true;
          logToolFailure(pluginId, tool, operationId, failure);
          return Decision.UNKNOWN;
        }
        if (!authorized.getAsBoolean()) {
          return Decision.FORBIDDEN;
        }
        return project.apply(storage.project(execution.session(), result), result.error());
      } catch (RuntimeException failure) {
        return Decision.MATERIALIZATION_FAILED;
      } finally {
        if (transfer != null) {
          // Hand over ownership before settlement publishes the receipt or makes the entry
          // sweepable.
          transfer.stagedOutputs.addAll(scope.stagedOutputIds());
          transfer.uncertain = unknown;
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
            .takeWhile(frame -> !PluginCallService.class.getName().equals(frame.getClassName()))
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

  private Reply withTool(Binding binding, BiFunction<ConfiguredPlugin, PluginTool, Reply> action) {
    String pluginId = binding.pluginId();
    Long actor = binding.execution().actor();
    if (plugins.find(pluginId).isEmpty()) {
      return Decision.UNAVAILABLE;
    }
    try (var lease = runtime.acquire(actor, pluginId)) {
      var snapshot = lease.snapshot();
      var service = snapshot.mcpService(pluginId);
      if (service.isEmpty()) {
        return Decision.UNAVAILABLE;
      }
      var applied = snapshot.configuredPlugins().getFirst();
      runtime.requireAccess(actor, applied);
      return service.orElseThrow().tools().stream()
          .filter(candidate -> candidate.definition().name().equals(binding.tool()))
          .findFirst()
          .map(tool -> action.apply(applied, tool))
          .orElse(Decision.UNAVAILABLE);
    } catch (PluginCredentialUnavailableException unavailable) {
      return Decision.CREDENTIALS_REQUIRED;
    } catch (DomainException error) {
      return error.code() == DomainErrorCode.NOT_FOUND ? Decision.UNAVAILABLE : Decision.FAILED;
    } catch (RuntimeException error) {
      return Decision.FAILED;
    }
  }

  private boolean stillAuthorized(
      Execution execution, ConfiguredPlugin applied, BooleanSupplier authorized) {
    if (!authorized.getAsBoolean()) {
      return false;
    }
    try {
      runtime.requireAccess(execution.actor(), applied);
      return true;
    } catch (PluginCredentialUnavailableException | DomainException revoked) {
      return false;
    }
  }
}
