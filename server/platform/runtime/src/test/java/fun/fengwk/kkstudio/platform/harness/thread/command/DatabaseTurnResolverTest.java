package fun.fengwk.kkstudio.platform.harness.thread.command;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.TransientDataAccessResourceException;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionConfig;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionPreparation;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionStart;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionTrigger;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.entry.ModelSelection;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.AssistantError;
import fun.fengwk.kkstudio.harness.api.history.AssistantErrorPayload;
import fun.fengwk.kkstudio.harness.api.history.CompactionPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.SystemPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.builtin.model.ModelRequestMaterializer;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinExecution;
import fun.fengwk.kkstudio.harness.builtin.port.TurnResolver;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelRequestSpec;
import fun.fengwk.kkstudio.harness.contributor.api.ContributorDescriptor;
import fun.fengwk.kkstudio.harness.contributor.api.ContributorId;
import fun.fengwk.kkstudio.harness.contributor.api.EnvironmentSupport;
import fun.fengwk.kkstudio.harness.contributor.api.HarnessCatalog;
import fun.fengwk.kkstudio.harness.contributor.api.TestHarnessContributors;
import fun.fengwk.kkstudio.harness.contributor.api.Tool;
import fun.fengwk.kkstudio.harness.contributor.api.ToolRequirements;
import fun.fengwk.kkstudio.harness.contributor.builtin.BuiltinHarnessContributor;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.model.FrozenModelIdentity;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.model.ModelInputModality;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.ModelVariant;
import fun.fengwk.kkstudio.harness.model.cache.PromptCacheRetention;
import fun.fengwk.kkstudio.harness.model.cache.ProviderCacheControl;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.model.provider.ProviderFactory;
import fun.fengwk.kkstudio.harness.model.provider.ProviderMessageRole;
import fun.fengwk.kkstudio.harness.model.provider.ProviderRequest;
import fun.fengwk.kkstudio.harness.model.provider.ProviderTextBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.harness.runtime.compaction.TokenEstimator;
import fun.fengwk.kkstudio.harness.spi.TurnResolveTransientException;
import fun.fengwk.kkstudio.harness.tool.ToolDescriptor;
import fun.fengwk.kkstudio.harness.tool.ToolSideEffect;
import fun.fengwk.kkstudio.harness.tool.ToolVisibility;
import fun.fengwk.kkstudio.platform.catalog.definition.Agent;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentAccessQuery;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentAccessQuery.GroupMemberReference;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntime;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntime.SubagentRuntime;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntimeReader;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupConfigDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupMemberDTO;
import fun.fengwk.kkstudio.platform.catalog.model.Model;
import fun.fengwk.kkstudio.platform.catalog.model.ModelGroupConfigCodec;
import fun.fengwk.kkstudio.platform.catalog.model.ModelKind;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRepository;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRuntimeConfigParser;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRuntimeConfigParser.ParsedAgentModelConfig;
import fun.fengwk.kkstudio.platform.catalog.tool.TestRuntimeToolCatalogSource;
import fun.fengwk.kkstudio.platform.daemon.DaemonHostInfo;
import fun.fengwk.kkstudio.platform.daemon.DaemonOperatingSystem;
import fun.fengwk.kkstudio.platform.environment.Environment;
import fun.fengwk.kkstudio.platform.environment.EnvironmentRepository;
import fun.fengwk.kkstudio.platform.environment.preparation.HostAgentContext;
import fun.fengwk.kkstudio.platform.harness.task.AgentPromptComposer;
import fun.fengwk.kkstudio.platform.harness.task.CollaborationContext;
import fun.fengwk.kkstudio.platform.harness.task.CurrentEnvironmentContext;
import fun.fengwk.kkstudio.platform.harness.tool.BuiltinFileToolsTestSupport;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsSnapshot;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsTestFixture;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;

/** Current-Agent planning for Builtin requests, groups, compaction and budgets. */
class DatabaseTurnResolverTest {

  private static final UUID THREAD_ID = id(1);
  private static final UUID SESSION_ID = id(2);
  private static final UUID OWNER_ID = id(3);
  private static final UUID ACTOR_ID = OWNER_ID;
  private static final UUID AGENT_ID = id(4);
  private static final UUID MODEL_ID = id(5);
  private static final UUID PROVIDER_ID = id(6);
  private static final UUID GROUP_ID = id(10);
  private static final UUID SECOND_MODEL_ID = id(11);
  private static final UUID SECOND_PROVIDER_ID = id(12);
  private static final UUID ENVIRONMENT_ID =
      UUID.fromString("11111111-1111-1111-1111-111111111111");
  private static final String CWD = "/work/project";
  private static final Instant NOW = Instant.parse("2026-08-02T00:00:00Z");

  @Test
  void plansUseSelectedVariantRetentionForEveryTurn() {
    Fixture fixture = new Fixture(List.of());
    fixture.setParsed(
        new ParsedAgentModelConfig(
            4096,
            1024,
            Set.of(ModelInputModality.TEXT),
            true,
            true,
            false,
            false,
            List.of(
                new ModelVariant("default", null, PromptCacheRetention.SHORT, null),
                new ModelVariant("custom", "medium", PromptCacheRetention.NONE, null)),
            "default",
            null));
    fixture.setVariant("custom");
    assertEquals(
        PromptCacheRetention.NONE,
        fixture.resolved(fixture.path()).variant().promptCacheRetention());
    assertEquals(
        PromptCacheRetention.NONE,
        fixture.resolved(fixture.path()).variant().promptCacheRetention());

    fixture.setVariant("default");
    assertEquals(
        PromptCacheRetention.SHORT,
        fixture.resolved(fixture.path()).variant().promptCacheRetention());
    assertEquals(
        PromptCacheRetention.SHORT,
        fixture.resolved(fixture.path()).variant().promptCacheRetention());
  }

  @Test
  void sessionCacheKeyIsSessionIdAndStableAcrossSessions() {
    Fixture fixture = new Fixture(List.of());
    fixture.setProviderType(ProviderType.OPENAI_RESPONSES);
    fixture.setParsed(
        parsed(
            4096,
            1024,
            Set.of(ModelInputModality.TEXT),
            true,
            true,
            false,
            PromptCacheRetention.SHORT));
    EntryPath path = fixture.path();
    ModelRequestSpec first = fixture.resolved(path);
    ProviderCacheControl firstCache =
        new ModelRequestMaterializer().materialize(path, first).cacheControl();
    assertEquals(PromptCacheRetention.SHORT, firstCache.retention());
    assertEquals(path.root().sessionId().toString(), firstCache.key());
    ModelRequestSpec sameSession = fixture.resolved(fixture.path());
    assertEquals(
        firstCache.key(),
        new ModelRequestMaterializer().materialize(path, sameSession).cacheControl().key());

    UUID otherSession = new UUID(0L, 995L);
    BranchSettings settings = new BranchSettings(AGENT_ID, null);
    TurnIdentity identity =
        new TurnIdentity(
            id(99),
            ACTOR_ID,
            new UUID(0L, 999L),
            new TurnIdentity.AgentRef(AGENT_ID, OWNER_ID, BuiltinExecution.DRIVER),
            new TurnIdentity.Placement(ENVIRONMENT_ID, new UUID(0L, 998L), CWD),
            List.of(),
            id(1),
            0);
    EntryPath otherSessionPath =
        new EntryPath(
            List.of(
                new Entry(id(996), otherSession, null, new RootPayload(settings), NOW),
                new Entry(
                    id(997),
                    otherSession,
                    id(996),
                    new TurnStartPayload(
                        TurnStartReason.INPUT, settings, THREAD_ID, null, identity),
                    NOW)));
    ModelRequestSpec other = fixture.resolved(otherSessionPath);
    ProviderCacheControl otherCache =
        new ModelRequestMaterializer().materialize(otherSessionPath, other).cacheControl();
    assertEquals(PromptCacheRetention.SHORT, otherCache.retention());
    assertNotEquals(firstCache.key(), otherCache.key());
  }

  @Test
  void sessionCacheControlSurvivesMaterialization() {
    Fixture fixture = new Fixture(List.of());
    fixture.setProviderType(ProviderType.OPENAI_RESPONSES);
    fixture.setParsed(
        parsed(
            4096,
            1024,
            Set.of(ModelInputModality.TEXT),
            true,
            true,
            false,
            PromptCacheRetention.SHORT));
    Entry root =
        new Entry(
            id(1), SESSION_ID, null, new RootPayload(new BranchSettings(AGENT_ID, null)), NOW);
    Entry turn = fixture.path().head();
    Entry user = user(id(998), turn.id(), "first user");
    EntryPath path = new EntryPath(List.of(root, turn, user));
    ProviderRequest request =
        new ModelRequestMaterializer().materialize(path, fixture.resolved(path));
    assertEquals(PromptCacheRetention.SHORT, request.cacheControl().retention());
    assertEquals(root.sessionId().toString(), request.cacheControl().key());
    EntryPath next =
        new EntryPath(List.of(root, turn, user, assistant(id(999), user.id(), "first reply")));
    ProviderRequest nextRequest =
        new ModelRequestMaterializer().materialize(next, fixture.resolved(next));
    assertEquals(request.cacheControl(), nextRequest.cacheControl());

    fixture.setParsed(
        parsed(
            4096,
            1024,
            Set.of(ModelInputModality.TEXT),
            true,
            true,
            false,
            PromptCacheRetention.NONE));
    assertEquals(
        ProviderCacheControl.none(),
        new ModelRequestMaterializer().materialize(next, fixture.resolved(next)).cacheControl());
  }

  @Test
  void declaresRequiredEnvironmentToolsWithoutPlacement() {
    Fixture fixture = new Fixture(List.of("shell", "read"));
    ModelRequestSpec spec = fixture.resolved(fixture.pathWithSystemBaseline("role"));
    assertEquals(
        List.of("shell", "read", "job_list", "job_cancel"),
        spec.toolBindings().stream().map(binding -> binding.descriptor().name()).toList());
    assertEquals(EnvironmentSupport.REQUIRED, spec.toolBindings().getFirst().environmentSupport());
    assertNull(spec.toolBindings().getFirst().environmentId());
    assertNull(spec.toolBindings().getFirst().environmentName());
    assertEquals(EnvironmentSupport.ROUTED, spec.toolBindings().get(1).environmentSupport());
  }

