package fun.fengwk.kkstudio.platform.orchestration;

import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.result.BinaryResultContent;
import fun.fengwk.kkstudio.common.result.JsonResultContent;
import fun.fengwk.kkstudio.common.result.ResourceResultContent;
import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.common.schema.EnumSchema;
import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.common.schema.SchemaElement;
import fun.fengwk.kkstudio.common.schema.StringSchema;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.plugin.PluginRegistry;
import fun.fengwk.kkstudio.platform.plugin.PluginTool;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogRuntime;

import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Executes a single actor-owned plugin tool while retaining its configured-instance lease. */
@Component
final class PluginCallOperation implements ExecutionOperations.Operation {
  private final PluginCatalogRuntime runtime;
  private final PluginRegistry plugins;
  private final ObjectMapper json;

  PluginCallOperation(PluginCatalogRuntime runtime, PluginRegistry plugins, ObjectMapper json) {
    this.runtime = runtime;
    this.plugins = plugins;
    this.json = json;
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
    if (args.size() < 1) {
      return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS);
    }
    String compositeName = args.getFirst();
    String pluginId =
        plugins.plugins().stream()
            .map(plugin -> plugin.descriptor().pluginId())
            .filter(id -> compositeName.startsWith(id + "."))
            .max(Comparator.comparingInt(String::length))
            .orElse(null);
    if (pluginId == null) {
      return issue("Plugin tool not found");
    }
    String toolName = compositeName.substring(pluginId.length() + 1);
    if (toolName.isEmpty()) {
      return issue("Plugin tool not found");
    }
    try {
      PluginCatalogRuntime.Lease lease;
      try {
        lease = runtime.acquire(execution.actor(), pluginId);
      } catch (DomainException error) {
        if (error.code() == DomainErrorCode.NOT_FOUND) {
          return issue("Plugin tool not found");
        }
        throw error;
      }
      try (lease) {
        var tool =
            lease.snapshot().pluginTools(pluginId).stream()
                .filter(candidate -> candidate.definition().name().equals(toolName))
                .findFirst()
                .orElse(null);
        if (tool == null) {
          return issue("Plugin tool not found");
        }
        String argumentsJson;
        try {
          argumentsJson =
              parseArguments(args.subList(1, args.size()), tool.definition().inputSchema());
        } catch (RuntimeException error) {
          return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS);
        }
        String requestId = operationId == null ? UUID.randomUUID().toString() : operationId;
        var result =
            tool.execute(new PluginTool.Request(requestId, argumentsJson, execution.session()));
        return ExecutionOperations.success(json, projectResult(result));
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_FAILED);
    } catch (RuntimeException error) {
      return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_FAILED);
    }
  }

  private String parseArguments(List<String> args, InputSchema schema) {
    Map<String, Object> values;
    if (args.size() == 2 && "--args".equals(args.getFirst())) {
      values =
          json.readerFor(Map.class)
              .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
              .readValue(args.get(1));
      if (values == null) {
        throw new IllegalArgumentException("arguments must be an object");
      }
    } else {
      values = new LinkedHashMap<>();
      for (String argument : args) {
        int delimiter = argument.indexOf('=');
        if (delimiter <= 0) {
          throw new IllegalArgumentException("argument must be key=value");
        }
        String key = argument.substring(0, delimiter);
        String value = argument.substring(delimiter + 1);
        if (values.containsKey(key)) {
          throw new IllegalArgumentException("duplicate argument");
        }
        values.put(key, convertCliScalar(value, schema.properties().get(key)));
      }
    }
    return json.writeValueAsString(values);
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

  private Map<String, Object> projectResult(PluginTool.Result result) {
    if (result.error()) {
      return Map.of("error", true);
    }
    List<Map<String, Object>> contents = new ArrayList<>();
    for (var content : result.contents()) {
      var projected = new LinkedHashMap<String, Object>();
      if (content instanceof TextResultContent text) {
        projected.put("type", "text");
        projected.put("text", text.text());
      } else if (content instanceof JsonResultContent jsonContent) {
        projected.put("type", "text");
        projected.put("text", jsonContent.json());
      } else if (content instanceof BinaryResultContent binary) {
        projected.put("type", "binary");
        projected.put("data", Base64.getEncoder().encodeToString(binary.content()));
        projected.put("mimeType", binary.mediaType());
      } else if (content instanceof ResourceResultContent) {
        return issueBody("Plugin resource results are unavailable through this operation");
      } else {
        return issueBody("Unsupported plugin result");
      }
      contents.add(projected);
    }
    var body = new LinkedHashMap<String, Object>();
    body.put("contents", contents);
    body.put("error", false);
    return body;
  }

  private Map<String, Object> issueBody(String message) {
    return Map.of("issue", message);
  }

  private ExecutionResult issue(String issue) {
    return ExecutionOperations.success(json, issueBody(issue));
  }
}
