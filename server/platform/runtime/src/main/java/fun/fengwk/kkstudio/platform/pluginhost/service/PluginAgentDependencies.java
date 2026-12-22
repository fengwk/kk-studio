package fun.fengwk.kkstudio.platform.pluginhost.service;

import lombok.AllArgsConstructor;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.harness.spi.store.UuidOrder;
import fun.fengwk.kkstudio.platform.catalog.definition.Agent;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentNameReference;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRepository;
import fun.fengwk.kkstudio.platform.plugin.Plugin;
import fun.fengwk.kkstudio.platform.plugin.PluginConfig;
import fun.fengwk.kkstudio.platform.plugin.PluginRegistry;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRepository;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRow;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/** The host's only resolver for plugin configuration references to owner-scoped Agents. */
@Service
@AllArgsConstructor
public class PluginAgentDependencies {

  private static final String RESOURCE = "plugin";
  private static final String INVALID_CONFIGURATION = "plugin configuration is invalid: ";
  private static final String MISSING_AGENT = "plugins reference a missing agent";

  private final PluginRegistry registry;
  private final PluginConfigurationRepository configurationRepository;
  private final AgentRepository agentRepository;

  /** One plugin configuration declaration used for stable batch locking. */
  public record Declaration(String pluginId, long version, String valuesJson) {

    public Declaration {
      Objects.requireNonNull(pluginId, "pluginId");
      Objects.requireNonNull(valuesJson, "valuesJson");
    }
  }

  /**
   * Check the actor's current plugin configuration (or its implicit default) against a Canvas Run
   * binding and return whether the requested UUID is one of the plugin-declared Agent fields.
   * Caller locks the target Agent first; this method then locks the plugin configuration row.
   */
  public boolean matchesPromptAgent(
      UUID ownerUserId,
      String pluginId,
      long expectedRevision,
      String expectedFingerprint,
      UUID agentId) {
    Objects.requireNonNull(ownerUserId, "ownerUserId");
    Objects.requireNonNull(agentId, "agentId");
    Plugin plugin = requireInstalled(pluginId);
    PluginConfigurationRow row = configurationRepository.lock(ownerUserId, pluginId).orElse(null);
    long revision = row == null ? 1 : row.version();
    String valuesJson =
        row == null ? plugin.configurationSchema().defaultsJson() : row.valuesJson();
    if (revision != expectedRevision
        || !new PluginConfig(revision, plugin.configurationSchema().resolveValues(valuesJson))
            .fingerprint()
            .equals(expectedFingerprint)) {
      throw new IllegalStateException("bound plugin configuration is unavailable");
    }
    return declaredAgentIds(pluginId, revision, valuesJson).contains(agentId);
  }

  /** Owner-scoped Agent UUIDs declared by a validated plugin configuration. */
  public Set<UUID> declaredAgentIds(String pluginId, long version, String valuesJson) {
    Plugin plugin = requireInstalled(pluginId);
    ObjectNode values = normalizedValues(plugin, pluginId, version, valuesJson);
    TreeSet<UUID> ids = new TreeSet<>();
    try {
      for (String field :
          plugin.agentIdFields(new PluginConfig(version, JsonValues.write(values)))) {
        JsonNode value = values.get(field);
        if (value == null || !value.isTextual()) {
          throw new IllegalArgumentException("Agent UUID field must be text");
        }
        ids.add(UUID.fromString(value.textValue()));
      }
      return Collections.unmodifiableSortedSet(ids);
    } catch (IllegalArgumentException error) {
      throw invalidConfiguration(pluginId);
    }
  }

  /**
   * Portable Agent names in config-sync values, using the plugin's declared UUID field metadata.
   */
  public Set<String> declaredPortableAgentNames(String pluginId, long version, String valuesJson) {
    Plugin plugin = requireInstalled(pluginId);
    ObjectNode values = normalizePortableValues(plugin, version, valuesJson);
    TreeSet<String> names = new TreeSet<>();
    try {
      for (String field :
          plugin.agentIdFields(portableInspectionConfig(version, JsonValues.write(values)))) {
        JsonNode value = values.get(field);
        if (value == null) {
          throw new IllegalArgumentException("portable Agent name must be non-blank text");
        }
        names.add(AgentNameReference.parse(value).key());
      }
      return Collections.unmodifiableSortedSet(names);
    } catch (IllegalArgumentException error) {
      throw invalidConfiguration(pluginId);
    }
  }

  /** Converts configured owner-local UUIDs to portable Agent names for config-sync export. */
  public String exportPortableValues(
      String pluginId,
      long version,
      String valuesJson,
      List<Agent> ownerAgents,
      Map<UUID, String> environmentNames) {
    Plugin plugin = requireInstalled(pluginId);
    ObjectNode values = normalizedValues(plugin, pluginId, version, valuesJson);
    try {
      for (String field :
          plugin.agentIdFields(new PluginConfig(version, JsonValues.write(values)))) {
        JsonNode value = values.get(field);
        if (value == null || !value.isTextual()) {
          throw new IllegalArgumentException("Agent UUID field must be text");
        }
        UUID agentId = UUID.fromString(value.textValue());
        Agent target =
            ownerAgents.stream()
                .filter(agent -> agent.id().equals(agentId))
                .findFirst()
                .orElse(null);
        if (target == null || target.deleted()) {
          throw new IllegalStateException("configured plugin Agent is unavailable for export");
        }
        values.set(
            field,
            new AgentNameReference(
                    target.name(),
                    target.environmentId() == null
                        ? null
                        : Objects.requireNonNull(
                            environmentNames.get(target.environmentId()),
                            "Agent environment is unavailable"))
                .portable());
      }
      return JsonValues.write(values);
    } catch (IllegalArgumentException error) {
      throw invalidConfiguration(pluginId);
    }
  }