  @Test
  void rejectsTaskWhenCatalogOmitsTask() {
    Fixture fixture = new Fixture(List.of("task"));
    fixture.subagents.add(new SubagentRuntime(id(31), "reviewer", "Review", null));
    fixture.reload();
    EnvironmentRepository environments = mock(EnvironmentRepository.class);
    Environment environment = mock(Environment.class);
    when(environment.getName()).thenReturn("Work environment");
    when(environments.getById(any())).thenReturn(environment);
    DatabaseAgentTurnContextResolver contextResolver =
        new DatabaseAgentTurnContextResolver(
            TestRuntimeToolCatalogSource.of(HarnessCatalog.from(List.of())),
            new AgentPromptComposer(),
            environments);
    DatabaseTurnResolver resolver =
        new DatabaseTurnResolver(
            fixture.runtimes,
            fixture.access,
            fixture.modelRepository,
            fixture.parser,
            fixture.groupCodec,
            fixture.factories,
            () -> new CompactionConfig(20_000),
            contextResolver,
            (path, messages) -> TokenEstimator.estimateRequestTokens(path, messages),
            new SystemSettingsSnapshot(SystemSettingsTestFixture.DEFAULT));
    TurnResolver.Result result =
        resolver.resolve(THREAD_ID, SESSION_ID, fixture.path(), null, null);
    TurnResolver.Rejected rejected = assertInstanceOf(TurnResolver.Rejected.class, result);
    assertEquals("tool not found: task", rejected.error().message());
  }

  @Test
  void groupCompactionDoesNotReplayPrivateSystem() {
    Fixture fixture = new Fixture(List.of());
    fixture.setGroup(
        List.of(
            new GroupMemberReference(
                MODEL_ID,
                "model",
                "default",
                PROVIDER_ID,
                ProviderType.OPENAI.wireValue(),
                "wire-model",
                "model-config")),
        Map.of(
            "model-config",
            parsed(
                4096,
                1024,
                Set.of(ModelInputModality.TEXT),
                true,
                true,
                false,
                PromptCacheRetention.NONE)));
    EntryPath path = fixture.pathWithSystemBaseline("private role baseline");
    ModelRequestSpec spec =
        assertInstanceOf(
                TurnResolver.Resolved.class,
                fixture.resolver.resolveCompactionBranch(THREAD_ID, SESSION_ID, path))
            .spec();
    assertEquals(
        Map.of(
            "summary",
            "Summarize the conversation according to the supplied summary instructions."),
        spec.systemSections());
    assertFalse(spec.systemInstruction().contains("private role baseline"));
    assertEquals(List.of(spec.systemInstruction()), fixture.estimatedSystemMessages());
  }

  @Test
  void compactionChildRejectsWhenSummaryInputExhaustsWindow() {
    Fixture fixture = new Fixture(List.of());
    fixture.setLimits(128, 64);
    BranchSettings settings = new BranchSettings(AGENT_ID, null);
    TurnIdentity identity =
        new TurnIdentity(
            id(99),
            ACTOR_ID,
            new UUID(0L, 999L),
            new TurnIdentity.AgentRef(AGENT_ID, OWNER_ID, BuiltinExecution.DRIVER),
            new TurnIdentity.Placement(ENVIRONMENT_ID, new UUID(0L, 998L), CWD),
            List.of(),
            id(1),
            0);
    EntryPath path =
        new EntryPath(
            List.of(
                new Entry(id(1), SESSION_ID, null, new RootPayload(settings), NOW),
                new Entry(
                    id(2),
                    SESSION_ID,
                    id(1),
                    new TurnStartPayload(
                        TurnStartReason.INPUT, settings, THREAD_ID, null, identity),
                    NOW),
                user(id(3), id(2), "word ".repeat(2_000))));
    TurnResolver.Rejected rejected =
        assertInstanceOf(
            TurnResolver.Rejected.class,
            fixture.resolver.resolveCompactionBranch(THREAD_ID, SESSION_ID, path));
    assertEquals(DatabaseTurnResolver.REJECTION_CODE, rejected.error().code());
    assertEquals(
        "current model context is too small for compaction and no model is available for compaction",
        rejected.error().message());
  }

  @Test
  void estimatesSystemBaselineAndChangesSeparately() {
    Fixture fixture = new Fixture(List.of());
    fixture.setProviderType(ProviderType.ANTHROPIC);
    fixture.setParsed(
        new ParsedAgentModelConfig(
            4096,
            1024,
            Set.of(ModelInputModality.TEXT),
            true,
            true,
            true,
            false,
            List.of(
                new ModelVariant("default", null, PromptCacheRetention.NONE, null),
                new ModelVariant("custom", "medium", PromptCacheRetention.NONE, null)),
            "default",
            null));
    BranchSettings settings = new BranchSettings(AGENT_ID, null);
    TurnIdentity identity =
        new TurnIdentity(
            id(99),
            ACTOR_ID,
            new UUID(0L, 999L),
            new TurnIdentity.AgentRef(AGENT_ID, OWNER_ID, BuiltinExecution.DRIVER),
            new TurnIdentity.Placement(ENVIRONMENT_ID, new UUID(0L, 998L), CWD),
            List.of(),
            id(1),
            0);
    EntryPath path =
        new EntryPath(
            List.of(
                new Entry(id(1), SESSION_ID, null, new RootPayload(settings), NOW),
                new Entry(
                    id(2),
                    SESSION_ID,
                    id(1),
                    new SystemPayload(
                        Map.of("1-role", "baseline role", "6-host-rules", "baseline rules"),
                        List.of(),
                        List.of(),
                        true),
                    NOW),
                new Entry(
                    id(3),
                    SESSION_ID,
                    id(2),
                    new TurnStartPayload(
                        TurnStartReason.INPUT, settings, THREAD_ID, null, identity),
                    NOW),
                user(id(4), id(3), "first user"),
                assistant(id(5), id(4), "first reply"),
                new Entry(
                    id(6),
                    SESSION_ID,
                    id(5),
                    new TurnEndPayload(id(3), TurnEndOutcome.COMPLETED, false, null, null),
                    NOW),
                new Entry(
                    id(7),
                    SESSION_ID,
                    id(6),
                    new SystemPayload(
                        Map.of("1-role", "changed role"), List.of(), List.of(), false),
                    NOW),
                new Entry(
                    id(8),
                    SESSION_ID,
                    id(7),
                    new TurnStartPayload(
                        TurnStartReason.CONTINUATION, settings, THREAD_ID, null, identity),
                    NOW)));
    ModelRequestSpec spec = fixture.resolved(path);
    List<String> estimated = fixture.estimatedSystemMessages();
    assertTrue(estimated.size() >= 2, estimated.toString());
    assertTrue(estimated.getFirst().contains("baseline role"));
    assertTrue(estimated.getFirst().contains("baseline rules"));
    assertFalse(estimated.getFirst().contains("changed role"));
    assertTrue(estimated.get(1).contains("changed role"), estimated.toString());
    assertFalse(estimated.get(1).contains("baseline role"));
    assertTrue(spec.systemInstruction().contains("baseline rules"));
    assertFalse(spec.systemInstruction().contains("baseline role"));
  }

  @Test
  void resolvesCurrentAgentModelDescriptorAndPreparedHostContext() {
    Fixture fixture = new Fixture(List.of("read"));
    fixture.setHostPreparation(
        collaboration(),
        new HostAgentContext(
            List.of(
                new HostAgentContext.Skill(
                    "review", "Review code", "/work/skills/review/SKILL.md")),
            List.of(new HostAgentContext.Rule("/work/AGENTS.md", "Use concise diffs"))));

    ModelRequestSpec spec = fixture.resolved(fixture.path());

    assertEquals(ProviderType.OPENAI, spec.providerType());
    assertEquals(OWNER_ID + ":" + MODEL_ID, spec.model().modelName());
    assertEquals(OWNER_ID + ":" + PROVIDER_ID, spec.model().providerName());
    assertEquals("wire-model", spec.model().modelId());
    assertEquals("custom", spec.variant().id());
    assertEquals(1024, spec.outputTokens());
    assertEquals(
        List.of("read"),
        spec.toolBindings().stream().map(binding -> binding.descriptor().name()).toList());
    assertTrue(spec.systemSections().containsKey("1-role"));
    assertTrue(spec.systemSections().containsKey("4-skills"));
    assertTrue(spec.systemSections().containsKey("6-host-rules"));
    assertTrue(spec.systemInstruction().contains("<cwd>" + CWD + "</cwd>"));
    assertTrue(spec.systemInstruction().contains("Use concise diffs"));
    assertTrue(fixture.estimatedSystemMessages().size() >= 1);
  }

  @Test
  void reloadsCurrentAgentToolsAndVariantBetweenModelCalls() {
    Fixture fixture = new Fixture(List.of("read"));
    EntryPath path = fixture.path();

    ModelRequestSpec first = fixture.resolved(path);
    assertEquals("custom", first.variant().id());
    assertEquals(
        List.of("read"),
        first.toolBindings().stream().map(binding -> binding.descriptor().name()).toList());

    fixture.setTools(List.of("shell"));
    fixture.setVariant("default");
    fixture.reload();
    ModelRequestSpec second = fixture.resolved(path);

    assertEquals("default", second.variant().id());
    assertEquals(
        List.of("shell", "job_list", "job_cancel"),
        second.toolBindings().stream().map(binding -> binding.descriptor().name()).toList());
    assertEquals("custom", first.variant().id());
    assertEquals(
        List.of("read"),
        first.toolBindings().stream().map(binding -> binding.descriptor().name()).toList());
  }

  @Test
  void usesBranchExecutionOverrideToReadCurrentAgent() {
    Fixture fixture = new Fixture(List.of());
    ExecutionSelection override = BuiltinExecution.of(SECOND_MODEL_ID, "default");
    AlternateConfiguration alternate =
        new AlternateConfiguration(
            SECOND_MODEL_ID,
            SECOND_PROVIDER_ID,
            "second-model",
            "wire-second",
            "second-config",
            parsed(
                8192,
                2048,
                Set.of(ModelInputModality.TEXT),
                true,
                true,
                false,
                PromptCacheRetention.NONE));
    fixture.addAlternate(alternate);
    fixture.stubOverride(override, alternate.model(), "default");

    ModelRequestSpec spec = fixture.resolved(fixture.path(new BranchSettings(AGENT_ID, override)));

    assertEquals(OWNER_ID + ":" + SECOND_MODEL_ID, spec.model().modelName());
    assertEquals("wire-second", spec.model().modelId());
    assertEquals(2048, spec.outputTokens());
  }

  @Test
  void rejectsTurnWithoutBuiltinIdentityOpenStartOrCurrentModel() {
    Fixture fixture = new Fixture(List.of());
    TurnResolver.Rejected missingIdentity = fixture.rejected(fixture.pathWithStartIdentity(false));
    assertEquals(
        "Builtin Agent identity is unavailable for this turn", missingIdentity.error().message());

    TurnResolver.Rejected noOpenTurn = fixture.rejected(fixture.closedPath());
    assertEquals("open turn start is unavailable", noOpenTurn.error().message());

    fixture.setDriver("local");
    TurnResolver.Rejected driverChanged = fixture.rejected(fixture.path());
    assertEquals("Agent driver changed from builtin to local", driverChanged.error().message());

    fixture.setDriver("builtin");
    fixture.noModel();
    TurnResolver.Rejected noModel = fixture.rejected(fixture.path());
    assertEquals("current Agent has no Builtin model", noModel.error().message());

    Fixture providerMissing = new Fixture(List.of());
    providerMissing.clearProviderId();
    TurnResolver.Rejected unavailableProvider = providerMissing.rejected(providerMissing.path());
    assertEquals("model provider is unavailable: model", unavailableProvider.error().message());
  }

