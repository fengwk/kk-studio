package fun.fengwk.kkstudio.platform.harness.response;

import static fun.fengwk.kkstudio.platform.harness.HarnessTestIds.nextTestId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.entry.ModelSelection;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.AssistantError;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPayload;
import fun.fengwk.kkstudio.harness.api.history.ModelAttemptFailurePayload;
import fun.fengwk.kkstudio.harness.api.history.ModelAttemptSnapshot;
import fun.fengwk.kkstudio.harness.api.history.NotificationKind;
import fun.fengwk.kkstudio.harness.api.history.NotificationPayload;
import fun.fengwk.kkstudio.harness.api.history.NotificationText;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.SettingsPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.job.JobKind;
import fun.fengwk.kkstudio.harness.api.job.JobReceipt;
import fun.fengwk.kkstudio.harness.api.job.JobSource;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinExecution;
import fun.fengwk.kkstudio.harness.codec.HistoryEntryPayloadJsonCodec;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.spi.driver.AgentDriver;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentAccessQuery;
import fun.fengwk.kkstudio.platform.catalog.model.Model;
import fun.fengwk.kkstudio.platform.catalog.model.ModelKind;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRepository;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRuntimeConfigParser;
import fun.fengwk.kkstudio.platform.harness.store.HarnessThreadTreeActorQuery;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Response-only names and display model data follow the current catalog without stored names. */
class HarnessResponseCatalogTest {

  private static final Long OWNER_ID = nextTestId();
  private static final Long OTHER_OWNER_ID = nextTestId();
  private static final Long AGENT_ID = nextTestId();
  private static final Long MODEL_ID = nextTestId();
  private static final Long SECOND_MODEL_ID = nextTestId();
  private static final Long GROUP_ID = nextTestId();
  private static final String MODEL_CONFIG =
      "{\"limit\":{\"context\":128000,\"output\":8192},"
          + "\"abilities\":{\"tools\":true,\"reasoning\":true,\"inputModalities\":[\"TEXT\"]},"
          + "\"defaultVariant\":\"default\","
          + "\"variants\":[{\"id\":\"default\",\"promptCacheRetention\":\"NONE\"}],"
          + "\"pricing\":{\"base\":{\"input\":\"0\",\"output\":\"0\",\"cacheRead\":\"0\","
          + "\"cacheWrite\":\"0\",\"cacheWriteByTtl\":{},\"reasoning\":null},\"rules\":[],\"changes\":[]}}";
  private static final String SECOND_MODEL_CONFIG =
      "{\"limit\":{\"context\":64000,\"output\":8192},"
          + "\"abilities\":{\"tools\":true,\"reasoning\":true,\"inputModalities\":[\"TEXT\"]},"
          + "\"defaultVariant\":\"fast\","
          + "\"variants\":[{\"id\":\"fast\",\"promptCacheRetention\":\"NONE\"}],"
          + "\"pricing\":{\"base\":{\"input\":\"0\",\"output\":\"0\",\"cacheRead\":\"0\","
          + "\"cacheWrite\":\"0\",\"cacheWriteByTtl\":{},\"reasoning\":null},\"rules\":[],\"changes\":[]}}";

  @Test
  void resolvesCurrentModelNamesAndDisplayModelAndDeletedModelsAsEmpty() {
    AgentAccessQuery agents = mock(AgentAccessQuery.class);
    ModelRepository models = mock(ModelRepository.class);
    when(agents.findDisplayRows(any()))
        .thenReturn(
            List.of(
                new AgentAccessQuery.DisplayRow(
                    AGENT_ID,
                    OWNER_ID,
                    "assistant",
                    "builtin",
                    MODEL_ID,
                    null,
                    null,
                    null,
                    false)));
    Model model = model(MODEL_ID, OWNER_ID, "Current Model", ModelKind.MODEL, MODEL_CONFIG);
    when(models.listByIds(any())).thenReturn(List.of(model));
    HarnessResponseCatalog catalog = catalog(agents, models);
    BranchSettings branch = new BranchSettings(AGENT_ID, null);

    HarnessResponseCatalog.Lookup lookup = catalog.lookup(List.of(branch), List.of(), List.of());

    assertEquals("assistant", lookup.agentName(AGENT_ID));
    assertView(lookup, branch, "builtin", "Current Model", "default", null, 128000);

    when(models.listByIds(any())).thenReturn(List.of());
    HarnessResponseCatalog.Lookup deleted = catalog.lookup(List.of(branch), List.of(), List.of());
    assertView(deleted, branch, "builtin", null, null, null, null);
  }

