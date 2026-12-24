package fun.fengwk.kkstudio.platform.configsync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.simple.JdbcClient;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.entry.ModelSelection;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.platform.catalog.definition.Agent;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentNameReference;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRepository;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentService;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentEditablePropertiesDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentUpdateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ProviderCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.SingleModelCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.model.Model;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRepository;
import fun.fengwk.kkstudio.platform.catalog.model.ModelService;
import fun.fengwk.kkstudio.platform.catalog.provider.ProviderRepository;
import fun.fengwk.kkstudio.platform.catalog.provider.ProviderService;
import fun.fengwk.kkstudio.platform.environment.EnvironmentService;
import fun.fengwk.kkstudio.platform.environment.dto.DaemonConfigDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentCreateDTO;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginAgentDependencies;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginConfigurationService;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Verify planned create-only writes, provider locking, and imported Agent edge handling. */
class ConfigSyncApplierTest {

  private final JdbcClient jdbc = mock(JdbcClient.class);
  private final JdbcClient.StatementSpec lock = mock(JdbcClient.StatementSpec.class);
  private final JdbcClient.MappedQuerySpec<Boolean> lockResult =
      mock(JdbcClient.MappedQuerySpec.class);
  private final ProviderService providers = mock(ProviderService.class);
  private final ProviderRepository providerRepository = mock(ProviderRepository.class);
  private final ModelRepository models = mock(ModelRepository.class);
  private final ModelService modelService = mock(ModelService.class);
  private final AgentRepository agents = mock(AgentRepository.class);
  private final AgentService agentService = mock(AgentService.class);
  private final EnvironmentService environments = mock(EnvironmentService.class);
  private final PluginConfigurationService plugins = mock(PluginConfigurationService.class);
  private final PluginAgentDependencies pluginAgentDependencies =
      mock(PluginAgentDependencies.class);

  private final ConfigSyncApplier applier =
      new ConfigSyncApplier(
          jdbc,
          providers,
          providerRepository,
          models,
          modelService,
          agents,
          agentService,
          environments,
          plugins,
          pluginAgentDependencies);

  @BeforeEach
  void configureTransactionLock() {
    when(jdbc.sql(anyString())).thenReturn(lock);
    when(lock.param(any())).thenReturn(lock);
    when(lock.query(Boolean.class)).thenReturn(lockResult);
    when(lockResult.single()).thenReturn(true);
  }

  // A planned Provider write follows acquisition of the transaction-scoped lock.
  @Test
  void createsProviderUnderTransactionAdvisoryLock() {
    ProviderCreateDTO properties = providerProperties("portable-provider");
    ConfigSyncParser.ProviderSpec provider =
        new ConfigSyncParser.ProviderSpec("portable-provider", properties);

    applier.apply(
        ConfigSyncFixtures.OWNER_USER_ID,
        plan(List.of(provider), List.of(), List.of(), List.of(), List.of()));

    var order = inOrder(lockResult, providers);
    order.verify(lockResult).single();
    order.verify(providers).createProvider(ConfigSyncFixtures.OWNER_USER_ID, properties);
  }