  @Test
  void rejectsModelWithoutToolOrReasoningSupport() {
    Fixture noTools = new Fixture(List.of("read"));
    noTools.setParsed(
        parsed(
            4096,
            1024,
            Set.of(ModelInputModality.TEXT),
            false,
            true,
            false,
            PromptCacheRetention.NONE));
    assertEquals(
        "model does not support tools: model", noTools.rejected(noTools.path()).error().message());

    Fixture noReasoning = new Fixture(List.of());
    noReasoning.setParsed(
        parsed(
            4096,
            1024,
            Set.of(ModelInputModality.TEXT),
            true,
            false,
            false,
            PromptCacheRetention.NONE));
    noReasoning.setVariant("custom");
    assertEquals(
        "model does not support reasoning: model",
        noReasoning.rejected(noReasoning.path()).error().message());
  }

  @Test
  void bindsPlacementEnvironmentForFirstContinuationAndNotificationInputModels() {
    Fixture single = new Fixture(List.of("read"));
    single.setHostPreparation(collaboration(), HostAgentContext.EMPTY);
    assertEnvironmentBound(single.resolved(single.path()));

    Fixture group = new Fixture(List.of("read"));
    group.setGroup(
        List.of(
            new GroupMemberReference(
                MODEL_ID,
                "model",
                "default",
                PROVIDER_ID,
                ProviderType.OPENAI.wireValue(),
                "wire-model",
                "model-config")),
        Map.of(
            "model-config",
            parsed(
                4096,
                1024,
                Set.of(ModelInputModality.TEXT),
                true,
                true,
                false,
                PromptCacheRetention.NONE)));
    assertEnvironmentBound(group.resolved(group.path()));

    for (TurnStartReason reason : List.of(TurnStartReason.CONTINUATION, TurnStartReason.INPUT)) {
      TurnResolver.Result singleResult =
          single.resolver.resolve(
              THREAD_ID, SESSION_ID, single.pathWithExistingHost(reason), null, null);
      TurnResolver.Resolved singleResolved =
          assertInstanceOf(TurnResolver.Resolved.class, singleResult);
      assertEnvironmentBound(singleResolved.spec());
      TurnResolver.Result groupResult =
          group.resolver.resolve(
              THREAD_ID, SESSION_ID, group.pathWithExistingHost(reason), null, null);
      assertEnvironmentBound(assertInstanceOf(TurnResolver.Resolved.class, groupResult).spec());
    }
  }

  private static void assertEnvironmentBound(ModelRequestSpec spec) {
    assertTrue(!spec.toolBindings().isEmpty());
    spec.toolBindings()
        .forEach(
            binding -> {
              assertEquals(EnvironmentId.of(ENVIRONMENT_ID), binding.environmentId());
              assertEquals("Work environment", binding.environmentName());
              assertEquals(CWD, binding.workdir());
            });
  }

  @Test
  void reloadsPromptToolsAndModelBetweenModelCallsInOneTurn() {
    Fixture fixture = new Fixture(List.of("read"));
    fixture.setSystemPrompt("first prompt");
    TurnResolver.Result firstResult =
        fixture.resolver.resolve(THREAD_ID, SESSION_ID, fixture.path(), null, null);
    ModelRequestSpec first = assertInstanceOf(TurnResolver.Resolved.class, firstResult).spec();
    assertTrue(first.systemInstruction().contains("first prompt"));
    assertEquals(OWNER_ID + ":" + MODEL_ID, first.model().modelName());
    assertEquals(
        List.of("read"),
        first.toolBindings().stream().map(binding -> binding.descriptor().name()).toList());

    fixture.setSystemPrompt("second prompt");
    fixture.setTools(List.of("shell"));
    fixture.parsedByConfig.put(
        "second-config",
        parsed(
            8192,
            2048,
            Set.of(ModelInputModality.TEXT),
            true,
            true,
            false,
            PromptCacheRetention.NONE));
    fixture.setModel(SECOND_MODEL_ID, SECOND_PROVIDER_ID, "wire-second", "second-config");
    TurnResolver.Result secondResult =
        fixture.resolver.resolve(THREAD_ID, SESSION_ID, fixture.path(), null, null);
    ModelRequestSpec second = assertInstanceOf(TurnResolver.Resolved.class, secondResult).spec();
    assertTrue(second.systemInstruction().contains("second prompt"));
    assertEquals(OWNER_ID + ":" + SECOND_MODEL_ID, second.model().modelName());
    assertEquals("wire-second", second.model().modelId());
    assertEquals(
        List.of("shell", "job_list", "job_cancel"),
        second.toolBindings().stream().map(binding -> binding.descriptor().name()).toList());
    assertTrue(first.systemInstruction().contains("first prompt"));
    assertEquals(OWNER_ID + ":" + MODEL_ID, first.model().modelName());
  }

  @Test
  void switchingToSmallerContextModelBetweenCallsRequiresCompactionFirst() {
    Fixture fixture = new Fixture(List.of());
    assertInstanceOf(
        TurnResolver.Resolved.class,
        fixture.resolver.resolve(THREAD_ID, SESSION_ID, fixture.path(), null, null));
    fixture.parsedByConfig.put(
        "small-config",
        parsed(
            1024,
            1024,
            Set.of(ModelInputModality.TEXT),
            true,
            true,
            false,
            PromptCacheRetention.NONE));
    fixture.setModel(SECOND_MODEL_ID, SECOND_PROVIDER_ID, "wire-small", "small-config");
    TurnResolver.CompactionRequired required =
        assertInstanceOf(
            TurnResolver.CompactionRequired.class,
            fixture.resolver.resolve(THREAD_ID, SESSION_ID, fixture.path(), null, null));
    assertEquals(1024, required.conversationContextWindow());
  }

  @Test
  void rejectsDeletedAgentAsAPlanningFailure() {
    Fixture fixture = new Fixture(List.of());
    doThrow(DomainException.notFound("agent"))
        .when(fixture.runtimes)
        .readCurrent(AGENT_ID, OWNER_ID, null);
    TurnResolver.Rejected rejected = fixture.rejected(fixture.path());
    assertEquals(DatabaseTurnResolver.REJECTION_CODE, rejected.error().code());
    assertNotNull(rejected.error().message());
    assertTrue(rejected.error().message().contains("agent"));
  }

  @Test
  void returnsCompactionRequiredWhenInputPlusReserveExceedsContextWindow() {
    Fixture fixture = new Fixture(List.of());
    fixture.setParsed(
        parsed(
            1024,
            1024,
            Set.of(ModelInputModality.TEXT),
            true,
            true,
            false,
            PromptCacheRetention.NONE));

    TurnResolver.CompactionRequired required =
        assertInstanceOf(
            TurnResolver.CompactionRequired.class,
            fixture.resolver.resolve(THREAD_ID, SESSION_ID, fixture.path(), null, null));
    assertEquals(1024, required.conversationContextWindow());
  }

  @Test
  void resolvesCompactionOutputBudgetFromCurrentModelAndRejectsInvalidLimit() {
    Fixture fixture = new Fixture(List.of());
    CompactionPreparation preparation =
        new CompactionPreparation(CompactionTrigger.THRESHOLD, id(90));

    TurnResolver.CompactionResolved resolved =
        assertInstanceOf(
            TurnResolver.CompactionResolved.class,
            fixture.resolver.resolve(THREAD_ID, SESSION_ID, fixture.path(), preparation, null));
    assertEquals(819L, resolved.outputBudget());

    fixture.setParsed(
        parsed(
            4096,
            0,
            Set.of(ModelInputModality.TEXT),
            true,
            true,
            false,
            PromptCacheRetention.NONE));
    assertEquals(
        "model limit.output must be a positive int, got 0",
        fixture.rejected(fixture.path(), preparation).error().message());
  }

  @Test
  void compactionBranchInheritsExistingSystemSectionsAndSkipsCurrentTools() {
    Fixture fixture = new Fixture(List.of("shell"));
    EntryPath withSystem = fixture.pathWithSystemBaseline("[role] stored baseline");
    TurnResolver.Resolved result =
        assertInstanceOf(
            TurnResolver.Resolved.class,
            fixture.resolver.resolveCompactionBranch(THREAD_ID, SESSION_ID, withSystem));

    assertEquals("[role] stored baseline", result.spec().systemSections().get("1-role"));
    assertTrue(result.spec().systemInstruction().contains("[role] stored baseline"));
    assertTrue(result.spec().toolBindings().isEmpty());

    TurnResolver.Resolved fallback =
        assertInstanceOf(
            TurnResolver.Resolved.class,
            fixture.resolver.resolveCompactionBranch(THREAD_ID, SESSION_ID, fixture.path()));
    assertTrue(fallback.spec().systemSections().containsKey("summary"));
    assertTrue(fallback.spec().systemInstruction().contains("Summarize the conversation"));
  }

  @Test
  void returnsCompactionRequiredAtEveryContextBoundary() {
    Fixture fixture = new Fixture(List.of());
    EntryPath path = fixture.pathWithUser("word ".repeat(200));
    ModelRequestSpec baseline = fixture.resolved(path);
    long estimated =
        TokenEstimator.estimateRequestTokens(path, List.of(baseline.systemInstruction()));
    long maxOutput = 64;
    for (long window : List.of(estimated + maxOutput - 1, estimated, estimated - 1)) {
      fixture.setLimits(window, maxOutput);
      TurnResolver.CompactionRequired required =
          assertInstanceOf(
              TurnResolver.CompactionRequired.class,
              fixture.resolver.resolve(THREAD_ID, SESSION_ID, path, null, null));
      assertEquals(window, required.conversationContextWindow());
    }
  }

  @Test
  void compactionBranchFallsBackToLastAssistantModelWhenCurrentModelDoesNotFit() {
    Fixture fixture = new Fixture(List.of());
    fixture.addModel(
        MODEL_ID,
        PROVIDER_ID,
        "wire-large",
        "large-config",
        parsed(
            4096,
            1024,
            Set.of(ModelInputModality.TEXT),
            true,
            true,
            false,
            PromptCacheRetention.NONE));
    fixture.addModel(
        SECOND_MODEL_ID,
        SECOND_PROVIDER_ID,
        "wire-small",
        "small-config",
        parsed(
            128,
            64,
            Set.of(ModelInputModality.TEXT),
            true,
            true,
            false,
            PromptCacheRetention.NONE));
    fixture.setModel(SECOND_MODEL_ID, SECOND_PROVIDER_ID, "wire-small", "small-config");
    ModelSelection previous =
        ModelSelection.model(new FrozenModelIdentity(OWNER_ID, MODEL_ID).encode(), "default");
    EntryPath path = compactionPath("word ".repeat(200), previous);

    ModelRequestSpec spec =
        assertInstanceOf(
                TurnResolver.Resolved.class,
                fixture.resolver.resolveCompactionBranch(THREAD_ID, SESSION_ID, path))
            .spec();

    assertEquals(OWNER_ID + ":" + MODEL_ID, spec.model().modelName());
    assertEquals("wire-large", spec.model().modelId());
    assertEquals("default", spec.variant().id());
    assertTrue(spec.outputTokens() > 0);
    assertNull(spec.groupExecution());
  }