  @Test
  void projectsEffectiveModelForBuiltinDefaultsOverridesAndLocalAgent() {
    Long defaultAgent = nextTestId();
    Long configuredAgent = nextTestId();
    Long groupAgent = nextTestId();
    Long localAgent = nextTestId();
    AgentAccessQuery agents = mock(AgentAccessQuery.class);
    ModelRepository models = mock(ModelRepository.class);
    when(agents.findDisplayRows(any()))
        .thenReturn(
            List.of(
                new AgentAccessQuery.DisplayRow(
                    defaultAgent,
                    OWNER_ID,
                    "default-agent",
                    "builtin",
                    MODEL_ID,
                    null,
                    null,
                    null,
                    false),
                new AgentAccessQuery.DisplayRow(
                    configuredAgent,
                    OWNER_ID,
                    "configured-agent",
                    "builtin",
                    MODEL_ID,
                    "fast",
                    null,
                    null,
                    false),
                new AgentAccessQuery.DisplayRow(
                    groupAgent,
                    OWNER_ID,
                    "group-agent",
                    "builtin",
                    GROUP_ID,
                    null,
                    null,
                    null,
                    false),
                new AgentAccessQuery.DisplayRow(
                    localAgent,
                    OWNER_ID,
                    "local-agent",
                    "local",
                    null,
                    null,
                    "claude",
                    "high",
                    false)));
    Model model = model(MODEL_ID, OWNER_ID, "Current Model", ModelKind.MODEL, MODEL_CONFIG);
    Model second =
        model(SECOND_MODEL_ID, OWNER_ID, "Override Model", ModelKind.MODEL, SECOND_MODEL_CONFIG);
    Model group =
        Model.builder()
            .id(GROUP_ID)
            .ownerUserId(OWNER_ID)
            .name("Group Model")
            .kind(ModelKind.GROUP)
            .build();
    when(models.listByIds(any())).thenReturn(List.of(model, second, group));
    when(models.groupMemberConfigs(List.of(GROUP_ID)))
        .thenReturn(Map.of(GROUP_ID, List.of(MODEL_CONFIG, SECOND_MODEL_CONFIG)));
    HarnessResponseCatalog catalog = catalog(agents, models);

    BranchSettings builtinDefault = new BranchSettings(defaultAgent, null);
    BranchSettings builtinOverrideDefaultVariant =
        new BranchSettings(defaultAgent, BuiltinExecution.of(SECOND_MODEL_ID, null));
    BranchSettings builtinOverrideExplicitVariant =
        new BranchSettings(defaultAgent, BuiltinExecution.of(SECOND_MODEL_ID, "fast"));
    BranchSettings builtinConfigured = new BranchSettings(configuredAgent, null);
    BranchSettings builtinGroup = new BranchSettings(groupAgent, null);
    BranchSettings localDefault = new BranchSettings(localAgent, null);
    BranchSettings localEffortOnly =
        new BranchSettings(localAgent, new ExecutionSelection("local", "{\"effort\":\"low\"}"));
    BranchSettings localModelOnly =
        new BranchSettings(localAgent, new ExecutionSelection("local", "{\"model\":\"gpt-5\"}"));
    BranchSettings localModelAndEffort =
        new BranchSettings(
            localAgent,
            new ExecutionSelection("local", "{\"model\":\"gpt-5\",\"effort\":\"low\"}"));

    HarnessResponseCatalog.Lookup lookup =
        catalog.lookup(
            List.of(
                builtinDefault,
                builtinOverrideDefaultVariant,
                builtinOverrideExplicitVariant,
                builtinConfigured,
                builtinGroup,
                localDefault,
                localEffortOnly,
                localModelOnly,
                localModelAndEffort),
            List.of(),
            List.of());

    assertView(lookup, builtinDefault, "builtin", "Current Model", "default", null, 128000);
    for (BranchSettings override :
        List.of(builtinOverrideDefaultVariant, builtinOverrideExplicitVariant)) {
      assertView(lookup, override, "builtin", "Override Model", "fast", "Override Model", 64000);
    }
    assertView(lookup, builtinConfigured, "builtin", "Current Model", "fast", null, 128000);
    assertView(lookup, builtinGroup, "builtin", "Group Model", null, null, 64000);
    assertView(lookup, localDefault, "local", "claude", "high", null, null);
    assertView(lookup, localEffortOnly, "local", "claude", "low", null, null);
    assertView(lookup, localModelOnly, "local", "gpt-5", "high", "gpt-5", null);
    assertView(lookup, localModelAndEffort, "local", "gpt-5", "low", "gpt-5", null);

    // 模型组与成员分两次读取，其间组被删除时没有成员，也就没有上下文上限。
    when(models.groupMemberConfigs(any())).thenReturn(Map.of());
    assertView(
        catalog.lookup(List.of(builtinGroup), List.of(), List.of()),
        builtinGroup,
        "builtin",
        "Group Model",
        null,
        null,
        null);
  }

