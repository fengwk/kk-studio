package fun.fengwk.kkstudio.web.configsync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockCookie;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.harness.model.cache.PromptCacheRetention;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.catalog.SkillTestData;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelConfigDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelVariantDTO;
import fun.fengwk.kkstudio.platform.configsync.ConfigSyncYaml;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.StreamSupport;

/** PostgreSQL HTTP coverage for portable Local Agents and owner-local catalog references. */
class ConfigSyncRoundTripIntegrationTest extends ConfigSyncTestSupport {

  @Autowired private StudioAccountService accounts;
  @Autowired private JdbcTemplate jdbc;

  @Test
  void deletedEnvironmentDoesNotPoisonOtherConfigurationOperations() throws Exception {
    User owner = createUser("retired-environment-owner");
    ConfigSyncYaml yaml = new ConfigSyncYaml();
    String contents =
        yaml.dump(
            Map.of(
                "format", "kk-studio-user-config-v1",
                "providers", List.of(Map.of("name", "p", "providerType", "openai")),
                "models",
                    List.of(
                        Map.of(
                            "kind",
                            "MODEL",
                            "name",
                            "m",
                            "providerName",
                            "p",
                            "modelId",
                            "test",
                            "config",
                            yaml.toMap(modelConfig("{}", "1.25"), "model.config"))),
                "environments", List.of(Map.of("name", "retired", "daemonConfig", Map.of())),
                "agents",
                    List.of(
                        Map.of(
                            "name",
                            "a",
                            "driver",
                            "local",
                            "environmentName",
                            "retired",
                            "runtime",
                            "pi"),
                        Map.of("name", "a", "driver", "builtin", "defaultModelName", "m"),
                        Map.of(
                            "name",
                            "root",
                            "driver",
                            "builtin",
                            "defaultModelName",
                            "m",
                            "subagents",
                            List.of(Map.of("name", "a", "environment", "retired"))))));
    importYaml(owner.cookie(), contents, false);
    Long ownerId =
        jdbc.queryForObject(
            "select owner_user_id from environment where name = 'retired' and deleted_at is null",
            Long.class);
    jdbc.update(
        "update environment set deleted_at = current_timestamp where owner_user_id = ? and name = 'retired'",
        ownerId);
    JsonNode inventory =
        data(
            mockMvc
                .perform(get("/api/me/config-sync").cookie(owner.cookie()))
                .andExpect(status().isOk())
                .andReturn());
    assertFalse(named(inventory.path("items"), "retired/a"));
    assertFalse(named(inventory.path("items"), "root"));
    assertFalse(named(inventory.path("items"), "retired"));
    assertTrue(named(inventory.path("items"), "a"));
    assertTrue(exportYaml(owner.cookie(), "agents", "a").contains("builtin"));
    mockMvc
        .perform(
            post("/api/me/config-sync/export")
                .cookie(owner.cookie())
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    objectMapper.writeValueAsString(
                        Map.of(
                            "items",
                            StreamSupport.stream(inventory.path("items").spliterator(), false)
                                .map(
                                    item ->
                                        Map.of(
                                            "kind",
                                            item.path("kind").asText(),
                                            "name",
                                            item.path("name").asText()))
                                .toList()))))
        .andExpect(status().isOk());
    mockMvc
        .perform(
            post("/api/me/config-sync/check-import")
                .cookie(owner.cookie())
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    objectMapper.writeValueAsString(
                        Map.of(
                            "yaml",
                            "format: kk-studio-user-config-v1\nenvironments:\n  - name: fresh\n    daemonConfig: {}\n"))))
        .andExpect(status().isOk());
    for (String name : List.of("retired/a", "root")) {
      String body =
          mockMvc
              .perform(
                  post("/api/me/config-sync/export")
                      .cookie(owner.cookie())
                      .contentType(MediaType.APPLICATION_JSON)
                      .content(
                          objectMapper.writeValueAsString(
                              Map.of("items", List.of(Map.of("kind", "agents", "name", name))))))
              .andExpect(status().isConflict())
              .andReturn()
              .getResponse()
              .getContentAsString();
      assertTrue(body.contains("AGENT_ENVIRONMENT_UNAVAILABLE"));
      assertTrue(body.contains("rebound"));
    }
  }

  @Test
  void localAgentRoundTripsBetweenOwnersWithFlatPortableFieldsAndRejectsBuiltinFields()
      throws Exception {
    User source = createUser("config-sync-local-source");
    User destination = createUser("config-sync-local-destination");
    String name = "portable_local_" + unique();
    insertSkill(source, "Git Helper");
    Long destinationSkill = insertSkill(destination, "Git Helper");
    String sourceYaml =
        localAgentYaml(name)
            .replace("    runtime: claude\n", "    runtime: claude\n    allowDelegation: true\n");

    JsonNode created = importYaml(source.cookie(), sourceYaml, false);
    assertTrue(named(created.path("imported"), "portable-env/" + name));
    assertEquals("local", agent(source.cookie(), name).path("driver").asText());

    String portable = exportYaml(source.cookie(), "agents", "portable-env/" + name);
    Map<String, Object> document = ConfigSyncTestSupport.parseYaml(portable);
    assertEquals("kk-studio-user-config-v1", document.get("format"));
    assertEquals(List.of("format", "agents", "environments"), List.copyOf(document.keySet()));
    @SuppressWarnings("unchecked")
    Map<String, Object> agent = ((List<Map<String, Object>>) document.get("agents")).getFirst();
    assertEquals(
        List.of(
            "name",
            "description",
            "driver",
            "environmentName",
            "runtime",
            "model",
            "effort",
            "nativeAgent",
            "launchArgs",
            "skills",
            "allowDelegation"),
        List.copyOf(agent.keySet()));
    assertEquals("local", agent.get("driver"));
    assertEquals("portable-env", agent.get("environmentName"));
    assertEquals("claude", agent.get("runtime"));
    assertEquals("sonnet", agent.get("model"));
    assertEquals("high", agent.get("effort"));
    assertEquals("general-purpose", agent.get("nativeAgent"));
    assertEquals(List.of("--verbose"), agent.get("launchArgs"));
    assertEquals(List.of("Git Helper"), agent.get("skills"));

    JsonNode copied = importYaml(destination.cookie(), portable, false);
    assertTrue(named(copied.path("imported"), "portable-env/" + name));
    JsonNode sourceAgent = agent(source.cookie(), name);
    JsonNode destinationAgent = agent(destination.cookie(), name);
    assertEquals("local", destinationAgent.path("driver").asText());
    assertEquals("claude", destinationAgent.path("runtime").asText());
    assertEquals("sonnet", destinationAgent.path("model").asText());
    assertEquals("high", destinationAgent.path("effort").asText());
    assertEquals("general-purpose", destinationAgent.path("nativeAgent").asText());
    assertEquals(List.of("--verbose"), textList(destinationAgent.path("launchArgs")));
    assertEquals(List.of(destinationSkill.toString()), textList(destinationAgent.path("skillIds")));
    assertFalse(destinationAgent.path("useProjectSkills").asBoolean());
    assertTrue(destinationAgent.path("allowDelegation").asBoolean());
    assertNotEquals(sourceAgent.path("id").asText(), destinationAgent.path("id").asText());
    String destinationEnvironmentId = destinationAgent.path("environmentId").asText();
    assertNotNull(destinationEnvironmentId);
    assertNotEquals(sourceAgent.path("environmentId").asText(), destinationEnvironmentId);
    JsonNode destinationEnvironments =
        getDataWithCookie("/api/platform/environments", destination.cookie());
    assertTrue(destinationEnvironments.findValuesAsString("id").contains(destinationEnvironmentId));

    String invalid =
        localAgentYaml(name + "_invalid")
            .replace(
                "    runtime: claude\n",
                "    defaultModelName: foreign-model\n    runtime: claude\n");
    mockMvc
        .perform(
            post("/api/me/config-sync/check-import")
                .cookie(destination.cookie())
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(Map.of("yaml", invalid))))
        .andExpect(status().isBadRequest());
    assertNull(agent(destination.cookie(), name + "_invalid"));

    // Each case violates a different runtime rule, with the other fields valid.
    Map<String, Map<String, Object>> invalidLocalAgents =
        Map.of(
            "portable-unknown-runtime", Map.of("runtime", "unknown-runtime"),
            "portable-pi-args", Map.of("runtime", "pi", "launchArgs", List.of("--verbose")),
            "portable-native-agent", Map.of("runtime", "codex", "nativeAgent", "reviewer"));
    for (var entry : invalidLocalAgents.entrySet()) {
      String invalidName = entry.getKey();
      Map<String, Object> fields = new LinkedHashMap<>(entry.getValue());
      fields.put("name", invalidName);
      fields.put("driver", "local");
      fields.put("environmentName", "portable-env");
      String invalidYaml =
          new ConfigSyncYaml()
              .dump(Map.of("format", "kk-studio-user-config-v1", "agents", List.of(fields)));
      var previewError =
          mockMvc
              .perform(
                  post("/api/me/config-sync/check-import")
                      .cookie(destination.cookie())
                      .contentType(MediaType.APPLICATION_JSON)
                      .content(objectMapper.writeValueAsString(Map.of("yaml", invalidYaml))))
              .andExpect(status().isBadRequest())
              .andReturn();
      var applicationError =
          mockMvc
              .perform(
                  post("/api/me/config-sync/import")
                      .cookie(destination.cookie())
                      .contentType(MediaType.APPLICATION_JSON)
                      .content(objectMapper.writeValueAsString(Map.of("yaml", invalidYaml))))
              .andExpect(status().isBadRequest())
              .andReturn();
      String safeDetail = "agents entry is invalid: " + invalidName;
      assertEquals(safeDetail, envelope(previewError).path("detail").asText());
      assertEquals(safeDetail, envelope(applicationError).path("detail").asText());
      assertNull(agent(destination.cookie(), invalidName));
    }
  }

  @Test
  void skillsTravelByCurrentNameAndMissingOnesAreConfirmedAndSkipped() throws Exception {
    User source = createUser("config-sync-skill-source");
    User empty = createUser("config-sync-skill-empty");
    User partial = createUser("config-sync-skill-partial");
    String name = "portable_skills_" + unique();
    String key = "portable-env/" + name;
    Long renamed = insertSkill(source, "old-name");
    insertSkill(source, "alpha");
    insertSkill(source, "source-only");
    importYaml(
        source.cookie(),
        localAgentYaml(name)
            .replace(
                "skills: [Git Helper]",
                "skills: [source-only, old-name, alpha]\n    useProjectSkills: true"),
        false);
    jdbc.update("update skill set name = 'Renamed' where id = ?", renamed);

    String portable = exportYaml(source.cookie(), "agents", key);
    @SuppressWarnings("unchecked")
    Map<String, Object> exported =
        ((List<Map<String, Object>>) parseYaml(portable).get("agents")).getFirst();
    assertEquals(List.of("source-only", "Renamed", "alpha"), exported.get("skills"));
    assertEquals(true, exported.get("useProjectSkills"));

    // An empty library keeps the Agent, but only after the owner confirms the skipped skills.
    JsonNode check =
        data(
            mockMvc
                .perform(
                    post("/api/me/config-sync/check-import")
                        .cookie(empty.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("yaml", portable))))
                .andExpect(status().isOk())
                .andReturn());
    assertTrue(named(check.path("created"), key));
    assertEquals(
        List.of("missing skill: source-only", "missing skill: Renamed", "missing skill: alpha"),
        check.path("skipped").findValuesAsString("reason"));
    mockMvc
        .perform(
            post("/api/me/config-sync/import")
                .cookie(empty.cookie())
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(Map.of("yaml", portable))))
        .andExpect(status().isBadRequest());
    assertNull(agent(empty.cookie(), name));
    JsonNode emptyResult = importYaml(empty.cookie(), portable, true);
    assertTrue(named(emptyResult.path("imported"), key));
    assertEquals(3, emptyResult.path("skipped").size());
    assertTrue(agent(empty.cookie(), name).path("skillIds").isEmpty());
    assertTrue(agent(empty.cookie(), name).path("useProjectSkills").asBoolean());

    // Remaining skills keep their order and resolve to the importing owner's rows.
    Long alpha = insertSkill(partial, "alpha");
    Long renamedCopy = insertSkill(partial, "Renamed");
    JsonNode partialResult = importYaml(partial.cookie(), portable, true);
    assertEquals(
        List.of("missing skill: source-only"),
        partialResult.path("skipped").findValuesAsString("reason"));
    assertEquals(
        List.of(renamedCopy.toString(), alpha.toString()),
        textList(agent(partial.cookie(), name).path("skillIds")));
  }

  private Long insertSkill(User user, String name) {
    return SkillTestData.insertSkill(JdbcClient.create(jdbc), user.id(), name);
  }

  @Test
  void modelImportCannotResolveAnotherOwnersProvider() throws Exception {
    User user = createUser("config-sync-model-owner");
    String adminProvider = "other_owner_provider_" + unique();
    importYaml(
        null,
        "format: kk-studio-user-config-v1\nproviders:\n"
            + "  - name: "
            + adminProvider
            + "\n"
            + "    providerType: openai\n",
        false);

    String modelName = "foreign_provider_model_" + unique();
    Map<String, Object> model = new LinkedHashMap<>();
    model.put("kind", "MODEL");
    model.put("name", modelName);
    model.put("providerName", adminProvider);
    model.put("modelId", "wire-model");
    var modelConfig = modelConfig("{}", "1.25");
    modelConfig.getPricing().setRules(new ArrayList<>());
    modelConfig.getPricing().setChanges(new ArrayList<>());
    model.put("config", new ConfigSyncYaml().toMap(modelConfig, "model.config"));
    String yaml =
        new ConfigSyncYaml()
            .dump(Map.of("format", "kk-studio-user-config-v1", "models", List.of(model)));

    JsonNode result = importYaml(user.cookie(), yaml, true);

    assertTrue(result.path("skipped").findValuesAsString("name").contains(modelName));
    Integer foreignRows =
        jdbc.queryForObject(
            "select count(*) from model where owner_user_id = ? and name = ?",
            Integer.class,
            user.id(),
            modelName);
    assertEquals(0, foreignRows);
    assertNull(findModel(user.cookie(), modelName));
    assertNull(findProvider(user.cookie(), adminProvider));
    assertNotNull(findProvider(null, adminProvider));
  }

  @Test
  void environmentRoundTripPreservesOrdinaryMcpWithoutSecretsOrDaemonIdentity() throws Exception {
    User target = createUser("config-sync-environment-target");
    String name = "portable_mcp_" + unique();
    String secret = "private-mcp-" + unique();
    String sourceId =
        postData(
                "/api/platform/environments",
                Map.of(
                    "name", name,
                    "daemonConfig",
                        Map.of(
                            "mcpServers",
                            Map.of("mcp", Map.of("type", "stdio", "command", "mcp-test"))),
                    "mcpSecretPatch",
                        Map.of(
                            "mcp",
                            Map.of(
                                "env",
                                Map.of(
                                    "PRIVATE_VALUE",
                                    Map.of("operation", "SET", "value", secret))))))
            .path("id")
            .asText();
    String file = exportYaml(null, "environments", name);
    assertTrue(file.contains("mcp-test"));
    assertFalse(file.contains(secret));
    assertFalse(file.contains("PRIVATE_VALUE"));
    assertFalse(file.contains(sourceId));
    JsonNode result = importYaml(target.cookie(), file, false);
    assertTrue(named(result.path("imported"), name));
    assertTrue(named(result.path("credentialsRequired"), name));
    JsonNode imported = find(get("/api/platform/environments"), target.cookie(), name);
    assertNotEquals(sourceId, imported.path("id").asText());
    assertEquals("mcp-test", imported.at("/daemonConfig/mcpServers/mcp/command").asText());
  }

  @Test
  void builtinRoundTripResolvesGroupMembersAndSubagentToTargetIds() throws Exception {
    User target = createUser("config-sync-builtin-target");
    var yaml = new ConfigSyncYaml();
    Map<String, Object> document =
        Map.of(
            "format", "kk-studio-user-config-v1",
            "providers", List.of(Map.of("name", "portable-provider", "providerType", "openai")),
            "models",
                List.of(
                    Map.of(
                        "kind",
                        "GROUP",
                        "name",
                        "portable-group",
                        "group",
                        Map.of(
                            "members",
                            List.of(Map.of("modelName", "portable-model", "variant", "default")),
                            "fallbackStatusCodes",
                            List.of(429),
                            "cooldownSeconds",
                            0)),
                    Map.of(
                        "kind",
                        "MODEL",
                        "name",
                        "portable-model",
                        "providerName",
                        "portable-provider",
                        "modelId",
                        "gpt-test",
                        "config",
                        yaml.toMap(modelConfig("{}", "1.25"), "model.config"))),
            "environments", List.of(Map.of("name", "portable-env", "daemonConfig", Map.of())),
            "agents",
                List.of(
                    Map.of(
                        "name",
                        "portable-root",
                        "driver",
                        "builtin",
                        "defaultModelName",
                        "portable-group",
                        "systemPrompt",
                        "portable prompt",
                        "subagents",
                        List.of(Map.of("name", "portable-child", "environment", "portable-env"))),
                    Map.of(
                        "name",
                        "portable-child",
                        "driver",
                        "local",
                        "environmentName",
                        "portable-env",
                        "runtime",
                        "claude")));
    importYaml(null, yaml.dump(document), false);
    String exported = exportYaml(null, "agents", "portable-root");
    assertTrue(exported.contains("variant: default"));
    assertTrue(exported.contains("portable prompt"));
    assertTrue(exported.contains("environmentName: portable-env"));
    JsonNode imported = importYaml(target.cookie(), exported, false);
    assertEquals(6, imported.path("imported").size());
    JsonNode group = findModel(target.cookie(), "portable-group");
    String groupId = group.path("id").asText();
    JsonNode members = group.path("group").path("members");
    assertEquals(1, members.size());
    assertEquals("portable-model", members.path(0).path("modelName").asText());
    assertEquals("default", members.path(0).path("variant").asText());
    String memberId = findModel(target.cookie(), "portable-model").path("id").asText();
    assertNotEquals(findModel(null, "portable-model").path("id").asText(), memberId);
    assertEquals(
        Long.valueOf(memberId),
        jdbc.queryForObject(
            "select member_model_id from model_group_member where owner_user_id=? and group_model_id=?",
            Long.class,
            target.id(),
            Long.valueOf(groupId)));
    JsonNode parent = agent(target.cookie(), "portable-root");
    assertEquals(groupId, parent.path("defaultModelId").asText());
    assertEquals(
        List.of(agent(target.cookie(), "portable-child").path("id").asText()),
        textList(parent.path("subagentIds")));
    assertNotEquals(agent(null, "portable-root").path("id").asText(), parent.path("id").asText());
  }

  @Test
  void builtinAgentExportsCurrentModelNameAndRoundTripsToEmptyOwner() throws Exception {
    User target = createUser("sync-colon-target");
    var yaml = new ConfigSyncYaml();
    ModelConfigDTO modelConfig = modelConfig("{}", "1.25");
    ModelVariantDTO defaultVariant = modelConfig.getVariants().getFirst();
    ModelVariantDTO highVariant = new ModelVariantDTO();
    highVariant.setId("high");
    highVariant.setPromptCacheRetention(PromptCacheRetention.NONE);
    highVariant.setProtocolOptionsJson("{}");
    modelConfig.setVariants(List.of(defaultVariant, highVariant));
    Map<String, Object> document =
        Map.of(
            "format", "kk-studio-user-config-v1",
            "providers", List.of(Map.of("name", "colon-provider", "providerType", "openai")),
            "models",
                List.of(
                    Map.of(
                        "kind",
                        "MODEL",
                        "name",
                        "llama3:8b",
                        "providerName",
                        "colon-provider",
                        "modelId",
                        "wire:llama",
                        "config",
                        yaml.toMap(modelConfig, "model.config"))),
            "environments", List.of(Map.of("name", "colon-env", "daemonConfig", Map.of())),
            "agents",
                List.of(
                    Map.of(
                        "name",
                        "colon-root",
                        "driver",
                        "builtin",
                        "defaultModelName",
                        "llama3:8b",
                        "variant",
                        "high",
                        "systemPrompt",
                        "colon prompt",
                        "subagents",
                        List.of(Map.of("name", "colon-child", "environment", "colon-env"))),
                    Map.of(
                        "name",
                        "colon-child",
                        "driver",
                        "local",
                        "environmentName",
                        "colon-env",
                        "runtime",
                        "claude")));
    importYaml(null, yaml.dump(document), false);
    String exported = exportYaml(null, "agents", "colon-root");
    assertTrue(exported.contains("defaultModelName: llama3:8b"), exported);
    assertTrue(exported.contains("variant: high"), exported);
    assertTrue(exported.contains("name: colon-child"), exported);

    JsonNode imported = importYaml(target.cookie(), exported, false);
    assertEquals(5, imported.path("imported").size());
    JsonNode model = findModel(target.cookie(), "llama3:8b");
    assertNotNull(model, "imported model must keep its colon-containing name");
    JsonNode parent = agent(target.cookie(), "colon-root");
    assertEquals(model.path("id").asText(), parent.path("defaultModelId").asText());
    assertEquals("high", parent.path("variant").asText());
    assertEquals(
        List.of(agent(target.cookie(), "colon-child").path("id").asText()),
        textList(parent.path("subagentIds")));
  }

  @Test
  void sameNamedLocalAgentsRoundTripWithStableRenamedReferences() throws Exception {
    User source = createUser("naming-source");
    User target = createUser("naming-target");
    ConfigSyncYaml yaml = new ConfigSyncYaml();
    Map<String, Object> document =
        Map.of(
            "format", "kk-studio-user-config-v1",
            "providers", List.of(Map.of("name", "p", "providerType", "openai")),
            "models",
                List.of(
                    Map.of(
                        "kind",
                        "MODEL",
                        "name",
                        "m",
                        "providerName",
                        "p",
                        "modelId",
                        "test",
                        "config",
                        yaml.toMap(modelConfig("{}", "1.25"), "model.config"))),
            "environments",
                List.of(
                    Map.of("name", "archlinux", "daemonConfig", Map.of()),
                    Map.of("name", "mi-ubuntu", "daemonConfig", Map.of())),
            "agents",
                List.of(
                    Map.of(
                        "name",
                        "pi",
                        "driver",
                        "local",
                        "environmentName",
                        "archlinux",
                        "runtime",
                        "pi"),
                    Map.of(
                        "name",
                        "pi",
                        "driver",
                        "local",
                        "environmentName",
                        "mi-ubuntu",
                        "runtime",
                        "pi"),
                    Map.of(
                        "name",
                        "root-a",
                        "driver",
                        "builtin",
                        "defaultModelName",
                        "m",
                        "subagents",
                        List.of(Map.of("name", "pi", "environment", "archlinux"))),
                    Map.of(
                        "name",
                        "root-b",
                        "driver",
                        "builtin",
                        "defaultModelName",
                        "m",
                        "subagents",
                        List.of(Map.of("name", "pi", "environment", "mi-ubuntu")))));
    JsonNode imported = importYaml(source.cookie(), yaml.dump(document), false);
    assertEquals(8, imported.path("imported").size());
    String childA = textList(agent(source.cookie(), "root-a").path("subagentIds")).getFirst();
    String childB = textList(agent(source.cookie(), "root-b").path("subagentIds")).getFirst();
    assertNotEquals(childA, childB);
    User twinsTarget = createUser("naming-twins-target");
    importYaml(twinsTarget.cookie(), exportRootPair(source), false);
    JsonNode twins = getDataWithCookie("/api/platform/agents", twinsTarget.cookie());
    long twinsCount =
        StreamSupport.stream(twins.spliterator(), false)
            .filter(a -> "pi".equals(a.path("name").asText()))
            .count();
    assertEquals(2, twinsCount);
    jdbc.update("update agent set name='renamed-pi' where id=?", Long.valueOf(childA));
    jdbc.update(
        "update environment set name='renamed-arch' where owner_user_id=? and name='archlinux'",
        source.id());
    assertEquals(List.of(childA), textList(agent(source.cookie(), "root-a").path("subagentIds")));
    String portable = exportRootPair(source);
    importYaml(target.cookie(), portable, false);
    JsonNode first = agent(target.cookie(), "root-a");
    JsonNode second = agent(target.cookie(), "root-b");
    String firstId = textList(first.path("subagentIds")).getFirst();
    String secondId = textList(second.path("subagentIds")).getFirst();
    assertNotEquals(firstId, secondId);
    JsonNode firstChild = agentById(target.cookie(), firstId);
    assertEquals("renamed-pi", firstChild.path("name").asText());
    assertEquals("renamed-arch", firstChild.path("environmentName").asText());
    assertEquals(
        "mi-ubuntu", agentById(target.cookie(), secondId).path("environmentName").asText());
  }

  private String exportRootPair(User source) throws Exception {
    return data(mockMvc
            .perform(
                post("/api/me/config-sync/export")
                    .cookie(source.cookie())
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        objectMapper.writeValueAsString(
                            Map.of(
                                "items",
                                List.of(
                                    Map.of("kind", "agents", "name", "root-a"),
                                    Map.of("kind", "agents", "name", "root-b"))))))
            .andExpect(status().isOk())
            .andReturn())
        .path("yaml")
        .asText();
  }

  private User createUser(String username) {
    String password = "config-sync-test-password";
    var created = accounts.create(username, password, StudioRole.USER);
    String token = accounts.login(username, password).token();
    return new User(created.id(), new MockCookie(StudioBrowserSession.COOKIE, token));
  }

  private JsonNode importYaml(Cookie cookie, String yaml, boolean allowPartial) throws Exception {
    Map<String, Object> requestBody = new LinkedHashMap<>();
    requestBody.put("yaml", yaml);
    if (allowPartial) {
      requestBody.put("allowPartial", true);
    }
    var request =
        post("/api/me/config-sync/import")
            .contentType(MediaType.APPLICATION_JSON)
            .content(objectMapper.writeValueAsString(requestBody));
    if (cookie != null) {
      request.cookie(cookie);
    }
    return data(mockMvc.perform(request).andExpect(status().isOk()).andReturn());
  }

  private String exportYaml(Cookie cookie, String kind, String name) throws Exception {
    var request =
        post("/api/me/config-sync/export")
            .contentType(MediaType.APPLICATION_JSON)
            .content(
                objectMapper.writeValueAsString(
                    Map.of("items", List.of(Map.of("kind", kind, "name", name)))));
    if (cookie != null) {
      request.cookie(cookie);
    }
    return data(mockMvc.perform(request).andExpect(status().isOk()).andReturn())
        .path("yaml")
        .asText();
  }

  private JsonNode agent(Cookie cookie, String name) throws Exception {
    return find(get("/api/platform/agents"), cookie, name);
  }

  private JsonNode agentById(Cookie cookie, String id) throws Exception {
    return StreamSupport.stream(
            getDataWithCookie("/api/platform/agents", cookie).spliterator(), false)
        .filter(agent -> id.equals(agent.path("id").asText()))
        .findFirst()
        .orElseThrow();
  }

  private JsonNode findProvider(Cookie cookie, String name) throws Exception {
    return find(get("/api/platform/providers"), cookie, name);
  }

  private JsonNode findModel(Cookie cookie, String name) throws Exception {
    JsonNode models = getDataWithCookie("/api/platform/models", cookie);
    for (JsonNode model : models) {
      if (name.equals(model.path("name").asText())) {
        return model;
      }
    }
    return null;
  }

  private JsonNode find(MockHttpServletRequestBuilder request, Cookie cookie, String name)
      throws Exception {
    if (cookie != null) {
      request.cookie(cookie);
    }
    JsonNode results = data(mockMvc.perform(request).andExpect(status().isOk()).andReturn());
    for (JsonNode result : results) {
      if (name.equals(result.path("name").asText())) {
        return result;
      }
    }
    return null;
  }

  private JsonNode getDataWithCookie(String path, Cookie cookie) throws Exception {
    var request = get(path);
    if (cookie != null) {
      request.cookie(cookie);
    }
    return data(mockMvc.perform(request).andExpect(status().isOk()).andReturn());
  }

  private static String localAgentYaml(String name) {
    return "format: kk-studio-user-config-v1\nenvironments:\n"
        + "  - name: portable-env\n"
        + "    daemonConfig: {}\n"
        + "agents:\n"
        + "  - name: "
        + name
        + "\n"
        + "    description: portable local agent\n"
        + "    driver: local\n"
        + "    environmentName: portable-env\n"
        + "    runtime: claude\n"
        + "    model: sonnet\n"
        + "    effort: high\n"
        + "    nativeAgent: general-purpose\n"
        + "    launchArgs: [--verbose]\n"
        + "    skills: [Git Helper]\n";
  }

  private static boolean named(JsonNode refs, String name) {
    return refs.findValuesAsString("name").contains(name);
  }

  private static List<String> textList(JsonNode array) {
    List<String> values = new ArrayList<>();
    array.forEach(node -> values.add(node.asText()));
    return values;
  }

  private record User(Long id, Cookie cookie) {}

  private static String unique() {
    return UUID.randomUUID().toString().substring(0, 8);
  }
}