  @Test
  void compactionBranchRejectsWhenLastAssistantModelWasDeleted() {
    Fixture fixture = new Fixture(List.of());
    fixture.addModel(
        MODEL_ID,
        PROVIDER_ID,
        "wire-large",
        "large-config",
        parsed(
            4096,
            1024,
            Set.of(ModelInputModality.TEXT),
            true,
            true,
            false,
            PromptCacheRetention.NONE));
    fixture.addModel(
        SECOND_MODEL_ID,
        SECOND_PROVIDER_ID,
        "wire-small",
        "small-config",
        parsed(
            128,
            64,
            Set.of(ModelInputModality.TEXT),
            true,
            true,
            false,
            PromptCacheRetention.NONE));
    fixture.setModel(SECOND_MODEL_ID, SECOND_PROVIDER_ID, "wire-small", "small-config");
    fixture.removeModel(MODEL_ID);
    ModelSelection previous =
        ModelSelection.model(new FrozenModelIdentity(OWNER_ID, MODEL_ID).encode(), "default");
    EntryPath path = compactionPath("word ".repeat(200), previous);

    TurnResolver.Rejected rejected =
        assertInstanceOf(
            TurnResolver.Rejected.class,
            fixture.resolver.resolveCompactionBranch(THREAD_ID, SESSION_ID, path));
    assertEquals(
        "current model context is too small for compaction and no model is available for compaction",
        rejected.error().message());
  }

  @Test
  void compactionBranchRejectsWhenLastAssistantModelBelongsToAnotherOwner() {
    Fixture fixture = new Fixture(List.of());
    fixture.addModel(
        MODEL_ID,
        PROVIDER_ID,
        "wire-large",
        "large-config",
        parsed(
            4096,
            1024,
            Set.of(ModelInputModality.TEXT),
            true,
            true,
            false,
            PromptCacheRetention.NONE));
    fixture.addModel(
        SECOND_MODEL_ID,
        SECOND_PROVIDER_ID,
        "wire-small",
        "small-config",
        parsed(
            128,
            64,
            Set.of(ModelInputModality.TEXT),
            true,
            true,
            false,
            PromptCacheRetention.NONE));
    fixture.setModel(SECOND_MODEL_ID, SECOND_PROVIDER_ID, "wire-small", "small-config");
    ModelSelection previous =
        ModelSelection.model(
            new FrozenModelIdentity(UUID.randomUUID(), MODEL_ID).encode(), "default");
    EntryPath path = compactionPath("word ".repeat(200), previous);

    TurnResolver.Rejected rejected =
        assertInstanceOf(
            TurnResolver.Rejected.class,
            fixture.resolver.resolveCompactionBranch(THREAD_ID, SESSION_ID, path));
    assertEquals(
        "current model context is too small for compaction and no model is available for compaction",
        rejected.error().message());
  }

  @Test
  void groupKeepsHostSystemSectionsAcrossContinuationNotificationAndCompactionBaseline() {
    List<EntryPath> paths =
        List.of(
            pathWithExistingHostSections(TurnStartReason.CONTINUATION),
            pathWithExistingHostSections(TurnStartReason.INPUT),
            pathWithExistingHostSectionsAfterCompaction());
    for (EntryPath path : paths) {
      Fixture single = new Fixture(List.of("read", "shell"));
      Fixture group = new Fixture(List.of("read", "shell"));
      group.setGroup(
          List.of(
              new GroupMemberReference(
                  MODEL_ID,
                  "model",
                  "default",
                  PROVIDER_ID,
                  ProviderType.OPENAI.wireValue(),
                  "wire-model",
                  "model-config")),
          Map.of(
              "model-config",
              parsed(
                  4096,
                  1024,
                  Set.of(ModelInputModality.TEXT),
                  true,
                  true,
                  false,
                  PromptCacheRetention.NONE)));

      ModelRequestSpec singleSpec =
          assertInstanceOf(
                  TurnResolver.Resolved.class,
                  single.resolver.resolve(THREAD_ID, SESSION_ID, path, null, null))
              .spec();
      ModelRequestSpec groupSpec =
          assertInstanceOf(
                  TurnResolver.Resolved.class,
                  group.resolver.resolve(THREAD_ID, SESSION_ID, path, null, null))
              .spec();

      assertEquals(singleSpec.systemSections(), groupSpec.systemSections());
      assertTrue(groupSpec.systemSections().containsKey("6-host-rules"));
      assertTrue(groupSpec.systemSections().containsKey("4-skills"));
      assertTrue(groupSpec.systemSections().containsKey("3-kk-cli"));
      assertTrue(groupSpec.systemInstruction().contains("existing rules"));
      assertTrue(groupSpec.systemInstruction().contains("existing skills"));
      assertTrue(groupSpec.systemInstruction().contains("existing cli MCP"));
    }
  }

  @Test
  void systemSectionsAreOrderedByStableNames() {
    Fixture fixture = new Fixture(List.of("read", "shell"));
    ModelRequestSpec spec =
        assertInstanceOf(
                TurnResolver.Resolved.class,
                fixture.resolver.resolve(
                    THREAD_ID,
                    SESSION_ID,
                    pathWithExistingHostSections(TurnStartReason.CONTINUATION),
                    null,
                    null))
            .spec();

    assertEquals(
        List.of("1-role", "2-collaboration", "3-kk-cli", "4-skills", "6-host-rules"),
        List.copyOf(spec.systemSections().keySet()));
  }

  @Test
  void resolvesGroupIntersectionMinimumBudgetAndFallbackExecution() {
    Fixture fixture = new Fixture(List.of("read"));
    fixture.setGroup(
        List.of(
            new GroupMemberReference(
                MODEL_ID,
                "model",
                "default",
                PROVIDER_ID,
                ProviderType.OPENAI.wireValue(),
                "wire-model",
                "model-config"),
            new GroupMemberReference(
                SECOND_MODEL_ID,
                "second",
                "default",
                SECOND_PROVIDER_ID,
                ProviderType.OPENAI_RESPONSES.wireValue(),
                "wire-second",
                "second-config")),
        Map.of(
            "model-config",
            parsed(
                4096,
                1024,
                Set.of(ModelInputModality.TEXT, ModelInputModality.IMAGE),
                true,
                true,
                false,
                PromptCacheRetention.NONE),
            "second-config",
            parsed(
                2048,
                256,
                Set.of(ModelInputModality.TEXT),
                true,
                true,
                false,
                PromptCacheRetention.NONE)));

    ModelRequestSpec spec = fixture.resolved(fixture.path());

    assertEquals(OWNER_ID + ":" + GROUP_ID, spec.model().modelName());
    assertEquals("wire-model", spec.model().modelId());
    assertEquals(Set.of(ModelInputModality.TEXT), spec.model().inputModalities());
    assertEquals(256, spec.outputTokens());
    assertNotNull(spec.groupExecution());
    assertEquals(OWNER_ID + ":" + GROUP_ID, spec.groupExecution().groupName());
    assertEquals(2, spec.groupExecution().members().size());
    assertEquals(List.of(429, 503), List.copyOf(spec.groupExecution().fallbackStatusCodes()));
    assertEquals(31, spec.groupExecution().cooldownSeconds());
    assertEnvironmentBound(spec);
  }

  @Test
  void groupCompactionBranchAppliesLowEffortToEveryMember() {
    Fixture fixture = new Fixture(List.of());
    fixture.setGroup(
        List.of(
            new GroupMemberReference(
                MODEL_ID,
                "model",
                "custom",
                PROVIDER_ID,
                ProviderType.OPENAI.wireValue(),
                "wire-model",
                "model-config"),
            new GroupMemberReference(
                SECOND_MODEL_ID,
                "second",
                "custom",
                SECOND_PROVIDER_ID,
                ProviderType.OPENAI_RESPONSES.wireValue(),
                "wire-second",
                "second-config")),
        Map.of(
            "model-config",
            parsed(
                4096,
                1024,
                Set.of(ModelInputModality.TEXT),
                true,
                true,
                true,
                PromptCacheRetention.NONE),
            "second-config",
            parsed(
                4096,
                1024,
                Set.of(ModelInputModality.TEXT),
                true,
                true,
                true,
                PromptCacheRetention.NONE)));

    TurnResolver.Resolved result =
        assertInstanceOf(
            TurnResolver.Resolved.class,
            fixture.resolver.resolveCompactionBranch(
                THREAD_ID, SESSION_ID, fixture.pathWithSystemBaseline("[role] baseline")));

    assertEquals("low", result.spec().variant().reasoningEffort());
    assertNotNull(result.spec().groupExecution());
    assertTrue(
        result.spec().groupExecution().members().stream()
            .allMatch(member -> "low".equals(member.variant().reasoningEffort())));
  }

  @Test
  void propagatesInfrastructureFailuresAndAdaptsSqlAccessFailures() {
    Fixture crashing = new Fixture(List.of());
    crashing.failParse(new IllegalStateException("model configuration store down"));
    assertThrows(
        IllegalStateException.class,
        () -> crashing.resolver.resolve(THREAD_ID, SESSION_ID, crashing.path(), null, null));

    List<DataAccessException> failures =
        List.of(
            new TransientDataAccessResourceException("transient pool exhaustion"),
            new DataAccessResourceFailureException("connection lost"),
            new DataIntegrityViolationException("constraint violated"));
    for (DataAccessException failure : failures) {
      Fixture fixture = new Fixture(List.of());
      fixture.failParse(failure);
      TurnResolveTransientException transientFailure =
          assertThrows(
              TurnResolveTransientException.class,
              () -> fixture.resolver.resolve(THREAD_ID, SESSION_ID, fixture.path(), null, null));
      assertSame(failure, transientFailure.getCause());
      assertEquals("turn resolution infrastructure unavailable", transientFailure.getMessage());
    }

    Fixture invalidConfig = new Fixture(List.of());
    invalidConfig.failParse(new IllegalArgumentException("bad config"));
    assertEquals(
        "invalid model configuration: bad config",
        invalidConfig.rejected(invalidConfig.path()).error().message());
  }

  @Test
  void wrapsInvalidPreparationAndAgentIdentityMismatchAsDeterministicRejections() {
    Fixture fixture = new Fixture(List.of());
    assertEquals(
        "turn preparation is invalid",
        fixture.rejected(fixture.path(), null, "not-json").error().message());

    Fixture mismatched = new Fixture(List.of());
    mismatched.stubOwnerMismatch();
    assertEquals(
        "current Agent does not match the turn identity",
        mismatched.rejected(mismatched.path()).error().message());
  }

  @Test
  void resolvesProviderTypeFromProviderAndMatchesFactory() {
    Fixture fixture = new Fixture(List.of());
    for (ProviderType providerType : ProviderType.values()) {
      fixture.setProviderType(providerType);
      assertEquals(
          providerType, fixture.resolved(fixture.path()).providerType(), providerType.toString());
    }

    Fixture missingFactory = new Fixture(List.of(), false);
    TurnResolver.Rejected rejected = missingFactory.rejected(missingFactory.path());
    assertTrue(
        rejected.error().message().startsWith("provider factory not found for provider "),
        rejected.error().message());
  }

