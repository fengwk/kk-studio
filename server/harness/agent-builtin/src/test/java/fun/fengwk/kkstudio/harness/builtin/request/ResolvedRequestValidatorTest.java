package fun.fengwk.kkstudio.harness.builtin.request;

import static fun.fengwk.kkstudio.harness.builtin.ModelRequestSpecTestSupport.spec;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.id;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionStart;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionTrigger;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ModelSelection;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.CompactionStartPayload;
import fun.fengwk.kkstudio.harness.api.history.CustomMessagePayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.EntryPayload;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.SubagentBinding;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.api.tool.ToolBinding;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinExecution;
import fun.fengwk.kkstudio.harness.builtin.port.TurnResolver;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelRequestSpec;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.model.ModelDescriptor;
import fun.fengwk.kkstudio.harness.model.ModelInputModality;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.ModelVariant;
import fun.fengwk.kkstudio.harness.model.cache.PromptCacheRetention;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.harness.runtime.compaction.CompactionBranchPrompts;
import fun.fengwk.kkstudio.harness.tool.AgentToolDefinition;
import fun.fengwk.kkstudio.harness.tool.EnvironmentSupport;
import fun.fengwk.kkstudio.harness.tool.ToolDescriptor;
import fun.fengwk.kkstudio.harness.tool.ToolSideEffect;
import fun.fengwk.kkstudio.harness.tool.ToolVisibility;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 直接校验 Resolver 结果与 candidate path 的机械契约，覆盖正常 turn 和环境边界。 */
class ResolvedRequestValidatorTest {
  private static final Long OWNER_ID = id(107);
  private static final Long MODEL_ID = id(102);
  private static final BranchSettings SETTINGS =
      new BranchSettings(id(101), BuiltinExecution.of(MODEL_ID, "v1"));
  private static final ModelSelection ORIGINAL = ModelSelection.model(MODEL_ID, "v1");
  private static final ModelSelection FROZEN = ModelSelection.model(id(103), "large");
  private static final EnvironmentId ENV_BINDING = EnvironmentId.parse("1101");
  private static final EnvironmentId OTHER_ENVIRONMENT_ID = EnvironmentId.parse("1102");
  private static final Long SESSION_ID = id(1);
  private static final Long THREAD_ID = id(2);
  private static final Long ROOT_ENTRY_ID = id(3);
  private static final Long TURN_START_ENTRY_ID = id(4);
  private static final Long CUT_ENTRY_ID = id(5);
  private static final Instant NOW = Instant.parse("2026-07-01T00:00:00Z");
  private static final ThreadState THREAD =
      new ThreadState(
          THREAD_ID,
          SESSION_ID,
          null,
          ROOT_ENTRY_ID,
          "0".repeat(64),
          "Root",
          THREAD_ID,
          null,
          ThreadKind.USER,
          null,
          ThreadExecutionControl.RUNNABLE,
          0L,
          1L,
          0L,
          NOW,
          NOW);

  private static final ThreadState CHILD =
      new ThreadState(
          id(20),
          SESSION_ID,
          THREAD_ID,
          id(7),
          null,
          "Summary",
          THREAD_ID,
          null,
          ThreadKind.COMPACTION,
          1024,
          ThreadExecutionControl.RUNNABLE,
          0L,
          1L,
          0L,
          NOW,
          NOW);

  @Test
  void rejectsNullValidationInputsBeforeReadingCandidateFacts() {
    // 参数缺失必须在读取 path/resolved 字段前失败，保持边界契约清晰。
    assertThrows(NullPointerException.class, () -> validate(null, resolved(normalSpec(SETTINGS))));
    assertThrows(NullPointerException.class, () -> validate(normalPath(SETTINGS), null));
  }

  @Test
  void acceptsValidNormalRequestWithMatchingToolRoutes() {
    ModelRequestSpec spec = normalSpec(SETTINGS, List.of(environmentTool(ENV_BINDING)), List.of());

    // 正常 turn 允许匹配 candidate environment 的 tool binding。
    assertDoesNotThrow(() -> validate(normalPath(SETTINGS), resolved(spec)));
  }

  @Test
  void validatesResolvedModelMatchesBranchExecutionOverride() {
    assertDoesNotThrow(
        () ->
            validate(
                normalPath(SETTINGS),
                new TurnResolver.Resolved(normalSpec(MODEL_ID, "v1", List.of(), List.of()))));
    assertThrows(
        IllegalStateException.class,
        () ->
            validate(
                normalPath(SETTINGS),
                new TurnResolver.Resolved(normalSpec(id(103), "v1", List.of(), List.of()))));
  }

  @Test
  void onlyAnExplicitVariantRestrictsTheResolvedVariant() {
    var request = resolved(normalSpec(MODEL_ID, "v2", List.of(), List.of()));
    var modelOnly = new BranchSettings(SETTINGS.agentId(), BuiltinExecution.of(MODEL_ID, null));
    assertDoesNotThrow(
        () -> validate(normalPath(new BranchSettings(SETTINGS.agentId(), null)), request));
    assertDoesNotThrow(() -> validate(normalPath(modelOnly), request));
    assertRejected(
        THREAD,
        normalPath(SETTINGS),
        request,
        "resolved request variant v2 does not match expected variant v1");
  }

