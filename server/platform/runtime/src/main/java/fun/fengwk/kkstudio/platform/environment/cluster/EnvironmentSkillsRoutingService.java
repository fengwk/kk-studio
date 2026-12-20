package fun.fengwk.kkstudio.platform.environment.cluster;

import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.cluster.NodeRpc;
import fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolValidator;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentSkillsRequestDTO;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostRoutes;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Validates owner-scoped skills management JSON and routes one request to the current READY
 * Environment owner without holding a transaction across daemon I/O.
 */
public class EnvironmentSkillsRoutingService {

  private static final Set<String> ACTIONS =
      Set.of("list", "discover", "add", "check", "update", "remove");
  private static final Set<String> ITEM_TEXT_FIELDS =
      Set.of("description", "repository", "ref", "path", "commit", "contentHash", "targetCommit");
  private static final int MAX_TEXT_CHARS = 2048;
  private static final int MAX_LIST_ENTRIES = 512;
  private static final int MAX_ITEM_CHARS = 512;
  private static final int MAX_HASH_CHARS = 256;

  private final EnvironmentHostRoutes routes;
  private final EnvironmentHostPreparationAdapter local;
  private final NodeRpc rpc;

  public EnvironmentSkillsRoutingService(
      EnvironmentHostRoutes routes, EnvironmentHostPreparationAdapter local, NodeRpc rpc) {
    this.routes = routes;
    this.local = local;
    this.rpc = rpc;
  }

  /** Execute one skills management action on the current READY Environment owner. */
  public JsonNode execute(EnvironmentId environmentId, EnvironmentSkillsRequestDTO request) {
    if (environmentId == null) {
      throw DomainException.validation("environmentId", "Environment ID is required");
    }
    if (TransactionSynchronizationManager.isSynchronizationActive()) {
      throw new IllegalStateException(
          "Environment skills operations must run outside a transaction scope");
    }
    String requestJson = encodeRequest(request);
    HostStamp stamp =
        routes
            .ready(environmentId)
            .orElseThrow(() -> EnvironmentHostQueries.unavailable("Environment is not READY"));
    ClusterOwnerRoute route = routes.route(stamp);
    String resultJson;
    if (route.local()) {
      resultJson = local.executeSkills(stamp, requestJson);
      routes.requireLocal(stamp);
    } else {
      EnvironmentNodeRpc.SkillsResponse response;
      try {
        response =
            rpc.call(
                route.nodeInstanceId(),
                EnvironmentNodeRpc.SKILLS,
                new EnvironmentNodeRpc.SkillsRequest(
                    environmentId.value(), stamp.daemonInstanceId(), requestJson),
                Duration.ofSeconds(30));
      } catch (NodeRpc.Failure failure) {
        throw mapFailure(failure);
      } catch (NodeRpc.Unavailable failure) {
        throw DomainException.unavailable(
            "SKILLS_UNAVAILABLE", "Environment owner is unavailable", failure);
      } catch (IOException failure) {
        throw DomainException.unavailable(
            "SKILLS_UNAVAILABLE", "Environment owner is unavailable", failure);
      }
      if (response == null || response.resultJson() == null) {
        throw EnvironmentHostQueries.unavailable(
            "Environment owner returned an invalid skills result");
      }
      resultJson = response.resultJson();
      routes.requireCurrent(stamp);
    }
    return parseResult(resultJson);
  }

  private static String encodeRequest(EnvironmentSkillsRequestDTO request) {
    if (request == null) {
      throw DomainException.validation("request", "Skills request is required");
    }
    String action = request.action();
    if (action == null || !ACTIONS.contains(action)) {
      throw DomainException.validation(
          "action", "action must be one of list, discover, add, check, update or remove");
    }
    ObjectNode root = JsonNodeFactory.instance.objectNode();
    root.put("action", action);
    putOptionalText(root, "repository", request.repository());
    putOptionalText(root, "ref", request.ref());
    putOptionalText(root, "commit", request.commit());
    putStringList(root, "names", request.names());
    putStringList(root, "patterns", request.patterns());
    if (request.expected() != null) {
      if (request.expected().size() > MAX_LIST_ENTRIES) {
        throw DomainException.validation(
            "expected", "expected must contain at most " + MAX_LIST_ENTRIES + " entries");
      }
      TreeMap<String, String> sorted = new TreeMap<>();
      for (Map.Entry<String, String> entry : request.expected().entrySet()) {
        String key = requireTextValue("expected", entry.getKey(), MAX_ITEM_CHARS);
        String value = requireTextValue("expected", entry.getValue(), MAX_HASH_CHARS);
        sorted.put(key, value);
      }
      ObjectNode expected = root.putObject("expected");
      sorted.forEach(expected::put);
    }
    String encoded = JsonValues.write(root);
    if (encoded.getBytes(StandardCharsets.UTF_8).length
        > ControlProtocolValidator.MAX_SKILLS_REQUEST_BYTES) {
      throw DomainException.validation("request", "Skills request exceeds its size limit");
    }
    return encoded;
  }

  private static void putOptionalText(ObjectNode root, String field, String value) {
    if (value == null) {
      return;
    }
    root.put(field, requireTextValue(field, value, MAX_TEXT_CHARS));
  }

  private static void putStringList(ObjectNode root, String field, List<String> values) {
    if (values == null) {
      return;
    }
    if (values.size() > MAX_LIST_ENTRIES) {
      throw DomainException.validation(
          field, field + " must contain at most " + MAX_LIST_ENTRIES + " entries");
    }
    ArrayNode array = root.putArray(field);
    for (String value : values) {
      array.add(requireTextValue(field, value, MAX_ITEM_CHARS));
    }
  }

  private static String requireTextValue(String field, String value, int maxChars) {
    if (value == null
        || value.isBlank()
        || value.length() > maxChars
        || value.codePoints().anyMatch(Character::isISOControl)) {
      throw DomainException.validation(field, field + " contains an invalid value");
    }
    return value;
  }

  private static JsonNode parseResult(String resultJson) {
    if (resultJson == null || resultJson.isBlank()) {
      throw invalidResult();
    }
    JsonNode root;
    try {
      root = JsonValues.readTree(resultJson);
    } catch (IllegalArgumentException invalid) {
      throw invalidResult();
    }
    if (!root.isObject() || !root.path("items").isArray()) {
      throw invalidResult();
    }
    for (JsonNode item : root.path("items")) {
      if (!item.isObject()
          || !item.path("name").isString()
          || item.path("name").asString().isBlank()
          || !item.path("status").isString()
          || item.path("status").asString().isBlank()) {
        throw invalidResult();
      }
      for (String field : ITEM_TEXT_FIELDS) {
        if (item.has(field) && !item.get(field).isString()) {
          throw invalidResult();
        }
      }
    }
    return root;
  }

  private static DomainException invalidResult() {
    return DomainException.upstream("skills", "Skills operation returned an invalid result");
  }

  private static RuntimeException mapFailure(NodeRpc.Failure failure) {
    String code = failure.code();
    if (EnvironmentHostQueries.HOST_PREPARATION_STALE.equals(code)) {
      return EnvironmentHostQueries.stale("Host route changed during the skills operation");
    }
    if ("ENVIRONMENT_UNAVAILABLE".equals(code)) {
      return DomainException.unavailable("SKILLS_UNAVAILABLE", "Environment owner is unavailable");
    }
    if (code != null && code.startsWith("rpc.")) {
      return DomainException.unavailable(
          "SKILLS_UNAVAILABLE", "Environment owner rejected the skills request");
    }
    return EnvironmentHostPreparationAdapter.skillsFailure(code, failure.getMessage());
  }
}
