package fun.fengwk.kkstudio.platform.environment.registry;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.platform.daemon.DaemonCapabilityConfigurationStatus;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentConfigurationProblemDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentEventLevel;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentEventType;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * {@code environment_connection} 上运维事件与协商能力 JSONB 数组的严格 codec；能力值 null 表示尚无有效选择。
 *
 * <p>持久化值只由本进程写入，因此解码对错误类型与非法取值一律 fail-closed：损坏的投影绝不静默降级成空集合。
 */
public final class EnvironmentStateCodec {

  private static final ObjectMapper MAPPER = HarnessJson.STRICT;

  private static final Set<String> EVENT_FIELDS = Set.of("time", "level", "type", "message");

  private static final Set<String> PROBLEM_FIELDS =
      Set.of("capability", "version", "code", "field");

  /** 编码单条事件，供围栏 SQL 以 {@code ?::jsonb} 原子追加。 */
  public String encodeEvent(EnvironmentEvent event) {
    Objects.requireNonNull(event, "event");
    return write(eventNode(event), "recent_events");
  }

  private static ObjectNode eventNode(EnvironmentEvent event) {
    ObjectNode node = MAPPER.createObjectNode();
    node.put("time", event.time().toString());
    node.put("level", event.level().name());
    node.put("type", event.type().name());
    node.put("message", event.message());
    return node;
  }

  /** Encode the complete negotiated capability set for the current READY connection. */
  public String encodeCapabilities(Set<String> capabilities) {
    Objects.requireNonNull(capabilities, "capabilities");
    ArrayNode root = MAPPER.createArrayNode();
    capabilities.stream().sorted().forEach(root::add);
    return write(root, "enabled_capabilities");
  }

  /** Decode null as unknown selection and an array as the complete selected set. */
  public List<String> decodeCapabilities(String json) {
    if (json == null) {
      return null;
    }
    ArrayNode root = readArray(json, "enabled_capabilities");
    List<String> capabilities = new ArrayList<>(root.size());
    for (JsonNode element : root) {
      if (!element.isTextual() || element.textValue().isBlank()) {
        throw new IllegalStateException("enabled_capabilities elements must be non-empty text");
      }
      capabilities.add(element.textValue());
    }
    if (capabilities.stream().distinct().count() != capabilities.size()) {
      throw new IllegalStateException("enabled_capabilities must not contain duplicates");
    }
    return List.copyOf(capabilities);
  }

  /** Encode only the current failures, never capability payloads or configuration values. */
  public String encodeConfigurationProblems(List<DaemonCapabilityConfigurationStatus> statuses) {
    Objects.requireNonNull(statuses, "statuses");
    ArrayNode root = MAPPER.createArrayNode();
    statuses.stream()
        .filter(status -> status.error() != null)
        .sorted(Comparator.comparing(DaemonCapabilityConfigurationStatus::capability))
        .forEach(
            status -> {
              ObjectNode problem = MAPPER.createObjectNode();
              problem.put("capability", status.capability());
              problem.put("version", status.error().version());
              problem.put("code", status.error().code());
              if (status.error().field() == null) {
                problem.putNull("field");
              } else {
                problem.put("field", status.error().field());
              }
              root.add(problem);
            });
    return write(root, "capability_configuration_problems");
  }

  public List<EnvironmentConfigurationProblemDTO> decodeConfigurationProblems(String json) {
    ArrayNode root = readArray(json, "capability_configuration_problems");
    List<EnvironmentConfigurationProblemDTO> problems = new ArrayList<>(root.size());
    for (JsonNode element : root) {
      ObjectNode node = requireObject(element, "capability_configuration_problems", PROBLEM_FIELDS);
      EnvironmentConfigurationProblemDTO problem = new EnvironmentConfigurationProblemDTO();
      problem.setCapability(text(node, "capability", true));
      problem.setVersion(longValue(node, "version"));
      problem.setCode(text(node, "code", true));
      problem.setField(text(node, "field", false));
      problems.add(problem);
    }
    return List.copyOf(problems);
  }

  private static Long longValue(ObjectNode node, String field) {
    JsonNode value = node.get(field);
    if (value == null
        || !value.isIntegralNumber()
        || !value.canConvertToLong()
        || value.longValue() < 0) {
      throw new IllegalStateException(
          "environment state field must be a non-negative integer: " + field);
    }
    return value.longValue();
  }

  public List<EnvironmentEvent> decodeEvents(String json) {
    ArrayNode root = readArray(json, "recent_events");
    List<EnvironmentEvent> events = new ArrayList<>(root.size());
    for (JsonNode element : root) {
      events.add(decodeEvent(requireObject(element, "recent_events", EVENT_FIELDS)));
    }
    return List.copyOf(events);
  }

  /** 字段读取与取值校验的次序固定：先读全部文本字段，再按 level、type、message 的顺序校验。 */
  private static EnvironmentEvent decodeEvent(ObjectNode node) {
    Instant time = instant(node);
    String level = text(node, "level", true);
    String type = text(node, "type", true);
    String message = text(node, "message", true);
    return new EnvironmentEvent(time, eventLevel(level), eventType(type), message);
  }

  private static EnvironmentEventLevel eventLevel(String value) {
    try {
      return EnvironmentEventLevel.valueOf(value);
    } catch (IllegalArgumentException error) {
      throw new IllegalArgumentException("unknown environment event level: " + value);
    }
  }

  private static EnvironmentEventType eventType(String value) {
    try {
      return EnvironmentEventType.valueOf(value);
    } catch (IllegalArgumentException error) {
      throw new IllegalArgumentException("unknown environment event type: " + value);
    }
  }

  private static Instant instant(ObjectNode node) {
    JsonNode value = node.get("time");
    if (value == null || !value.isTextual()) {
      throw new IllegalStateException("recent_events.time must be text");
    }
    try {
      return Instant.parse(value.textValue());
    } catch (DateTimeParseException error) {
      throw new IllegalStateException("recent_events.time must be an ISO-8601 instant", error);
    }
  }

  private static String text(ObjectNode node, String field, boolean required) {
    JsonNode value = node.get(field);
    if (value == null || value.isNull()) {
      if (required) {
        throw new IllegalStateException("environment state field is required: " + field);
      }
      return null;
    }
    if (!value.isTextual()) {
      throw new IllegalStateException("environment state field must be text: " + field);
    }
    return value.textValue();
  }

  private static ObjectNode requireObject(JsonNode element, String column, Set<String> fields) {
    if (!(element instanceof ObjectNode node)) {
      throw new IllegalStateException(column + " elements must be objects");
    }
    node.propertyNames()
        .forEach(
            field -> {
              if (!fields.contains(field)) {
                throw new IllegalStateException("unexpected " + column + " field: " + field);
              }
            });
    return node;
  }

  private static ArrayNode readArray(String json, String column) {
    JsonNode value;
    try {
      value = MAPPER.readTree(json);
    } catch (JacksonException error) {
      throw new IllegalStateException("malformed " + column + " JSON", error);
    }
    if (!(value instanceof ArrayNode array)) {
      throw new IllegalStateException(column + " must be a JSON array");
    }
    return array;
  }

  private static String write(JsonNode node, String column) {
    try {
      return MAPPER.writeValueAsString(node);
    } catch (JacksonException error) {
      throw new IllegalStateException("cannot encode " + column, error);
    }
  }
}
