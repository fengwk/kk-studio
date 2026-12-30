package fun.fengwk.kkstudio.platform.orchestration;

import static fun.fengwk.kkstudio.platform.orchestration.PluginDiscoveryService.USER_PREFIX;

import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.common.schema.EnumSchema;
import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.common.schema.SchemaElement;
import fun.fengwk.kkstudio.common.schema.StringSchema;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.daemon.protocol.PluginTransfer;
import fun.fengwk.kkstudio.platform.daemon.protocol.PluginTransferPhase;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.orchestration.PluginTransferLedger.Binding;
import fun.fengwk.kkstudio.platform.orchestration.PluginTransferLedger.Decision;
import fun.fengwk.kkstudio.platform.orchestration.PluginTransferLedger.FileArgument;
import fun.fengwk.kkstudio.platform.orchestration.PluginTransferLedger.Receipt;
import fun.fengwk.kkstudio.platform.orchestration.PluginTransferLedger.Reply;
import fun.fengwk.kkstudio.platform.pluginhost.resource.PluginExecutionStorage.Upload;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;

@Component
final class PluginCallOperation implements ExecutionOperations.Operation {
  private final PluginCallService service;
  private final ObjectMapper json;

  PluginCallOperation(PluginCallService service, ObjectMapper json) {
    this.service = service;
    this.json = json;
  }

  @Override
  public String name() {
    return "mcp.call";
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
    if (args.size() < 3
        || !"--tool".equals(args.get(1))
        || args.get(2).isBlank()
        || !args.getFirst().startsWith(USER_PREFIX)) {
      return ExecutionOperations.invalid();
    }
    var binding =
        new Binding(
            executionId, execution, args.getFirst().substring(USER_PREFIX.length()), args.get(2));
    var parameters = args.subList(3, args.size());
    var operation = transfer == null ? null : UUID.fromString(transfer.getOperationId());
    if (transfer == null || transfer.getPhase() == PluginTransferPhase.PLUGIN_TRANSFER_INVOKE) {
      return result(
          service.invoke(
              binding,
              operation,
              invocationId,
              authorized,
              schema -> parseArguments(parameters, schema),
              (contents, error) -> receipt(Map.of("contents", contents, "error", error))));
    }
    return switch (transfer.getPhase()) {
      case PLUGIN_TRANSFER_RESERVE -> result(
          service.reserve(binding, operation, authorized, () -> files(parameters), this::tickets));
      case PLUGIN_TRANSFER_ABORT -> result(service.abort(binding, operation, authorized));
      case PLUGIN_TRANSFER_STATUS -> result(service.status(binding, operation, authorized));
      default -> ExecutionOperations.invalid();
    };
  }

  private List<FileArgument> files(List<String> parameters) {
    var reader =
        json.readerFor(FileArgument.class).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    var files = new ArrayList<FileArgument>();
    for (String arg : parameters) {
      files.add(reader.readValue(arg));
    }
    return files;
  }

  private Receipt tickets(Map<String, Upload> uploads) {
    var signed = new ArrayList<Map<String, Object>>();
    uploads.forEach(
        (key, upload) -> {
          var ticket = new LinkedHashMap<String, Object>();
          ticket.put("key", key);
          ticket.put("url", upload.url());
          ticket.put("headers", upload.headers());
          signed.add(ticket);
        });
    return receipt(Map.of("uploads", signed));
  }

  private Receipt receipt(Map<String, ?> value) {
    var result = ExecutionOperations.success(json, value);
    return new Receipt(result.getResultJson(), result.getSerializedSize());
  }

  private ExecutionResult result(Reply reply) {
    return switch (reply) {
      case Receipt receipt -> ExecutionResult.newBuilder().setResultJson(receipt.json()).build();
      case Decision.INVALID -> ExecutionOperations.invalid();
      case Decision.FORBIDDEN -> ExecutionOperations.forbidden();
      case Decision.UNAVAILABLE -> ExecutionOperations.unavailable();
      case Decision.FAILED -> ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_FAILED);
      case Decision.CREDENTIALS_REQUIRED -> issue("MCP service requires valid plugin credentials");
      case Decision.TRANSFER_UNAVAILABLE -> issue("plugin transfer is unavailable");
      case Decision.RESERVATION_FAILED -> issue("plugin file reservation failed");
      case Decision.VERIFICATION_FAILED -> issue("plugin file verification failed");
      case Decision.MATERIALIZATION_FAILED -> issue("plugin result could not be materialized");
      case Decision.UNKNOWN -> issue("tool result is unknown; call was not retried");
      case Decision.CANCELLED -> issue("plugin transfer was cancelled");
      case Decision.ACK -> ExecutionOperations.success(json, Map.of());
    };
  }

  private ExecutionResult issue(String issue) {
    return ExecutionOperations.success(json, Map.of("issue", issue));
  }

  private Map<String, Object> parseArguments(List<String> args, InputSchema schema) {
    if (args.size() == 2 && "--args".equals(args.getFirst())) {
      var object = JsonValues.readTree(args.get(1));
      if (!object.isObject()) {
        throw new IllegalArgumentException("arguments must be an object");
      }
      return json.convertValue(object, LinkedHashMap.class);
    }
    Map<String, Object> values = new LinkedHashMap<>();
    if (args.size() % 2 != 0) {
      throw new IllegalArgumentException("options require values");
    }
    for (int index = 0; index < args.size(); index += 2) {
      String option = args.get(index);
      if (!option.startsWith("--")
          || option.length() == 2
          || option.equals("--args")
          || option.equals("--tool")) {
        throw new IllegalArgumentException("invalid option");
      }
      String key = option.substring(2);
      if (values.containsKey(key)) {
        throw new IllegalArgumentException("duplicate argument");
      }
      values.put(key, convertCliScalar(args.get(index + 1), schema.properties().get(key)));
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
}