  @Test
  void contextWindowReadsCurrentAgentBudgetAndFailsClosed() {
    Fixture fixture = new Fixture(List.of());
    TurnIdentity.AgentRef agentRef =
        new TurnIdentity.AgentRef(AGENT_ID, OWNER_ID, BuiltinExecution.DRIVER);

    assertEquals(OptionalInt.of(4096), fixture.resolver.contextWindow(agentRef, null));

    fixture.setDriver("local");
    assertEquals(OptionalInt.empty(), fixture.resolver.contextWindow(agentRef, null));

    fixture.setDriver("builtin");
    fixture.noModel();
    assertEquals(OptionalInt.empty(), fixture.resolver.contextWindow(agentRef, null));

    fixture.failParse(new IllegalArgumentException("bad config"));
    assertEquals(OptionalInt.empty(), fixture.resolver.contextWindow(agentRef, null));
  }

  @Test
  void rejectsNullThreadOrRootSessionAndMissingIdentity() {
    Fixture fixture = new Fixture(List.of());
    EntryPath path = fixture.path();
    assertThrows(
        NullPointerException.class,
        () -> fixture.resolver.resolve(null, SESSION_ID, path, null, null));
    assertThrows(
        NullPointerException.class,
        () -> fixture.resolver.resolve(THREAD_ID, null, path, null, null));
    assertThrows(
        NullPointerException.class,
        () -> fixture.resolver.resolve(THREAD_ID, SESSION_ID, null, null, null));
  }

  @Test
  void configuredToolsPreserveExactAgentOrderAndNeverAddImplicitTools() {
    Fixture ordered = new Fixture(List.of("shell", "read"));
    ordered.setHostPreparation(collaboration(), HostAgentContext.EMPTY);
    ModelRequestSpec orderedSpec = ordered.resolved(ordered.path());
    assertEquals(
        List.of("shell", "read", "job_list", "job_cancel"),
        orderedSpec.toolBindings().stream().map(b -> b.descriptor().name()).toList());
    assertEquals(
        EnvironmentSupport.REQUIRED, orderedSpec.toolBindings().get(0).environmentSupport());
    assertEquals(EnvironmentSupport.ROUTED, orderedSpec.toolBindings().get(1).environmentSupport());
    assertEquals(EnvironmentSupport.NONE, orderedSpec.toolBindings().get(2).environmentSupport());

    Fixture none = new Fixture(List.of());
    assertTrue(none.resolved(none.path()).toolBindings().isEmpty());
  }

  @Test
  void rejectsMissingInternalAndUnsupportedTools() {
    Fixture missing = new Fixture(List.of("ghost"));
    assertEquals("tool not found: ghost", missing.rejected(missing.path()).error().message());

    Fixture base = new Fixture(List.of("secret"));
    EnvironmentRepository environments = mock(EnvironmentRepository.class);
    Environment environment = mock(Environment.class);
    when(environment.getName()).thenReturn("Work environment");
    when(environments.getById(any())).thenReturn(environment);
    DatabaseAgentTurnContextResolver contextResolver =
        new DatabaseAgentTurnContextResolver(
            TestRuntimeToolCatalogSource.of(internalCatalogWithInternalTool()),
            new AgentPromptComposer(),
            environments);
    DatabaseTurnResolver resolver =
        new DatabaseTurnResolver(
            base.runtimes,
            base.access,
            base.modelRepository,
            base.parser,
            base.groupCodec,
            base.factories,
            () -> new CompactionConfig(20_000),
            contextResolver,
            (path, messages) -> TokenEstimator.estimateRequestTokens(path, messages),
            new SystemSettingsSnapshot(SystemSettingsTestFixture.DEFAULT));
    TurnResolver.Rejected rejected =
        assertInstanceOf(
            TurnResolver.Rejected.class,
            resolver.resolve(THREAD_ID, SESSION_ID, base.path(), null, null));
    assertEquals(DatabaseTurnResolver.REJECTION_CODE, rejected.error().code());
    assertEquals(
        "internal tool cannot be selected by an Agent: secret", rejected.error().message());
  }

  private static HarnessCatalog internalCatalogWithInternalTool() {
    Tool internal = mock(Tool.class);
    when(internal.descriptor())
        .thenReturn(
            new ToolDescriptor(
                "secret",
                "internal",
                "secret",
                new InputSchema(null, Map.of(), Set.of(), false),
                ToolSideEffect.READ_ONLY,
                Duration.ZERO));
    when(internal.requirements()).thenReturn(ToolRequirements.none());
    return HarnessCatalog.from(
        List.of(
            new BuiltinHarnessContributor(
                BuiltinFileToolsTestSupport.fileTools(),
                internalTaskTool(),
                () -> {
                  throw new UnsupportedOperationException();
                }),
            TestHarnessContributors.of(
                new ContributorDescriptor(new ContributorId("test"), "Test", "1", Set.of()),
                registrar ->
                    registrar.registerTool("secret", internal, ToolVisibility.INTERNAL, 0))));
  }

  private static Tool internalTaskTool() {
    Tool task = mock(Tool.class);
    when(task.descriptor())
        .thenReturn(
            new ToolDescriptor(
                "task",
                "Delegate work",
                "task",
                new InputSchema(null, Map.of(), Set.of(), false),
                ToolSideEffect.NON_IDEMPOTENT,
                Duration.ZERO));
    when(task.requirements()).thenReturn(ToolRequirements.none());
    return task;
  }

  @Test
  void resolvesSubagentAllowlistIntoTaskPromptAndBindings() {
    Fixture fixture = new Fixture(List.of("task"));
    fixture.subagents.add(new SubagentRuntime(id(31), "reviewer", "Review <work>", null));
    fixture.reload();
    ModelRequestSpec spec = fixture.resolved(fixture.path());
    assertEquals(
        List.of("task", "job_list", "job_cancel"),
        spec.toolBindings().stream().map(b -> b.descriptor().name()).toList());
    assertTrue(spec.systemInstruction().contains("<name>reviewer</name>"));
    assertTrue(spec.systemInstruction().contains("Review &lt;work&gt;"));
  }

  @Test
  void projectsConversationHistoryInRootToHeadOrderIgnoringBoundariesAndErrors() {
    Fixture fixture = new Fixture(List.of());
    EntryPath path = conversationHistory();
    ModelRequestSpec spec = fixture.resolved(path);
    ProviderRequest request = new ModelRequestMaterializer().materialize(path, spec);
    assertEquals(List.of("first user", "partial text", "custom note"), messageTexts(request));
    assertEquals(ProviderMessageRole.USER, request.messages().get(0).role());
    assertEquals(ProviderMessageRole.ASSISTANT, request.messages().get(1).role());
  }

  @Test
  void excludesFailedAttemptsAndErrorPartialsFromProviderContext() {
    Fixture fixture = new Fixture(List.of());
    EntryPath path = failedAttemptHistory();
    ModelRequestSpec spec = fixture.resolved(path);
    ProviderRequest request = new ModelRequestMaterializer().materialize(path, spec);
    assertEquals(List.of("visible user"), messageTexts(request));
  }

  @Test
  void latestCompleteCompactionWinsAndSuppressesInternalCompactionMessages() {
    Fixture fixture = new Fixture(List.of());
    EntryPath path = compactedHistory();
    ModelRequestSpec spec = fixture.resolved(path);
    ProviderRequest request = new ModelRequestMaterializer().materialize(path, spec);
    List<String> texts = messageTexts(request);
    assertEquals(5, texts.size(), texts.toString());
    assertTrue(texts.get(0).contains("latest summary"), texts.get(0));
    assertFalse(texts.get(0).contains("old summary"), texts.get(0));
    assertEquals("second user", texts.get(1));
    assertEquals("second reply", texts.get(2));
    assertEquals("third user", texts.get(3));
    assertEquals("third reply", texts.get(4));
  }

  @Test
  void corruptCompactionCutReferenceFailsClosed() {
    Fixture fixture = new Fixture(List.of());
    assertThrows(IllegalStateException.class, () -> fixture.resolved(corruptCompactionHistory()));
  }

  @Test
  void estimatesNamedSystemSectionsAndCompactionOnlyAfterReserveExceedsWindow() {
    Fixture fixture = new Fixture(List.of());
    EntryPath path = fixture.path();
    long estimated =
        TokenEstimator.estimateRequestTokens(
            path, List.of(fixture.resolved(path).systemInstruction()));
    long reserve = new CompactionConfig(20_000).effectiveReserve(1024);

    fixture.setLimits(estimated + reserve, 1024);
    assertInstanceOf(
        TurnResolver.Resolved.class,
        fixture.resolver.resolve(THREAD_ID, SESSION_ID, path, null, null));

    fixture.setLimits(estimated + reserve - 1, 1024);
    TurnResolver.CompactionRequired required =
        assertInstanceOf(
            TurnResolver.CompactionRequired.class,
            fixture.resolver.resolve(THREAD_ID, SESSION_ID, path, null, null));
    assertEquals(estimated + reserve - 1, required.conversationContextWindow());
  }

  @Test
  void buildsGroupRequestsWithMinimumBudgetsAndRejectsInvalidSelections() {
    Fixture fixture = new Fixture(List.of());
    fixture.setGroup(
        List.of(
            new GroupMemberReference(
                MODEL_ID,
                "model",
                "default",
                PROVIDER_ID,
                ProviderType.OPENAI.wireValue(),
                "wire-model",
                "model-config"),
            new GroupMemberReference(
                SECOND_MODEL_ID,
                "second",
                "default",
                SECOND_PROVIDER_ID,
                ProviderType.OPENAI_RESPONSES.wireValue(),
                "wire-second",
                "second-config")),
        Map.of(
            "model-config",
            parsed(
                4096,
                1024,
                Set.of(ModelInputModality.TEXT, ModelInputModality.IMAGE),
                true,
                true,
                false,
                PromptCacheRetention.NONE),
            "second-config",
            parsed(
                2048,
                256,
                Set.of(ModelInputModality.TEXT),
                true,
                true,
                false,
                PromptCacheRetention.NONE)));
    ModelRequestSpec spec = fixture.resolved(fixture.path());
    assertEquals(2, spec.groupExecution().members().size());
    assertEquals(256, spec.outputTokens());
    assertEquals(Set.of(ModelInputModality.TEXT), spec.model().inputModalities());
    assertEquals(
        List.of("wire-model", "wire-second"),
        spec.groupExecution().members().stream().map(m -> m.model().modelId()).toList());

    Fixture empty = new Fixture(List.of());
    empty.setGroup(List.of(), Map.of());
    assertEquals(
        "model group has no members: group", empty.rejected(empty.path()).error().message());
  }