  /** 历史只写入可解码的模型身份，解码失败说明数据已损坏，不能当作没有模型。 */
  @Test
  void rejectsHistoryWhoseModelRefIsNotCanonicalId() {
    AgentAccessQuery agents = mock(AgentAccessQuery.class);
    ModelRepository models = mock(ModelRepository.class);
    var payload =
        new ModelAttemptFailurePayload(
            new ModelAttemptSnapshot(1, 1L, "", ""),
            ModelSelection.model(301L, "default"),
            Instant.EPOCH,
            new AssistantError("RATE_LIMIT", "slow down"),
            Instant.EPOCH);
    var codec = new HistoryEntryPayloadJsonCodec();
    var corrupted = codec.encodeNode(payload);
    corrupted.withObjectProperty("model").put("modelRef", "model-a");
    var error =
        assertThrows(
            IllegalArgumentException.class, () -> codec.decodeNode(payload.type(), corrupted));
    assertTrue(error.getMessage().contains("modelRef"), error.getMessage());
    verifyNoInteractions(agents, models);
  }

  @Test
  void collectsEntriesAndKeepsRepositoryQueriesBounded() {
    Long secondAgent = nextTestId();
    AgentAccessQuery agents = mock(AgentAccessQuery.class);
    ModelRepository models = mock(ModelRepository.class);
    when(agents.findDisplayRows(any()))
        .thenReturn(
            List.of(
                new AgentAccessQuery.DisplayRow(
                    AGENT_ID, OWNER_ID, "assistant", "builtin", MODEL_ID, null, null, null, false),
                new AgentAccessQuery.DisplayRow(
                    secondAgent,
                    OWNER_ID,
                    "other",
                    "builtin",
                    SECOND_MODEL_ID,
                    null,
                    null,
                    null,
                    false)));
    when(models.listByIds(any()))
        .thenReturn(
            List.of(
                model(MODEL_ID, OWNER_ID, "Current Model", ModelKind.MODEL, MODEL_CONFIG),
                model(
                    SECOND_MODEL_ID,
                    OWNER_ID,
                    "Other Model",
                    ModelKind.MODEL,
                    SECOND_MODEL_CONFIG)));
    HarnessResponseCatalog catalog = catalog(agents, models);
    Long sessionId = nextTestId();
    BranchSettings rootSettings = new BranchSettings(AGENT_ID, null);
    BranchSettings overrideSettings =
        new BranchSettings(secondAgent, BuiltinExecution.of(SECOND_MODEL_ID, "fast"));
    List<Entry> entries = new ArrayList<>();
    entries.add(entry(sessionId, null, new RootPayload(rootSettings)));
    entries.add(
        entry(sessionId, entries.getLast().id(), new SettingsPayload(rootSettings, nextTestId())));
    for (int i = 0; i < 50; i++) {
      BranchSettings settings = i % 2 == 0 ? rootSettings : overrideSettings;
      entries.add(
          entry(
              sessionId,
              entries.getLast().id(),
              new TurnStartPayload(TurnStartReason.INPUT, settings, nextTestId(), null)));
    }

    HarnessResponseCatalog.Lookup lookup = catalog.lookup(List.of(), entries, List.of());

    assertEquals("assistant", lookup.agentName(AGENT_ID));
    assertEquals("other", lookup.agentName(secondAgent));
    assertView(lookup, rootSettings, "builtin", "Current Model", "default", null, 128000);
    assertView(lookup, overrideSettings, "builtin", "Other Model", "fast", "Other Model", 64000);
    @SuppressWarnings("unchecked")
    ArgumentCaptor<Collection<Long>> agentIds = ArgumentCaptor.forClass(Collection.class);
    verify(agents, times(1)).findDisplayRows(agentIds.capture());
    assertEquals(2, agentIds.getValue().size());
    assertEquals(Set.of(AGENT_ID, secondAgent), Set.copyOf(agentIds.getValue()));
    @SuppressWarnings("unchecked")
    ArgumentCaptor<Collection<Long>> modelIds = ArgumentCaptor.forClass(Collection.class);
    verify(models, times(1)).listByIds(modelIds.capture());
    assertEquals(2, modelIds.getValue().size());
    assertEquals(Set.of(MODEL_ID, SECOND_MODEL_ID), Set.copyOf(modelIds.getValue()));
  }

