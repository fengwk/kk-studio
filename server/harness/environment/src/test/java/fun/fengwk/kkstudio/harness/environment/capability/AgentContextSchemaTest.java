package fun.fengwk.kkstudio.harness.environment.capability;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.schema.ArraySchema;
import fun.fengwk.kkstudio.common.schema.BooleanSchema;
import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.common.schema.StringSchema;

import java.io.IOException;
import java.io.InputStream;
import java.util.HashSet;
import java.util.Set;

/** Java contracts for the Daemon agent.context capability. */
class AgentContextSchemaTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final String OUTPUT_SCHEMA_RESOURCE =
      "/fun/fengwk/kkstudio/harness/environment/capability/schemas/agent.context.output.json";

  /** The ordered global rules list is required, but may be empty. */
  @Test
  void declaresAgentContextInputContract() {
    EnvironmentCapabilityDescriptor descriptor =
        EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.AGENT_CONTEXT);
    InputSchema schema = descriptor.inputSchema();

    assertEquals("agent.context", descriptor.id().value());
    assertEquals(
        Set.of("cwd", "skillIds", "useProjectSkills", "builtinAgentsMdPaths"), schema.required());
    assertEquals(
        Set.of("cwd", "skillIds", "useProjectSkills", "builtinAgentsMdPaths", "skillsOnly"),
        schema.properties().keySet());
    assertTrue(schema.properties().get("skillsOnly") instanceof BooleanSchema);
    assertTrue(schema.properties().get("useProjectSkills") instanceof BooleanSchema);
    assertFalse(schema.additionalProperties());
    StringSchema cwd = (StringSchema) schema.properties().get("cwd");
    assertEquals(
        "Absolute working directory path. The Daemon validates that the path is absolute.",
        cwd.description());
    assertEquals(1, cwd.minLength());

    ArraySchema skillIds = (ArraySchema) schema.properties().get("skillIds");
    assertEquals(128, skillIds.maxItems());
    assertInstanceOf(StringSchema.class, skillIds.items());
    assertTrue(skillIds.description().contains("not installed fails the call"));
    ArraySchema paths = (ArraySchema) schema.properties().get("builtinAgentsMdPaths");
    assertEquals(16, paths.maxItems());
    assertTrue(paths.description().contains("empty list disables global rules"));
    StringSchema path = (StringSchema) paths.items();
    assertEquals(1, path.minLength());
    assertTrue(path.description().contains("absolute or home-relative"));
  }

  @Test
  void validatesSkillIdsAsCanonicalPositiveLongStrings() {
    EnvironmentCapabilityDescriptor descriptor =
        EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.AGENT_CONTEXT);
    String json =
        "{\"cwd\":\"/tmp\",\"skillIds\":[%s],\"useProjectSkills\":false,\"builtinAgentsMdPaths\":[]}";
    new EnvironmentCapabilityCall("call", json.formatted("\"9007199254740993\""))
        .validateFor(descriptor);
    for (String invalid : Set.of("1", "\"0\"", "\"01\"", "\"9223372036854775808\"")) {
      assertThrows(
          IllegalArgumentException.class,
          () ->
              new EnvironmentCapabilityCall("call", json.formatted(invalid))
                  .validateFor(descriptor));
    }
  }

  @Test
  void validatesPresentWorkspaceIdsWithoutRequiringThemForAvailable() {
    EnvironmentCapabilityDescriptor descriptor =
        EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.HOST_WORKSPACE);
    new EnvironmentCapabilityCall("call", "{\"op\":\"AVAILABLE\"}").validateFor(descriptor);
    new EnvironmentCapabilityCall(
            "call",
            "{\"op\":\"PREPARE\",\"sessionId\":\"9007199254740993\",\"threadId\":\"9223372036854775807\"}")
        .validateFor(descriptor);
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new EnvironmentCapabilityCall("call", "{\"op\":\"PREPARE\",\"sessionId\":1}")
                .validateFor(descriptor));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new EnvironmentCapabilityCall(
                    "call", "{\"op\":\"PREPARE\",\"threadId\":\"9223372036854775808\"}")
                .validateFor(descriptor));
  }

  /** Output arrays may be empty and every object rejects fields outside its declared contract. */
  @Test
  void declaresStrictAgentContextOutputContract() throws IOException {
    JsonNode output = readOutputSchema();

    assertEquals(Set.of("skills", "rules"), textSet(output.path("required")));
    assertEquals(Set.of("skills", "rules"), Set.copyOf(output.path("properties").propertyNames()));
    assertFalse(output.path("additionalProperties").booleanValue());

    JsonNode skills = output.path("properties").path("skills");
    assertEquals("array", skills.path("type").stringValue());
    assertFalse(skills.has("minItems"));
    JsonNode skill = skills.path("items");
    assertFalse(skill.path("additionalProperties").booleanValue());
    assertEquals(Set.of("name", "description", "path"), textSet(skill.path("required")));
    assertTrue(skill.path("properties").path("name").path("pattern").stringValue().contains("\\S"));
    assertTrue(
        skill.path("properties").path("description").path("pattern").stringValue().contains("\\S"));
    assertTrue(skill.path("properties").path("path").path("pattern").stringValue().contains("\\S"));

    JsonNode rules = output.path("properties").path("rules").path("items");
    assertFalse(rules.path("additionalProperties").booleanValue());
    assertEquals(Set.of("path", "content"), textSet(rules.path("required")));
    assertEquals("string", rules.path("properties").path("content").path("type").stringValue());
    assertFalse(rules.path("properties").path("content").has("minLength"));
  }

  private static JsonNode readOutputSchema() throws IOException {
    try (InputStream input =
        AgentContextSchemaTest.class.getResourceAsStream(OUTPUT_SCHEMA_RESOURCE)) {
      assertNotNull(input, "missing output schema resource: " + OUTPUT_SCHEMA_RESOURCE);
      return MAPPER.readTree(input);
    }
  }

  private static Set<String> textSet(JsonNode array) {
    Set<String> values = new HashSet<>();
    array.forEach(value -> values.add(value.stringValue()));
    return Set.copyOf(values);
  }
}