  @Test
  void compactionRejectsWhenSummaryCannotFitOrConfigurationIsInvalid() {
    Fixture fixture = new Fixture(List.of());
    fixture.setParsed(
        parsed(
            4096,
            1,
            Set.of(ModelInputModality.TEXT),
            true,
            true,
            false,
            PromptCacheRetention.NONE));
    CompactionPreparation preparation =
        new CompactionPreparation(CompactionTrigger.THRESHOLD, id(90));
    assertEquals(
        "compaction output budget must be a positive int, got 0",
        fixture.rejected(fixture.path(), preparation).error().message());

    Fixture invalid = new Fixture(List.of());
    invalid.failParse(new IllegalArgumentException("broken model config"));
    assertEquals(
        "invalid model configuration: broken model config",
        invalid.rejected(invalid.path(), preparation).error().message());
  }

  @Test
  void persistedRequestSpecStaysFrozenWhileNextCallUsesCurrentAgentConfiguration() {
    Fixture fixture = new Fixture(List.of("read"));
    fixture.setSystemPrompt("first prompt");
    fixture.setHostPreparation(collaboration(), HostAgentContext.EMPTY);
    EntryPath path = fixture.path();
    ModelRequestSpec persisted = fixture.resolved(path);
    assertTrue(persisted.systemInstruction().contains("first prompt"));

    fixture.setSystemPrompt("changed prompt");
    fixture.setTools(List.of("shell"));
    ModelRequestSpec next = fixture.resolved(path);
    assertTrue(next.systemInstruction().contains("changed prompt"));
    assertTrue(persisted.systemInstruction().contains("first prompt"));
    assertEquals(
        List.of("read"),
        persisted.toolBindings().stream().map(b -> b.descriptor().name()).toList());
    assertEquals(
        List.of("shell", "job_list", "job_cancel"),
        next.toolBindings().stream().map(b -> b.descriptor().name()).toList());
    assertEquals(1024, persisted.outputTokens());
  }

  private static List<String> messageTexts(ProviderRequest request) {
    return request.messages().stream()
        .map(
            message ->
                String.join(
                    "",
                    message.contents().stream()
                        .map(block -> ((ProviderTextBlock) block).text())
                        .toList()))
        .toList();
  }

  private static EntryPath conversationHistory() {
    BranchSettings settings = new BranchSettings(AGENT_ID, null);
    return new EntryPath(
        List.of(
            new Entry(id(1), SESSION_ID, null, new RootPayload(settings), NOW),
            new Entry(
                id(8),
                SESSION_ID,
                id(1),
                new SystemPayload(Map.of("1-role", "role"), List.of(), List.of(), true),
                NOW),
            turn(id(2), id(8), settings),
            user(id(3), id(2), "first user"),
            assistant(id(4), id(3), "partial text"),
            turnEnd(id(5), id(4), id(2)),
            turn(id(7), id(5), settings),
            user(id(6), id(7), "custom note")));
  }

  private static EntryPath failedAttemptHistory() {
    BranchSettings settings = new BranchSettings(AGENT_ID, null);
    return new EntryPath(
        List.of(
            new Entry(id(1), SESSION_ID, null, new RootPayload(settings), NOW),
            turn(id(2), id(1), settings),
            user(id(3), id(2), "visible user"),
            new Entry(
                id(4),
                SESSION_ID,
                id(3),
                new AssistantErrorPayload(new AssistantError("FAILED", "provider exploded"), null),
                NOW)));
  }

  private static EntryPath compactedHistory() {
    BranchSettings settings = new BranchSettings(AGENT_ID, null);
    List<Entry> entries = new ArrayList<>();
    entries.add(new Entry(id(1), SESSION_ID, null, new RootPayload(settings), NOW));
    entries.add(turn(id(2), id(1), settings));
    entries.add(user(id(3), id(2), "first user"));
    entries.add(assistant(id(4), id(3), "first reply"));
    entries.add(turnEnd(id(5), id(4), id(2)));
    addCompaction(entries, 6, id(5), settings, id(4), "old summary", true);
    entries.add(turn(id(10), entries.getLast().id(), settings));
    entries.add(user(id(11), id(10), "second user"));
    entries.add(assistant(id(12), id(11), "second reply"));
    entries.add(turnEnd(id(13), id(12), id(10)));
    addCompaction(entries, 14, id(13), settings, id(11), "latest summary", true);
    entries.add(turn(id(18), entries.getLast().id(), settings));
    entries.add(user(id(19), id(18), "third user"));
    entries.add(assistant(id(20), id(19), "third reply"));
    return new EntryPath(entries);
  }

  private static EntryPath corruptCompactionHistory() {
    BranchSettings settings = new BranchSettings(AGENT_ID, null);
    List<Entry> entries = new ArrayList<>();
    entries.add(new Entry(id(1), SESSION_ID, null, new RootPayload(settings), NOW));
    entries.add(turn(id(2), id(1), settings));
    entries.add(user(id(3), id(2), "first user"));
    entries.add(assistant(id(4), id(3), "first reply"));
    entries.add(turnEnd(id(5), id(4), id(2)));
    addCompaction(entries, 6, id(5), settings, id(999), "summary", true);
    entries.add(turn(id(10), entries.getLast().id(), settings));
    entries.add(user(id(11), id(10), "next"));
    return new EntryPath(entries);
  }

  private static void addCompaction(
      List<Entry> entries,
      long startNum,
      UUID parent,
      BranchSettings settings,
      UUID cut,
      String summary,
      boolean continueModel) {
    UUID startId = id(startNum);
    TurnIdentity identity =
        new TurnIdentity(
            id(startNum + 100),
            ACTOR_ID,
            new UUID(0L, 999L),
            new TurnIdentity.AgentRef(AGENT_ID, OWNER_ID, BuiltinExecution.DRIVER),
            new TurnIdentity.Placement(ENVIRONMENT_ID, new UUID(0L, 998L), CWD),
            List.of(),
            id(1),
            0);
    entries.add(
        new Entry(
            startId,
            SESSION_ID,
            parent,
            new TurnStartPayload(
                TurnStartReason.COMPACTION,
                settings,
                THREAD_ID,
                CompactionStart.pending(CompactionTrigger.THRESHOLD, cut),
                identity),
            NOW));
    UUID resultId = id(startNum + 1);
    entries.add(
        new Entry(resultId, SESSION_ID, startId, new CompactionPayload(summary, null), NOW));
    entries.add(
        new Entry(
            id(startNum + 2),
            SESSION_ID,
            resultId,
            new TurnEndPayload(startId, TurnEndOutcome.COMPLETED, continueModel, null, null),
            NOW));
  }

  private static Entry turn(UUID id, UUID parent, BranchSettings settings) {
    TurnIdentity identity =
        new TurnIdentity(
            id(99),
            ACTOR_ID,
            new UUID(0L, 999L),
            new TurnIdentity.AgentRef(AGENT_ID, OWNER_ID, BuiltinExecution.DRIVER),
            new TurnIdentity.Placement(ENVIRONMENT_ID, new UUID(0L, 998L), CWD),
            List.of(),
            id(1),
            0);
    return new Entry(
        id,
        SESSION_ID,
        parent,
        new TurnStartPayload(TurnStartReason.INPUT, settings, THREAD_ID, null, identity),
        NOW);
  }