  // A mixed plan forwards each category and resolves imported Agent edges after creation.
  @Test
  void appliesAllPlanCategoriesAndCopiesAgentProperties() {
    UUID importedModelId = UUID.randomUUID();
    Model existingModel = Model.builder().id(importedModelId).build();
    when(models.getByName(ConfigSyncFixtures.OWNER_USER_ID, "builtin-model"))
        .thenReturn(existingModel);
    when(models.lockReferences(ConfigSyncFixtures.OWNER_USER_ID, List.of("builtin-model")))
        .thenReturn(List.of(existingModel));
    UUID pluginAgentId = UUID.randomUUID();
    Agent pluginAgent = Agent.builder().id(pluginAgentId).build();
    when(pluginAgentDependencies.declaredPortableAgentNames(
            "portable.plugin", 3L, "{\"enabled\":true}"))
        .thenReturn(Set.of("plugin-agent"));
    when(agents.getByReference(
            ConfigSyncFixtures.OWNER_USER_ID, new AgentNameReference("plugin-agent", null)))
        .thenReturn(pluginAgent);
    when(agents.getByIdForUpdate(ConfigSyncFixtures.OWNER_USER_ID, pluginAgentId))
        .thenReturn(pluginAgent);
    when(pluginAgentDependencies.importPortableValues(
            ConfigSyncFixtures.OWNER_USER_ID, "portable.plugin", 3L, "{\"enabled\":true}"))
        .thenReturn("{\"enabled\":true}");

    SingleModelCreateDTO modelProperties = new SingleModelCreateDTO();
    modelProperties.setName("portable-model");
    modelProperties.setProviderName("portable-provider");
    modelProperties.setModelId("model-id");
    modelProperties.setConfig(ConfigSyncFixtures.modelConfig());
    ConfigSyncParser.ModelSpec model =
        new ConfigSyncParser.ModelSpec("portable-model", null, modelProperties);
    DaemonConfigDTO daemonConfig = new DaemonConfigDTO();
    daemonConfig.setProxyUrl("http://127.0.0.1:7890");
    ConfigSyncParser.EnvironmentSpec environment =
        new ConfigSyncParser.EnvironmentSpec("portable-env", "note", daemonConfig);

    AgentEditablePropertiesDTO properties = editableProperties();
    ConfigSyncParser.AgentSpec leaf =
        new ConfigSyncParser.AgentSpec(
            "leaf", null, properties, List.of(), List.of("skill-b", "skill-a"), null);
    ConfigSyncParser.AgentSpec root =
        new ConfigSyncParser.AgentSpec(
            "root",
            new ModelSelection("builtin-model", "default"),
            properties,
            List.of("leaf"),
            List.of("skill-a"),
            null);
    ConfigSyncPlan plan =
        plan(
            List.of(
                new ConfigSyncParser.ProviderSpec(
                    "portable-provider", providerProperties("portable-provider"))),
            List.of(model),
            List.of(environment),
            List.of(leaf, root),
            List.of(new ConfigSyncPlan.PluginImport("portable.plugin", 3L, "{\"enabled\":true}")));
    UUID skillA = UUID.randomUUID();
    UUID skillB = UUID.randomUUID();
    when(agents.lockSkillsByName(ConfigSyncFixtures.OWNER_USER_ID, Set.of("skill-a", "skill-b")))
        .thenReturn(Map.of("skill-a", skillA, "skill-b", skillB));
    UUID leafId = UUID.randomUUID();
    UUID rootId = UUID.randomUUID();
    when(agents.getByReference(
            ConfigSyncFixtures.OWNER_USER_ID, new AgentNameReference("root", null)))
        .thenReturn(Agent.builder().id(rootId).version(7L).build());
    when(agents.getByReference(
            ConfigSyncFixtures.OWNER_USER_ID, new AgentNameReference("leaf", null)))
        .thenReturn(Agent.builder().id(leafId).build());

    applier.apply(ConfigSyncFixtures.OWNER_USER_ID, plan);

    var lockOrder = inOrder(agents, providers, models, modelService, environments, agentService);
    lockOrder.verify(agents).getByIdForUpdate(ConfigSyncFixtures.OWNER_USER_ID, pluginAgentId);
    lockOrder.verify(providers).createProvider(eq(ConfigSyncFixtures.OWNER_USER_ID), any());
    lockOrder
        .verify(models)
        .lockReferences(ConfigSyncFixtures.OWNER_USER_ID, List.of("builtin-model"));
    lockOrder.verify(modelService).createModel(ConfigSyncFixtures.OWNER_USER_ID, modelProperties);
    ArgumentCaptor<EnvironmentCreateDTO> environmentCaptor =
        ArgumentCaptor.forClass(EnvironmentCreateDTO.class);
    lockOrder
        .verify(environments)
        .create(eq(ConfigSyncFixtures.OWNER_USER_ID), environmentCaptor.capture());
    lockOrder.verify(agents).lockSkillsByName(eq(ConfigSyncFixtures.OWNER_USER_ID), any());
    lockOrder
        .verify(agentService, times(2))
        .createAgent(eq(ConfigSyncFixtures.OWNER_USER_ID), any());
    assertEquals("portable-env", environmentCaptor.getValue().getName());
    assertEquals("note", environmentCaptor.getValue().getNote());
    assertEquals(daemonConfig, environmentCaptor.getValue().getDaemonConfig());

    ArgumentCaptor<AgentCreateDTO> createCaptor = ArgumentCaptor.forClass(AgentCreateDTO.class);
    verify(agentService, times(2))
        .createAgent(eq(ConfigSyncFixtures.OWNER_USER_ID), createCaptor.capture());
    assertEquals(List.of(), createCaptor.getAllValues().get(0).getSubagentIds());
    assertEquals(List.of(skillB, skillA), createCaptor.getAllValues().get(0).getSkillIds());
    assertEquals(List.of(skillA), createCaptor.getAllValues().get(1).getSkillIds());
    assertTrue(createCaptor.getAllValues().get(1).isUseProjectSkills());
    assertEquals("description", createCaptor.getAllValues().get(1).getDescription());
    assertEquals(importedModelId, createCaptor.getAllValues().get(1).getDefaultModelId());
    assertEquals(List.of("tool"), createCaptor.getAllValues().get(1).getTools());
    assertEquals("default", createCaptor.getAllValues().get(1).getVariant());

    ArgumentCaptor<AgentUpdateDTO> updateCaptor = ArgumentCaptor.forClass(AgentUpdateDTO.class);
    verify(agentService)
        .updateAgent(eq(ConfigSyncFixtures.OWNER_USER_ID), eq(rootId), updateCaptor.capture());
    assertEquals(7L, updateCaptor.getValue().getExpectedVersion());
    assertEquals(List.of(leafId), updateCaptor.getValue().getSubagentIds());
    assertEquals(List.of(skillA), updateCaptor.getValue().getSkillIds());
    assertTrue(updateCaptor.getValue().isUseProjectSkills());
    verify(pluginAgentDependencies)
        .importPortableValues(
            ConfigSyncFixtures.OWNER_USER_ID, "portable.plugin", 3L, "{\"enabled\":true}");
    verify(plugins)
        .configure(
            ConfigSyncFixtures.OWNER_USER_ID,
            "portable.plugin",
            3L,
            "{\"enabled\":true}",
            Map.of(),
            false);
  }

