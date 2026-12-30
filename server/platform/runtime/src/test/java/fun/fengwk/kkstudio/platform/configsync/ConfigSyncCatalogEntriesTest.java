package fun.fengwk.kkstudio.platform.configsync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupConfigDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.SingleModelCreateDTO;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncKind;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncSkipped;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Tests catalog entry conversion, skip decisions, and hard validation boundaries. */
class ConfigSyncCatalogEntriesTest {

  private final ConfigSyncYaml yaml = new ConfigSyncYaml();
  private final ConfigSyncCatalogEntries entries =
      new ConfigSyncCatalogEntries(
          yaml,
          ConfigSyncFixtures.PROVIDER_SERVICE,
          ConfigSyncFixtures.MODEL_SERVICE,
          ConfigSyncFixtures.AGENT_SERVICE);

  // Supported providers parse; unknown protocols are skipped but still reserve identity.
  @Test
  void parsesProviderAndSkipsUnsupportedProtocolsAfterDeclaringTheirNames() {
    List<ConfigSyncSkipped> skipped = new ArrayList<>();
    List<String> declared = new ArrayList<>();
    var provider =
        entries.parseProvider(
            entry(Map.of("name", "p", "providerType", "openai")), skipped, declared);

    assertEquals("p", provider.name());
    assertEquals(List.of("p"), declared);
    assertTrue(skipped.isEmpty());

    assertNull(
        entries.parseProvider(
            entry(Map.of("name", "future", "providerType", "future-protocol")), skipped, declared));
    assertEquals(List.of("p", "future"), declared);
    assertEquals(ConfigSyncKind.PROVIDERS, skipped.getFirst().getKind());
    assertEquals("unsupported provider protocol", skipped.getFirst().getReason());
  }

  @Test
  void unknownProtocolSkipsTimeoutButNotCredentialCheck() {
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("name", "future");
    fields.put("providerType", "future-protocol");
    fields.put("modelCallTimeoutMillis", true);
    List<ConfigSyncSkipped> skipped = new ArrayList<>();
    List<String> declared = new ArrayList<>();
    assertNull(entries.parseProvider(entry(fields), skipped, declared));
    assertEquals(List.of("future"), declared);
    assertEquals(
        List.of("unsupported provider protocol"),
        skipped.stream().map(ConfigSyncSkipped::getReason).toList());
    fields.put("providerType", "openai");
    assertTrue(
        assertThrows(
                DomainException.class,
                () -> entries.parseProvider(entry(fields), new ArrayList<>(), new ArrayList<>()))
            .getMessage()
            .contains("modelCallTimeoutMillis must be an integer"));
    fields.put("providerType", "future-protocol");
    fields.put("credential", "not-for-import");
    assertTrue(
        assertThrows(
                DomainException.class,
                () -> entries.parseProvider(entry(fields), new ArrayList<>(), new ArrayList<>()))
            .getMessage()
            .contains("credential is not portable"));
  }

  // Credentials and invalid known values fail, while unknown provider fields skip the entry.
  @Test
  void rejectsNonPortableAndInvalidProviderFieldsAndSkipsUnknownEntryFields() {
    Map<String, Object> credential = new LinkedHashMap<>();
    credential.put("name", "p");
    credential.put("providerType", "openai");
    credential.put("credential", "not-for-import");
    DomainException credentialError =
        assertThrows(
            DomainException.class,
            () -> entries.parseProvider(entry(credential), new ArrayList<>(), new ArrayList<>()));
    assertTrue(credentialError.getMessage().contains("credential is not portable"));
    assertThrows(
        DomainException.class,
        () ->
            entries.parseProvider(
                entry(Map.of("name", "p", "providerType", "  ")),
                new ArrayList<>(),
                new ArrayList<>()));

    Map<String, Object> unknown = new LinkedHashMap<>();
    unknown.put("name", "p");
    unknown.put("providerType", "openai");
    unknown.put("future", true);
    List<ConfigSyncSkipped> skipped = new ArrayList<>();
    assertNull(entries.parseProvider(entry(unknown), skipped, new ArrayList<>()));
    assertEquals("unsupported field: providers[0].future", skipped.getFirst().getReason());
  }

  // Both model kinds convert correctly, and unknown nested properties skip the model.
  @Test
  void parsesModelsAndSkipsUnknownNestedConfiguration() {
    Map<String, Object> fixture =
        yaml.parse(ConfigSyncFixtures.resourceYaml("model-config-block.yaml"));
    Map<String, Object> config = (Map<String, Object>) fixture.get("config");
    Map<String, Object> model = new LinkedHashMap<>();
    model.put("name", "m");
    model.put("kind", "MODEL");
    model.put("providerName", "p");
    model.put("modelId", "gpt");
    model.put("config", config);
    var parsed = entries.parseModel(entry(model), new ArrayList<>(), new ArrayList<>());
    assertTrue(parsed.properties() instanceof SingleModelCreateDTO);
    assertEquals("p", parsed.providerName());

    Map<String, Object> group = new LinkedHashMap<>();
    group.put("name", "g");
    group.put("kind", "GROUP");
    group.put(
        "group",
        Map.of(
            "members",
            List.of(Map.of("modelName", "m", "variant", "default")),
            "fallbackStatusCodes",
            List.of(),
            "cooldownSeconds",
            0));
    var groupSpec = entries.parseModel(entry(group), new ArrayList<>(), new ArrayList<>());
    assertTrue(groupSpec.properties() instanceof ModelGroupCreateDTO);
    assertTrue(groupSpec.group() instanceof ModelGroupConfigDTO);
    assertNull(groupSpec.providerName());

    Map<String, Object> unknownConfig = new LinkedHashMap<>(config);
    unknownConfig.put("future", true);
    Map<String, Object> unknownModel = new LinkedHashMap<>(model);
    unknownModel.put("config", unknownConfig);
    List<ConfigSyncSkipped> skipped = new ArrayList<>();
    assertNull(entries.parseModel(entry(unknownModel), skipped, new ArrayList<>()));
    assertEquals("unsupported field: providers[0].config.future", skipped.getFirst().getReason());
  }