  @Test
  void resolvesSharedAgentAndOtherUsersSubagentNamesAndModels() {
    Long sharedAgent = nextTestId();
    Long subagent = nextTestId();
    Long sharedModel = nextTestId();
    Long subagentModel = nextTestId();
    Long childThreadId = nextTestId();
    AgentAccessQuery agents = mock(AgentAccessQuery.class);
    ModelRepository models = mock(ModelRepository.class);
    HarnessThreadTreeActorQuery treeActors = mock(HarnessThreadTreeActorQuery.class);
    when(treeActors.currentAgentIds(any())).thenReturn(Map.of(childThreadId, subagent));
    when(agents.findDisplayRows(any()))
        .thenReturn(
            List.of(
                new AgentAccessQuery.DisplayRow(
                    sharedAgent,
                    OWNER_ID,
                    "shared-agent",
                    "builtin",
                    sharedModel,
                    null,
                    null,
                    null,
                    false),
                new AgentAccessQuery.DisplayRow(
                    subagent,
                    OTHER_OWNER_ID,
                    "subagent",
                    "builtin",
                    subagentModel,
                    null,
                    null,
                    null,
                    false)));
    when(models.listByIds(any()))
        .thenReturn(
            List.of(
                model(sharedModel, OWNER_ID, "Shared Model", ModelKind.MODEL, MODEL_CONFIG),
                model(
                    subagentModel,
                    OTHER_OWNER_ID,
                    "Subagent Model",
                    ModelKind.MODEL,
                    MODEL_CONFIG)));
    HarnessResponseCatalog catalog =
        new HarnessResponseCatalog(
            agents,
            models,
            treeActors,
            new ModelRuntimeConfigParser(JsonMapper.builder().build()),
            driverRegistry());
    BranchSettings shared = new BranchSettings(sharedAgent, null);

    HarnessResponseCatalog.Lookup lookup =
        catalog.lookup(List.of(shared), List.of(), List.of(childThreadId));

    assertEquals("shared-agent", lookup.agentName(sharedAgent));
    assertEquals("Shared Model", lookup.branch(shared).modelName());
    assertEquals("subagent", lookup.childAgentName(childThreadId));
    assertEquals("Subagent Model", lookup.childModelName(childThreadId));
    assertNull(lookup.childAgentName(nextTestId()));
    assertNull(lookup.childModelName(nextTestId()));
  }