  private static Entry user(UUID id, UUID parent, String text) {
    return new Entry(
        id,
        SESSION_ID,
        parent,
        new MessagePayload(
            new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent(text))),
            null,
            null),
        NOW);
  }

  private static EntryPath compactionPath(String text, ModelSelection previousModel) {
    BranchSettings settings = new BranchSettings(AGENT_ID, null);
    TurnIdentity identity =
        new TurnIdentity(
            id(99),
            ACTOR_ID,
            new UUID(0L, 999L),
            new TurnIdentity.AgentRef(AGENT_ID, OWNER_ID, BuiltinExecution.DRIVER),
            new TurnIdentity.Placement(ENVIRONMENT_ID, new UUID(0L, 998L), CWD),
            List.of(),
            id(1),
            0);
    Entry root = new Entry(id(1), SESSION_ID, null, new RootPayload(settings), NOW);
    Entry start =
        new Entry(
            id(2),
            SESSION_ID,
            id(1),
            new TurnStartPayload(TurnStartReason.INPUT, settings, THREAD_ID, null, identity),
            NOW.plusSeconds(1));
    Entry user = user(id(3), id(2), text);
    Entry assistant = assistantWithModel(id(4), id(3), "previous reply", previousModel);
    Entry end = turnEnd(id(5), id(4), id(2));
    Entry nextStart =
        new Entry(
            id(6),
            SESSION_ID,
            id(5),
            new TurnStartPayload(TurnStartReason.INPUT, settings, THREAD_ID, null, identity),
            NOW.plusSeconds(2));
    return new EntryPath(List.of(root, start, user, assistant, end, nextStart));
  }

  private static Entry assistantWithModel(UUID id, UUID parent, String text, ModelSelection model) {
    return new Entry(
        id,
        SESSION_ID,
        parent,
        new MessagePayload(
            new AgentMessage(AgentMessageRole.ASSISTANT, List.of(new TextMessageContent(text))),
            new AssistantMessageMetadata(
                GenerationStopReason.COMPLETE,
                new ModelUsage(1L, 2L, 0L, 0L, Map.of(), 0L, 3L),
                null,
                model,
                NOW,
                null),
            null),
        NOW);
  }

  private static EntryPath pathWithExistingHostSections(TurnStartReason reason) {
    BranchSettings settings = new BranchSettings(AGENT_ID, null);
    TurnIdentity identity =
        new TurnIdentity(
            id(99),
            ACTOR_ID,
            new UUID(0L, 999L),
            new TurnIdentity.AgentRef(AGENT_ID, OWNER_ID, BuiltinExecution.DRIVER),
            new TurnIdentity.Placement(ENVIRONMENT_ID, new UUID(0L, 998L), CWD),
            List.of(),
            id(1),
            0);
    return new EntryPath(
        List.of(
            new Entry(id(1), SESSION_ID, null, new RootPayload(settings), NOW),
            new Entry(
                id(2),
                SESSION_ID,
                id(1),
                new SystemPayload(
                    Map.of(
                        "1-role", "existing role",
                        "2-collaboration", "existing collab",
                        "3-kk-cli", "existing cli MCP",
                        "4-skills", "existing skills",
                        "6-host-rules", "existing rules"),
                    List.of(),
                    List.of(),
                    true),
                NOW.plusSeconds(1)),
            new Entry(
                id(3),
                SESSION_ID,
                id(2),
                new TurnStartPayload(TurnStartReason.INPUT, settings, THREAD_ID, null, identity),
                NOW.plusSeconds(2)),
            user(id(4), id(3), "hello"),
            assistant(id(5), id(4), "reply"),
            turnEnd(id(6), id(5), id(3)),
            new Entry(
                id(7),
                SESSION_ID,
                id(6),
                new TurnStartPayload(reason, settings, THREAD_ID, null, identity),
                NOW.plusSeconds(3))));
  }

  private static EntryPath pathWithExistingHostSectionsAfterCompaction() {
    BranchSettings settings = new BranchSettings(AGENT_ID, null);
    TurnIdentity identity =
        new TurnIdentity(
            id(99),
            ACTOR_ID,
            new UUID(0L, 999L),
            new TurnIdentity.AgentRef(AGENT_ID, OWNER_ID, BuiltinExecution.DRIVER),
            new TurnIdentity.Placement(ENVIRONMENT_ID, new UUID(0L, 998L), CWD),
            List.of(),
            id(1),
            0);
    List<Entry> entries = new ArrayList<>();
    entries.add(new Entry(id(1), SESSION_ID, null, new RootPayload(settings), NOW));
    entries.add(
        new Entry(
            id(2),
            SESSION_ID,
            id(1),
            new SystemPayload(
                Map.of(
                    "1-role", "existing role",
                    "2-collaboration", "existing collab",
                    "3-kk-cli", "existing cli MCP",
                    "4-skills", "existing skills",
                    "6-host-rules", "existing rules"),
                List.of(),
                List.of(),
                true),
            NOW.plusSeconds(1)));
    entries.add(
        new Entry(
            id(3),
            SESSION_ID,
            id(2),
            new TurnStartPayload(TurnStartReason.INPUT, settings, THREAD_ID, null, identity),
            NOW.plusSeconds(2)));
    entries.add(user(id(4), id(3), "hello"));
    entries.add(assistant(id(5), id(4), "reply"));
    entries.add(turnEnd(id(6), id(5), id(3)));
    addCompaction(entries, 7, id(6), settings, id(4), "summary", true);
    entries.add(
        new Entry(
            id(10),
            SESSION_ID,
            id(9),
            new TurnStartPayload(TurnStartReason.INPUT, settings, THREAD_ID, null, identity),
            NOW.plusSeconds(3)));
    return new EntryPath(entries);
  }

  private static Entry assistant(UUID id, UUID parent, String text) {
    return new Entry(
        id,
        SESSION_ID,
        parent,
        new MessagePayload(
            new AgentMessage(AgentMessageRole.ASSISTANT, List.of(new TextMessageContent(text))),
            new AssistantMessageMetadata(
                GenerationStopReason.COMPLETE, new ModelUsage(1L, 2L, 0L, 0L, Map.of(), 0L, 3L)),
            null),
        NOW);
  }

  private static Entry turnEnd(UUID id, UUID parent, UUID turnStartEntryId) {
    return new Entry(
        id,
        SESSION_ID,
        parent,
        new TurnEndPayload(turnStartEntryId, TurnEndOutcome.COMPLETED, false, null, null),
        NOW);
  }

  private static CollaborationContext collaboration() {
    return new CollaborationContext(
        UUID.fromString("00000000-0000-0000-0000-000000000105"),
        "Project space",
        SESSION_ID,
        THREAD_ID,
        CurrentEnvironmentContext.selected(
            EnvironmentId.of(ENVIRONMENT_ID),
            "Work environment",
            "Fixture environment",
            new DaemonHostInfo(
                DaemonOperatingSystem.LINUX,
                "UTC",
                "developer",
                "/srv/fixture-home",
                "/tmp",
                "x86_64")),
        "x86_64",
        CWD,
        List.of("shared-mcp"),
        List.of("actor-plugin"));
  }

  private static String preparation(
      CollaborationContext collaboration, HostAgentContext hostContext) {
    ObjectNode root = HarnessJson.STRICT.createObjectNode();
    ObjectNode builtin = root.putObject("builtin");
    builtin.set("collaboration", HarnessJson.STRICT.valueToTree(collaboration));
    builtin.set("host", HarnessJson.STRICT.valueToTree(hostContext));
    return root.toString();
  }

  private static ParsedAgentModelConfig parsed(
      long contextWindow,
      long maxOutputTokens,
      Set<ModelInputModality> modalities,
      boolean tools,
      boolean reasoning,
      boolean messageLevelEffort,
      PromptCacheRetention retention) {
    return new ParsedAgentModelConfig(
        contextWindow,
        maxOutputTokens,
        modalities,
        tools,
        reasoning,
        messageLevelEffort,
        messageLevelEffort,
        List.of(
            new ModelVariant("default", null, retention, null),
            new ModelVariant("custom", "medium", retention, null)),
        "default",
        null);
  }

  private static UUID id(long value) {
    return new UUID(0L, value);
  }

  private static final class AlternateConfiguration {
    private final UUID modelId;
    private final UUID providerId;
    private final String modelName;
    private final String wireModelId;
    private final String configJson;
    private final ParsedAgentModelConfig parsed;

    private AlternateConfiguration(
        UUID modelId,
        UUID providerId,
        String modelName,
        String wireModelId,
        String configJson,
        ParsedAgentModelConfig parsed) {
      this.modelId = modelId;
      this.providerId = providerId;
      this.modelName = modelName;
      this.wireModelId = wireModelId;
      this.configJson = configJson;
      this.parsed = parsed;
    }

    private Model model() {
      return Model.builder()
          .id(modelId)
          .ownerUserId(OWNER_ID)
          .name(modelName)
          .kind(ModelKind.MODEL)
          .providerId(providerId)
          .modelId(wireModelId)
          .configJson(configJson)
          .version(1L)
          .build();
    }
  }

  private static final class Fixture {

    private static final UUID NO_MODEL = new UUID(0L, 0L);

    private final AgentRuntimeReader runtimes = mock(AgentRuntimeReader.class);
    private final AgentAccessQuery access = mock(AgentAccessQuery.class);
    private final ModelRepository modelRepository = mock(ModelRepository.class);
    private final ModelRuntimeConfigParser parser = mock(ModelRuntimeConfigParser.class);
    private final ModelGroupConfigCodec groupCodec = mock(ModelGroupConfigCodec.class);
    private final Map<String, ParsedAgentModelConfig> parsedByConfig = new HashMap<>();
    private final Map<UUID, String> providerKinds = new HashMap<>();
    private final Map<UUID, Model> modelsById = new HashMap<>();
    private final Map<ProviderType, ProviderFactory> factories = new EnumMap<>(ProviderType.class);
    private final DatabaseAgentTurnContextResolver contextResolver;
    private final DatabaseTurnResolver resolver;
    private final List<SubagentRuntime> subagents = new ArrayList<>();
    private final ParsedAgentModelConfig defaultParsed =
        parsed(
            4096,
            1024,
            Set.of(ModelInputModality.TEXT),
            true,
            true,
            false,
            PromptCacheRetention.NONE);

    private List<String> tools = new ArrayList<>();
    private String systemPrompt = "agent system prompt";
    private String wireModelId = "wire-model";
    private String modelConfig = "model-config";
    private String driver = BuiltinExecution.DRIVER;
    private String variant = "custom";
    private ProviderType providerType = ProviderType.OPENAI;
    private boolean ownerMismatch;
    private boolean hasModel = true;
    private UUID currentProviderId = PROVIDER_ID;
    private UUID currentModelId = MODEL_ID;
    private Model groupModel;
    private List<HostAgentContext> hostContext = List.of();
    private CollaborationContext collaboration;
    private List<String> estimatedSystemMessages = List.of();

    private Fixture(List<String> tools) {
      this(tools, true);
    }

    private Fixture(List<String> tools, boolean registerFactories) {
      this.tools = new ArrayList<>(tools);
      parsedByConfig.put("model-config", defaultParsed);
      when(parser.parse(anyString()))
          .thenAnswer(
              invocation -> {
                String config = invocation.getArgument(0);
                ParsedAgentModelConfig parsed = parsedByConfig.get(config);
                if (parsed == null) {
                  throw new IllegalArgumentException("unknown model config: " + config);
                }
                return parsed;
              });
      when(access.providerType(any(), any()))
          .thenAnswer(
              invocation -> {
                UUID owner = invocation.getArgument(0);
                UUID providerId = invocation.getArgument(1);
                if (!OWNER_ID.equals(owner) || providerId == null) {
                  throw new IllegalArgumentException("invalid provider owner");
                }
                String kind = providerKinds.get(providerId);
                if (kind == null) {
                  throw new IllegalArgumentException("missing provider " + providerId);
                }
                return kind;
              });
      when(access.groupMemberReferences(any(), any())).thenAnswer(invocation -> List.of());
      when(modelRepository.getById(any(), any()))
          .thenAnswer(
              invocation -> {
                UUID owner = invocation.getArgument(0);
                UUID id = invocation.getArgument(1);
                if (!OWNER_ID.equals(owner)) {
                  return null;
                }
                Model registered = modelsById.get(id);
                if (registered != null) {
                  return registered;
                }
                if (currentModelId.equals(id) && groupModel == null) {
                  return currentModel();
                }
                if (groupModel != null && GROUP_ID.equals(id)) {
                  return groupModel;
                }
                return null;
              });
      if (registerFactories) {
        for (ProviderType type : ProviderType.values()) {
          ProviderFactory factory = mock(ProviderFactory.class);
          when(factory.providerType()).thenReturn(type);
          factories.put(type, factory);
        }
      }
      EnvironmentRepository environments = mock(EnvironmentRepository.class);
      Environment environment = mock(Environment.class);
      when(environment.getName()).thenReturn("Work environment");
      when(environments.getById(any())).thenReturn(environment);
      contextResolver =
          new DatabaseAgentTurnContextResolver(
              TestRuntimeToolCatalogSource.of(catalog()), new AgentPromptComposer(), environments);
      resolver =
          new DatabaseTurnResolver(
              runtimes,
              access,
              modelRepository,
              parser,
              groupCodec,
              factories,
              () -> new CompactionConfig(20_000),
              contextResolver,
              (path, messages) -> {
                estimatedSystemMessages = List.copyOf(messages);
                return TokenEstimator.estimateRequestTokens(path, messages);
              },
              new SystemSettingsSnapshot(SystemSettingsTestFixture.DEFAULT));
      reload();
    }

    private static HarnessCatalog catalog() {
      Tool taskTool = mock(Tool.class);
      when(taskTool.descriptor())
          .thenReturn(
              new ToolDescriptor(
                  "task",
                  "Delegate work",
                  "task",
                  new InputSchema(null, Map.of(), Set.of(), false),
                  ToolSideEffect.NON_IDEMPOTENT,
                  Duration.ZERO));
      when(taskTool.requirements()).thenReturn(ToolRequirements.none());
      return HarnessCatalog.from(
          List.of(
              new BuiltinHarnessContributor(
                  BuiltinFileToolsTestSupport.fileTools(),
                  taskTool,
                  () -> {
                    throw new UnsupportedOperationException("job execution not used");
                  })));
    }

    private Agent agent() {
      return Agent.builder()
          .id(AGENT_ID)
          .ownerUserId(OWNER_ID)
          .name("assistant")
          .driver(driver)
          .systemPrompt(systemPrompt)
          .tools(List.copyOf(tools))
          .version(1L)
          .build();
    }

    private AgentRuntime runtime() {
      Model model = hasModel ? currentModel() : null;
      UUID owner = ownerMismatch ? UUID.randomUUID() : OWNER_ID;
      return new AgentRuntime(agent(), owner, 1L, model, variant, List.copyOf(subagents), null);
    }

    private Model currentModel() {
      if (groupModel != null) {
        return groupModel;
      }
      return Model.builder()
          .id(currentModelId)
          .ownerUserId(OWNER_ID)
          .name("model")
          .kind(ModelKind.MODEL)
          .providerId(currentProviderId)
          .modelId(wireModelId)
          .configJson(modelConfig)
          .version(1L)
          .build();
    }

    private void reload() {
      providerKinds.put(PROVIDER_ID, providerType.wireValue());
      if (groupModel != null) {
        providerKinds.put(SECOND_PROVIDER_ID, ProviderType.OPENAI_RESPONSES.wireValue());
      }
      when(runtimes.readCurrent(AGENT_ID, OWNER_ID, null)).thenReturn(runtime());
      when(runtimes.readCurrent(AGENT_ID, UUID.randomUUID(), null)).thenReturn(runtime());
    }

    private void setTools(List<String> value) {
      tools = new ArrayList<>(value);
      reload();
    }

    private void setVariant(String value) {
      variant = value;
      reload();
    }

    private void setSystemPrompt(String value) {
      systemPrompt = value;
      reload();
    }

    private void setModel(UUID modelId, UUID providerId, String wire, String config) {
      currentModelId = modelId;
      currentProviderId = providerId;
      wireModelId = wire;
      modelConfig = config;
      providerKinds.put(providerId, ProviderType.OPENAI.wireValue());
      modelsById.put(modelId, currentModel());
      reload();
    }

    private void addModel(
        UUID modelId, UUID providerId, String wire, String config, ParsedAgentModelConfig parsed) {
      parsedByConfig.put(config, parsed);
      providerKinds.put(providerId, ProviderType.OPENAI.wireValue());
      modelsById.put(
          modelId,
          Model.builder()
              .id(modelId)
              .ownerUserId(OWNER_ID)
              .name("model-" + modelId)
              .kind(ModelKind.MODEL)
              .providerId(providerId)
              .modelId(wire)
              .configJson(config)
              .version(1L)
              .build());
      reload();
    }

    private void removeModel(UUID modelId) {
      modelsById.remove(modelId);
      reload();
    }

    private void setDriver(String value) {
      driver = value;
      reload();
    }

    private void setProviderType(ProviderType value) {
      providerType = value;
      reload();
    }

    private void setLimits(long contextWindow, long maxOutputTokens) {
      parsedByConfig.put(
          "model-config",
          parsed(
              contextWindow,
              maxOutputTokens,
              Set.of(ModelInputModality.TEXT),
              true,
              true,
              false,
              PromptCacheRetention.NONE));
      reload();
    }

    private void setParsed(ParsedAgentModelConfig parsed) {
      parsedByConfig.put("model-config", parsed);
      reload();
    }

    private void noModel() {
      hasModel = false;
      reload();
    }

    private void clearProviderId() {
      currentProviderId = null;
      reload();
    }

    private void clearFactories() {
      factories.clear();
    }

    private void failParse(RuntimeException error) {
      when(parser.parse("model-config")).thenThrow(error);
    }

    private void stubOwnerMismatch() {
      ownerMismatch = true;
      reload();
    }

    private void setHostPreparation(CollaborationContext value, HostAgentContext host) {
      collaboration = value;
      hostContext = List.of(host);
    }

    private void addAlternate(AlternateConfiguration alternate) {
      parsedByConfig.put(alternate.configJson, alternate.parsed);
      providerKinds.put(alternate.providerId, ProviderType.OPENAI.wireValue());
    }

    private void stubOverride(ExecutionSelection override, Model model, String effectiveVariant) {
      AgentRuntime overridden =
          new AgentRuntime(
              agent(), OWNER_ID, 1L, model, effectiveVariant, List.copyOf(subagents), override);
      when(runtimes.readCurrent(AGENT_ID, OWNER_ID, override)).thenReturn(overridden);
    }

    private void setGroup(
        List<GroupMemberReference> references, Map<String, ParsedAgentModelConfig> configs) {
      parsedByConfig.putAll(configs);
      groupModel =
          Model.builder()
              .id(GROUP_ID)
              .ownerUserId(OWNER_ID)
              .name("group")
              .kind(ModelKind.GROUP)
              .version(7L)
              .groupConfigJson("group-config")
              .build();
      when(access.groupMemberReferences(OWNER_ID, GROUP_ID)).thenReturn(references);
      modelsById.put(GROUP_ID, groupModel);
      ModelGroupConfigDTO config = new ModelGroupConfigDTO();
      List<ModelGroupMemberDTO> members = new ArrayList<>();
      for (GroupMemberReference reference : references) {
        ModelGroupMemberDTO member = new ModelGroupMemberDTO();
        member.setModelName(reference.modelName());
        member.setVariant(reference.variant());
        members.add(member);
      }
      config.setMembers(members);
      config.setFallbackStatusCodes(List.of(429, 503));
      config.setCooldownSeconds(31);
      when(groupCodec.decode(anyString(), any())).thenReturn(config);
      reload();
    }

    private EntryPath path() {
      return path(new BranchSettings(AGENT_ID, null));
    }

    private EntryPath path(BranchSettings settings) {
      return path(settings, true);
    }

    private EntryPath pathWithStartIdentity(boolean includeIdentity) {
      return path(new BranchSettings(AGENT_ID, null), includeIdentity);
    }

    private EntryPath path(BranchSettings settings, boolean includeIdentity) {
      TurnIdentity identity =
          includeIdentity
              ? new TurnIdentity(
                  id(99),
                  ACTOR_ID,
                  new UUID(0L, 999L),
                  new TurnIdentity.AgentRef(AGENT_ID, OWNER_ID, BuiltinExecution.DRIVER),
                  new TurnIdentity.Placement(ENVIRONMENT_ID, new UUID(0L, 998L), CWD),
                  List.of(),
                  id(1),
                  0)
              : null;
      return new EntryPath(
          List.of(
              new Entry(id(1), SESSION_ID, null, new RootPayload(settings), NOW),
              new Entry(
                  id(2),
                  SESSION_ID,
                  id(1),
                  new TurnStartPayload(TurnStartReason.INPUT, settings, THREAD_ID, null, identity),
                  NOW.plusSeconds(1))));
    }

    private EntryPath closedPath() {
      BranchSettings settings = new BranchSettings(AGENT_ID, null);
      return new EntryPath(
          List.of(new Entry(id(1), SESSION_ID, null, new RootPayload(settings), NOW)));
    }

    private EntryPath pathWithExistingHost(TurnStartReason reason) {
      BranchSettings settings = new BranchSettings(AGENT_ID, null);
      TurnIdentity identity =
          new TurnIdentity(
              id(99),
              ACTOR_ID,
              new UUID(0L, 999L),
              new TurnIdentity.AgentRef(AGENT_ID, OWNER_ID, BuiltinExecution.DRIVER),
              new TurnIdentity.Placement(ENVIRONMENT_ID, new UUID(0L, 998L), CWD),
              List.of(),
              id(1),
              0);
      return new EntryPath(
          List.of(
              new Entry(id(1), SESSION_ID, null, new RootPayload(settings), NOW),
              new Entry(
                  id(2),
                  SESSION_ID,
                  id(1),
                  new SystemPayload(
                      Map.of(
                          "1-role",
                          "[1-role] existing role",
                          "6-host-rules",
                          "[6-host-rules] existing rules"),
                      List.of(),
                      List.of(),
                      true),
                  NOW.plusSeconds(1)),
              new Entry(
                  id(3),
                  SESSION_ID,
                  id(2),
                  new TurnStartPayload(reason, settings, THREAD_ID, null, identity),
                  NOW.plusSeconds(2))));
    }

    private EntryPath pathWithUser(String text) {
      BranchSettings settings = new BranchSettings(AGENT_ID, null);
      TurnIdentity identity =
          new TurnIdentity(
              id(99),
              ACTOR_ID,
              new UUID(0L, 999L),
              new TurnIdentity.AgentRef(AGENT_ID, OWNER_ID, BuiltinExecution.DRIVER),
              new TurnIdentity.Placement(ENVIRONMENT_ID, new UUID(0L, 998L), CWD),
              List.of(),
              id(1),
              0);
      return new EntryPath(
          List.of(
              new Entry(id(1), SESSION_ID, null, new RootPayload(settings), NOW),
              new Entry(
                  id(2),
                  SESSION_ID,
                  id(1),
                  new TurnStartPayload(TurnStartReason.INPUT, settings, THREAD_ID, null, identity),
                  NOW.plusSeconds(1)),
              user(id(3), id(2), text)));
    }

    private EntryPath pathWithSystemBaseline(String role) {
      BranchSettings settings = new BranchSettings(AGENT_ID, null);
      TurnIdentity identity =
          new TurnIdentity(
              id(99),
              ACTOR_ID,
              new UUID(0L, 999L),
              new TurnIdentity.AgentRef(AGENT_ID, OWNER_ID, BuiltinExecution.DRIVER),
              null,
              List.of(),
              id(1),
              0);
      return new EntryPath(
          List.of(
              new Entry(id(1), SESSION_ID, null, new RootPayload(settings), NOW),
              new Entry(
                  id(2),
                  SESSION_ID,
                  id(1),
                  new SystemPayload(Map.of("1-role", role), List.of(), List.of(), true),
                  NOW.plusSeconds(1)),
              new Entry(
                  id(3),
                  SESSION_ID,
                  id(2),
                  new TurnStartPayload(TurnStartReason.INPUT, settings, THREAD_ID, null, identity),
                  NOW.plusSeconds(2))));
    }

    private String preparationJson() {
      if (collaboration == null) {
        return null;
      }
      return preparation(
          collaboration, hostContext.isEmpty() ? HostAgentContext.EMPTY : hostContext.getFirst());
    }

    private ModelRequestSpec resolved(EntryPath path) {
      return resolved(path, null, preparationJson());
    }

    private ModelRequestSpec resolved(
        EntryPath path, CompactionPreparation compaction, String preparation) {
      TurnResolver.Result result =
          resolver.resolve(THREAD_ID, SESSION_ID, path, compaction, preparation);
      return assertInstanceOf(TurnResolver.Resolved.class, result, result::toString).spec();
    }

    private TurnResolver.Rejected rejected(EntryPath path) {
      return rejected(path, preparationJson());
    }

    private TurnResolver.Rejected rejected(EntryPath path, CompactionPreparation compaction) {
      return rejected(path, compaction, preparationJson());
    }

    private TurnResolver.Rejected rejected(EntryPath path, String preparation) {
      return rejected(path, null, preparation);
    }

    private TurnResolver.Rejected rejected(
        EntryPath path, CompactionPreparation compaction, String preparation) {
      TurnResolver.Result result =
          resolver.resolve(THREAD_ID, SESSION_ID, path, compaction, preparation);
      return assertInstanceOf(TurnResolver.Rejected.class, result, result::toString);
    }

    private List<String> estimatedSystemMessages() {
      return estimatedSystemMessages;
    }
  }
}