  // Invalid model kinds and incompatible agent-driver fields are hard errors.
  @Test
  void rejectsInvalidModelKindsAndAgentDriverSpecificFields() {
    assertThrows(
        DomainException.class,
        () ->
            entries.parseModel(
                entry(Map.of("name", "m", "kind", "unknown")),
                new ArrayList<>(),
                new ArrayList<>()));

    Map<String, Object> builtin = new LinkedHashMap<>();
    builtin.put("name", "builtin-agent");
    builtin.put("driver", "builtin");
    builtin.put("defaultModelName", "m");
    builtin.put("tools", List.of("search"));
    builtin.put("skills", List.of());
    builtin.put("subagents", List.of());
    var agent = entries.parseAgent(entry(builtin), new ArrayList<>(), new ArrayList<>());
    assertEquals("m", agent.builtinModel().modelName());
    assertEquals(List.of("search"), agent.properties().getTools());

    Map<String, Object> local = new LinkedHashMap<>();
    local.put("name", "local-agent");
    local.put("driver", "local");
    local.put("environmentName", "dev-env");
    local.put("runtime", "codex");
    local.put("launchArgs", List.of("--safe"));
    var localAgent = entries.parseAgent(entry(local), new ArrayList<>(), new ArrayList<>());
    assertNull(localAgent.builtinModel());
    assertEquals("dev-env", localAgent.environmentName());
    assertEquals("codex", localAgent.properties().getRuntime());
    assertEquals(List.of(), localAgent.subagentNames());

    Map<String, Object> localDefault = new LinkedHashMap<>();
    localDefault.put("name", "local-agent");
    localDefault.put("driver", "local");
    localDefault.put("environmentName", "dev-env");
    localDefault.put("defaultModelName", "m");
    assertThrows(
        DomainException.class,
        () -> entries.parseAgent(entry(localDefault), new ArrayList<>(), new ArrayList<>()));

    Map<String, Object> localSubagents = new LinkedHashMap<>();
    localSubagents.put("name", "local-agent");
    localSubagents.put("driver", "local");
    localSubagents.put("environmentName", "dev-env");
    localSubagents.put("subagents", List.of());
    assertThrows(
        DomainException.class,
        () -> entries.parseAgent(entry(localSubagents), new ArrayList<>(), new ArrayList<>()));

    Map<String, Object> localMissingEnvironment = new LinkedHashMap<>();
    localMissingEnvironment.put("name", "local-agent");
    localMissingEnvironment.put("driver", "local");
    localMissingEnvironment.put("runtime", "claude");
    assertThrows(
        DomainException.class,
        () ->
            entries.parseAgent(
                entry(localMissingEnvironment), new ArrayList<>(), new ArrayList<>()));

    Map<String, Object> builtinWithEnvironment = new LinkedHashMap<>();
    builtinWithEnvironment.put("name", "builtin-agent");
    builtinWithEnvironment.put("driver", "builtin");
    builtinWithEnvironment.put("defaultModelName", "m");
    builtinWithEnvironment.put("environmentName", "dev-env");
    assertThrows(
        DomainException.class,
        () ->
            entries.parseAgent(
                entry(builtinWithEnvironment), new ArrayList<>(), new ArrayList<>()));

    Map<String, Object> unknownDriver = new LinkedHashMap<>();
    unknownDriver.put("name", "agent");
    unknownDriver.put("driver", "remote");
    assertThrows(
        DomainException.class,
        () -> entries.parseAgent(entry(unknownDriver), new ArrayList<>(), new ArrayList<>()));
  }

  // Agent list fields accept only a list whose entries are strings.
  @Test
  void agentStringListsRejectWrongContainerAndElementTypes() {
    Map<String, Object> wrongContainer = new LinkedHashMap<>();
    wrongContainer.put("name", "a");
    wrongContainer.put("driver", "builtin");
    wrongContainer.put("defaultModelName", "m");
    wrongContainer.put("tools", "search");
    assertThrows(
        DomainException.class,
        () -> entries.parseAgent(entry(wrongContainer), new ArrayList<>(), new ArrayList<>()));

    Map<String, Object> wrongElement = new LinkedHashMap<>();
    wrongElement.put("name", "a");
    wrongElement.put("driver", "builtin");
    wrongElement.put("defaultModelName", "m");
    wrongElement.put("tools", List.of(1));
    assertThrows(
        DomainException.class,
        () -> entries.parseAgent(entry(wrongElement), new ArrayList<>(), new ArrayList<>()));
  }

  private static ConfigSyncEntry entry(Map<String, Object> values) {
    return new ConfigSyncEntry(values, "providers[0]");
  }
}