  /** Resolves portable names to destination-owner UUIDs before writing imported plugin values. */
  public String importPortableValues(
      UUID ownerUserId, String pluginId, long version, String valuesJson) {
    Objects.requireNonNull(ownerUserId, "ownerUserId");
    Plugin plugin = requireInstalled(pluginId);
    ObjectNode values = normalizePortableValues(plugin, version, valuesJson);
    try {
      for (String field :
          plugin.agentIdFields(portableInspectionConfig(version, JsonValues.write(values)))) {
        JsonNode value = values.get(field);
        if (value == null) {
          throw new IllegalArgumentException("portable Agent name must be non-blank text");
        }
        Agent agent = agentRepository.getByReference(ownerUserId, AgentNameReference.parse(value));
        if (agent == null || agent.deleted()) {
          throw DomainException.validation(RESOURCE, MISSING_AGENT);
        }
        Agent locked = agentRepository.getByIdForUpdate(ownerUserId, agent.id());
        if (locked == null || locked.deleted()) {
          throw DomainException.validation(RESOURCE, MISSING_AGENT);
        }
        values.put(field, locked.id().toString());
      }
      return JsonValues.write(values);
    } catch (IllegalArgumentException error) {
      throw invalidConfiguration(pluginId);
    }
  }

  /**
   * Validates all declared UUID references and locks them in UUID order through the current
   * transaction.
   */
  public void requireDeclaredAgents(
      UUID ownerUserId, String pluginId, long version, String valuesJson) {
    requireDeclaredAgents(ownerUserId, List.of(new Declaration(pluginId, version, valuesJson)));
  }

  /** Parses every declaration before taking any Agent lock, then locks the merged ID set stably. */
  public void requireDeclaredAgents(UUID ownerUserId, List<Declaration> declarations) {
    Objects.requireNonNull(ownerUserId, "ownerUserId");
    TreeSet<UUID> required = new TreeSet<>(UuidOrder.COMPARATOR);
    for (Declaration declaration : declarations) {
      required.addAll(
          declaredAgentIds(
              declaration.pluginId(), declaration.version(), declaration.valuesJson()));
    }
    for (UUID agentId : required) {
      Agent agent = agentRepository.getByIdForUpdate(ownerUserId, agentId);
      if (agent == null || agent.deleted()) {
        throw DomainException.validation(RESOURCE, MISSING_AGENT);
      }
    }
  }

  /** Plugin schemas and dependency metadata inspect names, never portable reference objects. */
  public static PluginConfig portableInspectionConfig(long version, String json) {
    JsonNode parsed = JsonValues.readTree(json);
    if (!(parsed instanceof ObjectNode values)) {
      throw new IllegalArgumentException("plugin values must be an object");
    }
    for (String field : new ArrayList<>(values.propertyNames())) {
      JsonNode value = values.get(field);
      if (value.isObject() && value.size() == 2 && value.has("name") && value.has("environment")) {
        values.put(field, AgentNameReference.parse(value).name());
      }
    }
    return new PluginConfig(version, JsonValues.write(values));
  }

  public static ObjectNode normalizePortableValues(Plugin plugin, long version, String json) {
    JsonNode parsed = JsonValues.readTree(json);
    if (!(parsed instanceof ObjectNode values)) {
      throw new IllegalArgumentException("plugin values must be an object");
    }
    boolean qualified =
        values.properties().stream()
            .anyMatch(
                entry ->
                    entry.getValue().isObject()
                        && entry.getValue().has("name")
                        && entry.getValue().has("environment"));
    if (!qualified) {
      return (ObjectNode) JsonValues.readTree(plugin.configurationSchema().resolveValues(json));
    }
    Map<String, JsonNode> references = new LinkedHashMap<>();
    for (String field : plugin.agentIdFields(portableInspectionConfig(version, json))) {
      AgentNameReference reference = AgentNameReference.parse(values.get(field));
      references.put(field, reference.portable());
      values.put(field, reference.name());
    }
    ObjectNode normalized =
        (ObjectNode)
            JsonValues.readTree(
                plugin.configurationSchema().resolveValues(JsonValues.write(values)));
    references.forEach(normalized::set);
    return normalized;
  }

  private ObjectNode normalizedValues(
      Plugin plugin, String pluginId, long version, String valuesJson) {
    try {
      String normalized = plugin.configurationSchema().resolveValues(valuesJson);
      JsonNode values = JsonValues.readTree(normalized);
      if (!(values instanceof ObjectNode object)) {
        throw new IllegalArgumentException("plugin values must be an object");
      }
      return object;
    } catch (IllegalArgumentException error) {
      throw invalidConfiguration(pluginId);
    }
  }

  private Plugin requireInstalled(String pluginId) {
    return registry
        .find(pluginId)
        .orElseThrow(() -> new IllegalStateException("plugin is not installed: " + pluginId));
  }

  private static DomainException invalidConfiguration(String pluginId) {
    return DomainException.validation(RESOURCE, INVALID_CONFIGURATION + pluginId);
  }
}