  // Single Models lock their existing Provider; Groups need no Provider lookup.
  @Test
  void acceptsReferencedExistingProviderAndGroupModelWithoutProviderReference() {
    when(providerRepository.getByNameForUpdate(ConfigSyncFixtures.OWNER_USER_ID, "existing"))
        .thenReturn(ConfigSyncFixtures.provider("existing"));
    SingleModelCreateDTO properties = new SingleModelCreateDTO();
    properties.setName("model");
    properties.setProviderName("existing");
    ModelGroupCreateDTO groupProperties = new ModelGroupCreateDTO();
    groupProperties.setName("group");
    applier.apply(
        ConfigSyncFixtures.OWNER_USER_ID,
        plan(
            List.of(),
            List.of(
                new ConfigSyncParser.ModelSpec("model", null, properties),
                new ConfigSyncParser.ModelSpec("group", null, groupProperties)),
            List.of(),
            List.of(),
            List.of()));

    verify(providerRepository).getByNameForUpdate(ConfigSyncFixtures.OWNER_USER_ID, "existing");
    verify(modelService).createModel(ConfigSyncFixtures.OWNER_USER_ID, properties);
    verify(modelService).createModel(ConfigSyncFixtures.OWNER_USER_ID, groupProperties);
    verify(providers, never()).createProvider(any(), any());
  }

  // A missing Provider reference aborts before creating the requested Model.
  @Test
  void rejectsReferencedProviderThatDoesNotExist() {
    SingleModelCreateDTO properties = new SingleModelCreateDTO();
    properties.setProviderName("missing");
    ConfigSyncPlan plan =
        plan(
            List.of(),
            List.of(new ConfigSyncParser.ModelSpec("model", null, properties)),
            List.of(),
            List.of(),
            List.of());

    assertThrows(
        DomainException.class, () -> applier.apply(ConfigSyncFixtures.OWNER_USER_ID, plan));
    verify(modelService, never()).createModel(any(), any());
  }