  @Test
  void fallbackRequiresAnOwnedCompactionBranchTurn() {
    var request = fallback(ORIGINAL, FROZEN);
    String error = "compaction fallback requires an owned compaction branch turn";
    EntryPath foreign = branchInput(THREAD_ID, FROZEN);
    assertRejected(THREAD, foreign, request, error);
    assertRejected(CHILD, foreign, request, error);
    assertRejected(CHILD, normalPath(SETTINGS, CHILD.id()), request, error);
  }

  @Test
  void fallbackMustLinkTheBranchOverrideToTheFrozenRequest() {
    EntryPath path = branchInput(CHILD.id(), FROZEN);
    var wrongOriginal = ModelSelection.model(id(104), ORIGINAL.variant());
    assertRejected(
        CHILD,
        path,
        fallback(wrongOriginal, FROZEN),
        "resolved request model "
            + wrongOriginal.modelRef()
            + " does not match expected model "
            + MODEL_ID);
    String error = "compaction fallback does not match the resolved request";
    assertRejected(
        CHILD, path, fallback(ORIGINAL, ModelSelection.model(id(104), FROZEN.variant())), error);
    assertRejected(
        CHILD, path, fallback(ORIGINAL, ModelSelection.model(FROZEN.modelRef(), "other")), error);
  }

  @Test
  void fallbackRequiresAssistantModelButCanResolveAnUnspecifiedVariant() {
    var request = fallback(ORIGINAL, FROZEN);
    String error = "compaction fallback does not match the latest assistant model";
    assertRejected(CHILD, branchInput(CHILD.id(), null), request, error);
    assertRejected(
        CHILD,
        branchInput(CHILD.id(), ModelSelection.model(FROZEN.modelRef(), "other")),
        request,
        error);
    EntryPath path = branchInput(CHILD.id(), ModelSelection.model(FROZEN.modelRef(), null));
    assertDoesNotThrow(() -> ResolvedRequestValidator.validate(CHILD, path, request));
  }

  @Test
  void continuationChecksTheLatestAssistantInsteadOfTheInheritedParentReply() {
    var request = fallback(ORIGINAL, FROZEN);
    var other = ModelSelection.model(id(104), FROZEN.variant());
    EntryPath stale = continuation(FROZEN, other);
    assertRejected(
        CHILD, stale, request, "compaction fallback does not match the latest assistant model");
    EntryPath current = continuation(other, FROZEN);
    assertDoesNotThrow(() -> ResolvedRequestValidator.validate(CHILD, current, request));
  }

  @Test
  void rejectsNormalTurnThatCarriesCompactionMetadata() {
    CompactionStart start = CompactionStart.pending(CompactionTrigger.THRESHOLD, CUT_ENTRY_ID);
    EntryPath path = compactionPath(SETTINGS, start);

    // normal 校验不得借 candidate path 末尾的 COMPACTION_START 携带压缩元数据。
    IllegalStateException error =
        assertThrows(
            IllegalStateException.class, () -> validate(path, resolved(normalSpec(SETTINGS))));
    assertEquals("a normal turn candidate must contain an open TURN_START", error.getMessage());
  }

  @Test
  void acceptsAnyEnvironmentIdBecauseBranchSettingsCarryNoDirectory() {
    // branch settings 只冻结 agent/model/environmentName，不携带路由身份；Environment 每轮按 name 解析，
    // 因此候选 Spec 中任意 environmentId 的 tool 都不与 branch 构成 Resolved 契约冲突。
    assertDoesNotThrow(
        () ->
            validate(
                normalPath(SETTINGS),
                resolved(
                    normalSpec(
                        SETTINGS, List.of(environmentTool(OTHER_ENVIRONMENT_ID)), List.of()))));
  }

  private static void validate(EntryPath path, TurnResolver.Resolved resolved) {
    ResolvedRequestValidator.validate(THREAD, path, resolved);
  }

  private static TurnResolver.Resolved resolved(ModelRequestSpec spec) {
    return new TurnResolver.Resolved(spec);
  }

  private static void assertRejected(
      ThreadState thread, EntryPath path, TurnResolver.Resolved request, String message) {
    var error =
        assertThrows(
            IllegalStateException.class,
            () -> ResolvedRequestValidator.validate(thread, path, request));
    assertEquals(message, error.getMessage());
  }

  private static TurnResolver.Resolved fallback(ModelSelection original, ModelSelection selected) {
    return new TurnResolver.Resolved(
        normalSpec(FROZEN.modelRef(), FROZEN.variant(), List.of(), List.of()),
        new TurnResolver.CompactionFallback(original, selected));
  }