  @Test
  void completedJobShowsCurrentChildAgentWithoutChangingModelText() {
    Long child = nextTestId();
    var actors = mock(HarnessThreadTreeActorQuery.class);
    when(actors.currentAgentIds(any())).thenReturn(Map.of(child, AGENT_ID));
    var agents = mock(AgentAccessQuery.class);
    var catalog =
        new HarnessResponseCatalog(
            agents,
            mock(ModelRepository.class),
            actors,
            new ModelRuntimeConfigParser(JsonMapper.builder().build()),
            driverRegistry());
    var receipt =
        new JobReceipt(
            "job",
            JobKind.SUBAGENT,
            JobStatus.COMPLETED,
            "Review",
            "call",
            child,
            "done",
            null,
            null,
            JobSource.NATIVE);
    var notification =
        new NotificationPayload(
            UUID.randomUUID(), NotificationKind.JOB_RESULT, child, receipt, null);
    var entry = new Entry(nextTestId(), nextTestId(), nextTestId(), notification, Instant.EPOCH);
    String original = NotificationText.render(notification);
    for (String name : List.of("worker-a", "worker-b", "deleted")) {
      boolean deleted = name.equals("deleted");
      when(agents.findDisplayRows(any()))
          .thenReturn(
              List.of(
                  new AgentAccessQuery.DisplayRow(
                      AGENT_ID, OWNER_ID, name, "builtin", MODEL_ID, null, null, null, deleted)));
      var lookup = catalog.lookup(List.of(), List.of(entry), List.of());
      var payload = HarnessRuntimeResponseMapper.toEntryDto(entry, null, lookup).getPayload();
      assertEquals(deleted ? null : name, payload.path("job").path("agent").asString(null));
      assertEquals(original, NotificationText.render(notification));
    }
    verify(actors, times(3)).currentAgentIds(Set.of(child));
  }

  private static void assertView(
      HarnessResponseCatalog.Lookup lookup,
      BranchSettings branch,
      String driver,
      String modelName,
      String variant,
      String executionModelName,
      Integer contextWindow) {
    assertEquals(
        new HarnessResponseCatalog.BranchView(
            driver, modelName, variant, executionModelName, contextWindow),
        lookup.branch(branch));
  }

  private static Entry entry(Long sessionId, Long parentId, EntryPayload payload) {
    return new Entry(nextTestId(), sessionId, parentId, payload, Instant.EPOCH);
  }

  private static Model model(
      Long id, Long ownerId, String name, ModelKind kind, String configJson) {
    return Model.builder()
        .id(id)
        .ownerUserId(ownerId)
        .name(name)
        .kind(kind)
        .configJson(configJson)
        .build();
  }

  private static HarnessResponseCatalog catalog(AgentAccessQuery agents, ModelRepository models) {
    return new HarnessResponseCatalog(
        agents,
        models,
        mock(HarnessThreadTreeActorQuery.class),
        new ModelRuntimeConfigParser(JsonMapper.builder().build()),
        driverRegistry());
  }

  private static DriverRegistry driverRegistry() {
    AgentDriver builtin = mock(AgentDriver.class);
    when(builtin.id()).thenReturn("builtin");
    when(builtin.publicSettingFields()).thenReturn(Set.of("modelId", "variant"));
    AgentDriver local = mock(AgentDriver.class);
    when(local.id()).thenReturn("local");
    when(local.publicSettingFields()).thenReturn(Set.of("model", "effort"));
    return new DriverRegistry(builtin, local);
  }
}