  // Agent creation requires any declared built-in Model to resolve first.
  @Test
  void rejectsAgentWhoseBuiltinModelIsMissing() {
    ConfigSyncParser.AgentSpec agent =
        new ConfigSyncParser.AgentSpec(
            "agent",
            new ModelSelection("missing", "default"),
            editableProperties(),
            List.of(),
            List.of(),
            null);

    assertThrows(
        DomainException.class,
        () ->
            applier.apply(
                ConfigSyncFixtures.OWNER_USER_ID,
                plan(List.of(), List.of(), List.of(), List.of(agent), List.of())));
    verify(agentService, never()).createAgent(any(), any());
  }

  // A skill deleted after planning aborts instead of silently shrinking the confirmed selection.
  @Test
  void rejectsSkillRemovedAfterPlanning() {
    ConfigSyncParser.AgentSpec agent =
        new ConfigSyncParser.AgentSpec(
            "agent", null, editableProperties(), List.of(), List.of("removed"), null);

    assertThrows(
        DomainException.class,
        () ->
            applier.apply(
                ConfigSyncFixtures.OWNER_USER_ID,
                plan(List.of(), List.of(), List.of(), List.of(agent), List.of())));
    verify(agentService, never()).createAgent(any(), any());
  }

  // Portable edges cannot target missing or archived Agents.
  @Test
  void rejectsMissingOrArchivedPortableSubagent() {
    ConfigSyncParser.AgentSpec parent =
        new ConfigSyncParser.AgentSpec(
            "parent", null, editableProperties(), List.of("child"), List.of(), null);
    when(agents.getByReference(
            ConfigSyncFixtures.OWNER_USER_ID, new AgentNameReference("child", null)))
        .thenReturn(null);
    assertThrows(
        DomainException.class,
        () ->
            applier.apply(
                ConfigSyncFixtures.OWNER_USER_ID,
                plan(List.of(), List.of(), List.of(), List.of(parent), List.of())));

    UUID childId = UUID.randomUUID();
    Agent child = Agent.builder().id(childId).deletedAt(Instant.EPOCH).build();
    when(agents.getByReference(
            ConfigSyncFixtures.OWNER_USER_ID, new AgentNameReference("child", null)))
        .thenReturn(child);
    when(agents.getByIdForUpdate(ConfigSyncFixtures.OWNER_USER_ID, childId)).thenReturn(child);
    assertThrows(
        DomainException.class,
        () ->
            applier.apply(
                ConfigSyncFixtures.OWNER_USER_ID,
                plan(List.of(), List.of(), List.of(), List.of(parent), List.of())));
    verify(agentService, never()).updateAgent(any(), any(), any());
  }

  // An empty plan still takes the lock but emits no catalog writes.
  @Test
  void emptyPlanPerformsNoCatalogWrites() {
    applier.apply(
        ConfigSyncFixtures.OWNER_USER_ID,
        plan(List.of(), List.of(), List.of(), List.of(), List.of()));

    verify(providers, never()).createProvider(any(), any());
    verify(modelService, never()).createModel(any(), any());
    verify(agentService, never()).createAgent(any(), any());
    verify(environments, never()).create(any(), any());
    verify(plugins, never())
        .configure(any(), anyString(), anyLong(), anyString(), any(), anyBoolean());
  }

  private static ConfigSyncPlan plan(
      List<ConfigSyncParser.ProviderSpec> providers,
      List<ConfigSyncParser.ModelSpec> models,
      List<ConfigSyncParser.EnvironmentSpec> environments,
      List<ConfigSyncParser.AgentSpec> agents,
      List<ConfigSyncPlan.PluginImport> plugins) {
    return new ConfigSyncPlan(
        providers, models, environments, agents, plugins, List.of(), List.of());
  }

  private static ProviderCreateDTO providerProperties(String name) {
    ProviderCreateDTO properties = new ProviderCreateDTO();
    properties.setName(name);
    properties.setProviderType(ProviderType.OPENAI);
    properties.setBaseUrl("https://api.example.com/v1");
    return properties;
  }

  private static AgentEditablePropertiesDTO editableProperties() {
    AgentEditablePropertiesDTO properties = new AgentEditablePropertiesDTO();
    properties.setDescription("description");
    properties.setDriver("builtin");
    properties.setSystemPrompt("system");
    properties.setVariant("default");
    properties.setTools(List.of("tool"));
    properties.setUseProjectSkills(true);
    return properties;
  }
}