  private static EntryPath branchInput(Long owner, ModelSelection previous) {
    var entries =
        new ArrayList<>(normalPath(new BranchSettings(SETTINGS.agentId(), null)).entries());
    append(entries, 5, new MessagePayload(AgentMessage.user("task"), null, null));
    append(entries, 6, assistant(previous, GenerationStopReason.COMPLETE));
    append(
        entries, 7, new TurnEndPayload(TURN_START_ENTRY_ID, TurnEndOutcome.COMPLETED, false, null));
    append(entries, 8, turnStart(TurnStartReason.COMPACTION_BRANCH_INPUT, SETTINGS, owner));
    String instruction = CompactionBranchPrompts.instruction(CHILD.maxOutputTokens());
    append(entries, 9, new CustomMessagePayload(AgentMessage.user(instruction)));
    return new EntryPath(entries);
  }

  private static EntryPath continuation(ModelSelection inherited, ModelSelection latest) {
    var entries = new ArrayList<>(branchInput(CHILD.id(), inherited).entries());
    append(entries, 11, assistant(latest, GenerationStopReason.CONTINUE));
    append(entries, 12, new TurnEndPayload(id(8), TurnEndOutcome.COMPLETED, true, null));
    append(
        entries,
        13,
        turnStart(TurnStartReason.COMPACTION_BRANCH_CONTINUATION, SETTINGS, CHILD.id()));
    return new EntryPath(entries);
  }

  private static void append(List<Entry> entries, long number, EntryPayload payload) {
    entries.add(new Entry(id(number), SESSION_ID, entries.getLast().id(), payload, NOW));
  }

  private static MessagePayload assistant(ModelSelection model, GenerationStopReason reason) {
    return new MessagePayload(
        new AgentMessage(AgentMessageRole.ASSISTANT, List.of(new TextMessageContent("reply"))),
        new AssistantMessageMetadata(
            reason, new ModelUsage(1L, 2L, 0L, 0L, Map.of(), 0L, 3L), null, model, NOW, null),
        null);
  }

  private static TurnStartPayload turnStart(
      TurnStartReason reason, BranchSettings settings, Long owner) {
    TurnIdentity identity =
        new TurnIdentity(
            id(10),
            OWNER_ID,
            id(999),
            new TurnIdentity.AgentRef(settings.agentId(), OWNER_ID, "builtin"),
            null,
            List.of(),
            0);
    return TurnStartPayload.execution(reason, settings, owner, identity);
  }

  private static EntryPath normalPath(BranchSettings settings) {
    return normalPath(settings, THREAD_ID);
  }

  private static EntryPath normalPath(BranchSettings settings, Long owner) {
    return new EntryPath(
        List.of(
            new Entry(ROOT_ENTRY_ID, SESSION_ID, null, new RootPayload(settings), NOW),
            new Entry(
                TURN_START_ENTRY_ID,
                SESSION_ID,
                ROOT_ENTRY_ID,
                turnStart(TurnStartReason.INPUT, settings, owner),
                NOW)));
  }

  private static EntryPath compactionPath(BranchSettings settings, CompactionStart compaction) {
    return new EntryPath(
        List.of(
            new Entry(ROOT_ENTRY_ID, SESSION_ID, null, new RootPayload(settings), NOW),
            new Entry(
                TURN_START_ENTRY_ID,
                SESSION_ID,
                ROOT_ENTRY_ID,
                new CompactionStartPayload(compaction, settings, THREAD_ID, null),
                NOW)));
  }

  private static ModelRequestSpec normalSpec(BranchSettings settings) {
    return normalSpec(settings, List.of(), List.of());
  }

  private static ModelRequestSpec normalSpec(
      BranchSettings settings, List<ToolBinding> tools, List<SubagentBinding> subagents) {
    BuiltinExecution.Selection selection = BuiltinExecution.parse(settings.execution());
    return normalSpec(selection.modelId(), selection.variant(), tools, subagents);
  }

  private static ModelRequestSpec normalSpec(
      Long modelRef, String variant, List<ToolBinding> tools, List<SubagentBinding> subagents) {
    return spec(
        ProviderType.OPENAI,
        new ModelDescriptor(
            id(301),
            modelRef,
            modelRef.toString(),
            Set.of(ModelInputModality.TEXT),
            true,
            true,
            false,
            false),
        new ModelVariant(variant, null, PromptCacheRetention.NONE, null),
        1024,
        "Test system instruction.",
        tools,
        subagents);
  }

  private static ToolBinding environmentTool(EnvironmentId environment) {
    return new ToolBinding(
        toolDefinition("test.fs"),
        EnvironmentSupport.REQUIRED,
        environment,
        "dev",
        (environment) == null ? null : "/workspace");
  }

  private static AgentToolDefinition toolDefinition(String id) {
    return new AgentToolDefinition(
        new ToolDescriptor(
            id.substring(id.indexOf('.') + 1),
            "test tool",
            "test",
            new InputSchema("arguments", Map.of(), Set.of(), false),
            ToolSideEffect.READ_ONLY,
            Duration.ofSeconds(30)),
        ToolVisibility.SELECTABLE);
  }
}
