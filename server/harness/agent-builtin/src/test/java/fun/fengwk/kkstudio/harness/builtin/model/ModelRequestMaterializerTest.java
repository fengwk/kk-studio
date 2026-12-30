package fun.fengwk.kkstudio.harness.builtin.model;

import static fun.fengwk.kkstudio.harness.builtin.ModelRequestSpecTestSupport.spec;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.id;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.key;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.common.schema.SchemaJsonCodec;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionStart;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionTrigger;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.entry.ModelSelection;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.AssistantAbortedPayload;
import fun.fengwk.kkstudio.harness.api.history.AssistantError;
import fun.fengwk.kkstudio.harness.api.history.AssistantErrorPayload;
import fun.fengwk.kkstudio.harness.api.history.CompactionEndPayload;
import fun.fengwk.kkstudio.harness.api.history.CompactionPayload;
import fun.fengwk.kkstudio.harness.api.history.CompactionStartPayload;
import fun.fengwk.kkstudio.harness.api.history.CustomMessagePayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.EntryPayload;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.NotificationKind;
import fun.fengwk.kkstudio.harness.api.history.NotificationPayload;
import fun.fengwk.kkstudio.harness.api.history.NotificationText;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.SettingsPayload;
import fun.fengwk.kkstudio.harness.api.history.SystemHostedTool;
import fun.fengwk.kkstudio.harness.api.history.SystemPayload;
import fun.fengwk.kkstudio.harness.api.history.ToolResultMetadata;
import fun.fengwk.kkstudio.harness.api.history.ToolResultStatus;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.job.JobKind;
import fun.fengwk.kkstudio.harness.api.job.JobReceipt;
import fun.fengwk.kkstudio.harness.api.job.JobSource;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.api.session.NativeAssistantBlockContent;
import fun.fengwk.kkstudio.harness.api.session.NativeStepMetadata;
import fun.fengwk.kkstudio.harness.api.session.SystemReminder;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ThinkingMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolCallMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolResultMessageContent;
import fun.fengwk.kkstudio.harness.api.tool.ToolBinding;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinExecution;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelGroupExecution;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelGroupMemberExecution;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelRequestSpec;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelRequestSpecJsonCodec;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.model.ModelDescriptor;
import fun.fengwk.kkstudio.harness.model.ModelInputModality;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.ModelVariant;
import fun.fengwk.kkstudio.harness.model.cache.PromptCacheRetention;
import fun.fengwk.kkstudio.harness.model.cache.ProviderCacheControl;
import fun.fengwk.kkstudio.harness.model.cache.ProviderCacheControl.PrefixReuse;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.model.provider.ModelCallTimeoutPolicy;
import fun.fengwk.kkstudio.harness.model.provider.ProviderBlockData;
import fun.fengwk.kkstudio.harness.model.provider.ProviderDescriptor;
import fun.fengwk.kkstudio.harness.model.provider.ProviderMessage;
import fun.fengwk.kkstudio.harness.model.provider.ProviderMessageRole;
import fun.fengwk.kkstudio.harness.model.provider.ProviderReplayAffinity;
import fun.fengwk.kkstudio.harness.model.provider.ProviderReplayFormat;
import fun.fengwk.kkstudio.harness.model.provider.ProviderRequest;
import fun.fengwk.kkstudio.harness.model.provider.ProviderSystemToolAdditionBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderTextBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderThinkingBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolCallBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolDefinition;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolResultBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.harness.model.provider.impl.ScriptedProvider;
import fun.fengwk.kkstudio.harness.runtime.compaction.CompactionBranchPrompts;
import fun.fengwk.kkstudio.harness.runtime.compaction.CompactionPrompts;
import fun.fengwk.kkstudio.harness.runtime.compaction.TokenEstimator;
import fun.fengwk.kkstudio.harness.tool.AgentToolDefinition;
import fun.fengwk.kkstudio.harness.tool.EnvironmentSupport;
import fun.fengwk.kkstudio.harness.tool.ToolDescriptor;
import fun.fengwk.kkstudio.harness.tool.ToolSideEffect;
import fun.fengwk.kkstudio.harness.tool.ToolVisibility;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;

/** ModelRequestMaterializer 纯投影：相同 spec+path 可确定重放，编码体积与普通历史长度无关，压缩只使用 Entry IDs。 */
class ModelRequestMaterializerTest {
  private static final Long OWNER = id(1L);
  private static final Long ACTOR_ID = id(4L);
  private static final Long ENVIRONMENT_ID = id(9L);
  private static final Instant T0 = Instant.parse("2026-08-01T00:00:00Z");
  private static final BranchSettings SETTINGS =
      new BranchSettings(id(101), BuiltinExecution.of(id(102), "v1"));
  private static final ModelRequestMaterializer MATERIALIZER = new ModelRequestMaterializer();
  private static final ModelRequestSpecJsonCodec CODEC = new ModelRequestSpecJsonCodec();

  @Test
  void localCloudLocalBaselinesDoNotLeakIntoCloudRequests() {
    var local = new BranchSettings(id(105), new ExecutionSelection("local", "{}"));
    List<Entry> entries = new ArrayList<>();
    entries.add(entry(1, 0, new RootPayload(local)));
    entries.add(
        entry(
            2,
            1,
            new SystemPayload(
                Map.of("platform", "PRIVATE_LOCAL_PLATFORM", "4-skills", "PRIVATE_LOCAL_SKILLS"),
                List.of(),
                List.of(),
                true)));
    entries.add(entry(3, 2, start(TurnStartReason.INPUT, local, OWNER, null)));
    entries.add(entry(4, 3, user("local question")));
    entries.add(entry(5, 4, assistant("local answer")));
    entries.add(entry(6, 5, new TurnEndPayload(id(3), TurnEndOutcome.COMPLETED, false, null)));
    entries.add(
        entry(8, 6, new SystemPayload(Map.of("agent", "CLOUD_ROLE"), List.of(), List.of(), true)));
    entries.add(entry(9, 8, resolvedStart(TurnStartReason.INPUT, null)));
    entries.add(entry(10, 9, user("cloud question")));
    var cloudPath = new EntryPath(entries);
    assertTrue(cloudPath.systemContext("local").isEmpty());
    var request =
        MATERIALIZER.materialize(
            cloudPath,
            spec(
                ProviderType.OPENAI,
                descriptor(),
                variant(),
                1024,
                "CLOUD_ROLE",
                List.of(),
                List.of()));
    assertEquals("CLOUD_ROLE", request.systemInstruction());
    String snapshot = request.systemInstruction() + request.messages();
    assertFalse(snapshot.contains("PRIVATE_LOCAL_PLATFORM"));
    assertFalse(snapshot.contains("PRIVATE_LOCAL_SKILLS"));
    assertTrue(snapshot.contains("local answer"));
    entries.add(entry(11, 10, assistant("cloud answer")));
    entries.add(entry(12, 11, new TurnEndPayload(id(9), TurnEndOutcome.COMPLETED, false, null)));
    entries.add(
        entry(
            13,
            12,
            new SystemPayload(
                Map.of("platform", "NEW_LOCAL_PLATFORM"), List.of(), List.of(), true)));
    entries.add(entry(14, 13, start(TurnStartReason.INPUT, local, OWNER, null)));
    var localPath = new EntryPath(entries);
    assertTrue(localPath.systemContext("builtin").isEmpty());
    assertEquals(
        Map.of("platform", "NEW_LOCAL_PLATFORM"),
        localPath.systemContext("local").orElseThrow().sections());
  }

  /** 成员切换使用各自冻结的留存档位及实际 Session 身份，之后变更配置来源不影响快照。 */
  @Test
  void groupSwitchMaterializesCacheFromFrozenMemberAndSession() {
    ModelVariant none = new ModelVariant("v1", null, PromptCacheRetention.NONE, null);
    ModelVariant shortCache = new ModelVariant("v2", null, PromptCacheRetention.SHORT, null);
    List<ModelGroupMemberExecution> members = new ArrayList<>();
    members.add(new ModelGroupMemberExecution(ProviderType.OPENAI, descriptor(), none));
    members.add(new ModelGroupMemberExecution(ProviderType.OPENAI, descriptor(), shortCache));
    ModelGroupExecution group = new ModelGroupExecution(id(201), 1L, members, Set.of(429), 30);
    ModelRequestSpec spec =
        spec(ProviderType.OPENAI, descriptor(), none, 1024, "system", List.of(), List.of(), group);
    EntryPath path = new EntryPath(List.of(entry(1, 0, new RootPayload(SETTINGS))));

    ProviderRequest first = MATERIALIZER.materialize(path, spec.forMember(0));
    members.set(1, new ModelGroupMemberExecution(ProviderType.OPENAI, descriptor(), none));
    ProviderRequest second = MATERIALIZER.materialize(path, spec.forMember(1));
    assertEquals(ProviderCacheControl.none(), first.cacheControl());
    assertEquals(
        ProviderCacheControl.session(PromptCacheRetention.SHORT, id(100L)), second.cacheControl());
    assertEquals(shortCache, second.variant());
    assertEquals(first, MATERIALIZER.materialize(path, spec.forMember(0)));
  }

  @Test
  void collapsesSystemChangesIntoCurrentNamedSections() {
    Entry root = entry(1, 0, new RootPayload(SETTINGS));
    Entry baseline =
        entry(
            2,
            1,
            new SystemPayload(
                Map.of("agent", "[agent]\nold", "harness", "[harness]\nremoved"),
                List.of(),
                List.of(),
                true));
    Entry change =
        entry(
            3,
            2,
            new SystemPayload(
                Map.of("agent", "[agent]\nnew"),
                List.of("harness"),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                false));

    ProviderRequest request =
        MATERIALIZER.materialize(
            new EntryPath(
                List.of(
                    root,
                    baseline,
                    entry(4, 2, resolvedStart(TurnStartReason.INPUT, null)),
                    entry(7, 4, user("previous question")),
                    entry(6, 7, assistant("previous")),
                    entry(5, 6, new TurnEndPayload(id(4), TurnEndOutcome.COMPLETED, false, null)),
                    entry(3, 5, change.payload()),
                    entry(8, 3, resolvedStart(TurnStartReason.INPUT, null)))),
            spec(
                ProviderType.OPENAI,
                descriptor(),
                variant(),
                1024,
                "Test system instruction.",
                List.of(),
                List.of()));

    assertEquals("[agent]\nnew", request.systemInstruction());
    assertTrue(request.tools().isEmpty());
    assertEquals(2, request.messages().size());
  }

  @Test
  void geminiSendsLatestCompleteSystemInstructionAcrossContinuationAndLaterInput() {
    ModelRequestSpec spec =
        spec(
            ProviderType.GOOGLE,
            new ModelDescriptor(
                id(303),
                id(102),
                "gemini-2.5-flash",
                Set.of(ModelInputModality.TEXT),
                false,
                true,
                false,
                false),
            variant(),
            1024,
            "Frozen fallback",
            List.of(),
            List.of());
    ProviderDescriptor provider =
        new ProviderDescriptor(
            "gemini", ProviderType.GOOGLE, "http://127.0.0.1", ModelCallTimeoutPolicy.DEFAULT);
    // Gemini replays a turn that paused on Anthropic; Gemini itself does not emit CONTINUE.
    Long anthropicModel = id(103);
    var anthropicSettings =
        new BranchSettings(SETTINGS.agentId(), BuiltinExecution.of(anthropicModel, "v1"));
    List<Entry> entries = new ArrayList<>();
    appendHistory(entries, new RootPayload(anthropicSettings));
    appendHistory(
        entries,
        new SystemPayload(
            Map.of("agent", "Original role", "harness", "Stable rules", "workspace", "Old path"),
            List.of(),
            List.of(),
            true));
    appendHistory(entries, start(TurnStartReason.INPUT, anthropicSettings, OWNER, null));
    Long input = entries.getLast().id();
    appendHistory(entries, user("Inspect the project"));
    appendHistory(
        entries,
        new MessagePayload(
            assistant("Checking").message(),
            new AssistantMessageMetadata(
                GenerationStopReason.CONTINUE,
                new ModelUsage(1L, 2L, 0L, 0L, Map.of(), 0L, 3L),
                null,
                ModelSelection.model(anthropicModel, "v1"),
                T0,
                null),
            null));
    appendHistory(entries, new TurnEndPayload(input, TurnEndOutcome.COMPLETED, true, null));
    appendHistory(entries, new SettingsPayload(SETTINGS, OWNER));
    appendHistory(
        entries, new SystemPayload(Map.of("agent", "Updated role"), List.of(), List.of(), false));
    appendHistory(entries, resolvedStart(TurnStartReason.CONTINUATION, null));
    Long continuation = entries.getLast().id();

    var json = HarnessJson.STRICT_DECIMAL;
    JsonNode continuationWire =
        json.readTree(
            ScriptedProvider.requestBody(
                provider, MATERIALIZER.materialize(new EntryPath(entries), spec)));
    assertEquals(
        json.readTree(
            """
        {"parts":[{"text":"Updated role\\n\\nStable rules\\n\\nOld path"}]}
        """),
        continuationWire.path("systemInstruction"));
    assertEquals(
        json.readTree(
            """
        [{"role":"user","parts":[{"text":"Inspect the project"}]},
         {"role":"model","parts":[{"text":"Checking"}]}]
        """),
        continuationWire.path("contents"));

    appendHistory(entries, assistant("Inspection complete"));
    appendHistory(entries, new TurnEndPayload(continuation, TurnEndOutcome.COMPLETED, false, null));
    appendHistory(
        entries,
        new SystemPayload(
            Map.of("agent", "Final role"),
            List.of("workspace"),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            false));
    appendHistory(entries, resolvedStart(TurnStartReason.INPUT, null));
    appendHistory(entries, user("Summarize the result"));

    JsonNode replayWire =
        json.readTree(
            ScriptedProvider.requestBody(
                provider, MATERIALIZER.materialize(new EntryPath(entries), spec)));
    assertEquals(
        json.readTree("""
        {"parts":[{"text":"Final role\\n\\nStable rules"}]}
        """),
        replayWire.path("systemInstruction"));
    assertEquals(
        json.readTree(
            """
        [{"role":"user","parts":[{"text":"Inspect the project"}]},
         {"role":"model","parts":[{"text":"Checking"},{"text":"Inspection complete"}]},
         {"role":"user","parts":[{"text":"Summarize the result"}]}]
        """),
        replayWire.path("contents"));
  }

  /** Repeated stored SYSTEM deltas must leave the real wire prefix and prior messages intact. */
  @Test
  void repeatedSystemHistoryKeepsAnthropicWirePrefixStable() {
    LinkedHashMap<String, String> sections = new LinkedHashMap<>();
    sections.put("agent", "Agent");
    sections.put("harness", "Harness");
    sections.put("paths", "Paths");
    sections.put("environment", "Environment");
    ModelRequestSpec spec =
        spec(
            ProviderType.ANTHROPIC,
            new ModelDescriptor(
                id(302),
                id(102),
                "model",
                Set.of(ModelInputModality.TEXT),
                true,
                true,
                false,
                false),
            new ModelVariant("v1", null, PromptCacheRetention.SHORT, null),
            1024,
            List.of(bashBinding()),
            List.of(),
            null,
            sections);
    ProviderDescriptor provider =
        new ProviderDescriptor(
            "anthropic",
            ProviderType.ANTHROPIC,
            "http://127.0.0.1",
            ModelCallTimeoutPolicy.DEFAULT);
    List<Entry> entries = new ArrayList<>();
    entries.add(entry(1, 0, new RootPayload(SETTINGS)));
    entries.add(
        entry(
            2,
            1,
            new SystemPayload(sections, List.of(definitionOf(bashBinding())), List.of(), true)));
    JsonNode previous = null;
    for (int turn = 0; turn < 4; turn++) {
      if (turn > 0) {
        appendHistory(entries, new SystemPayload(sections.reversed(), List.of(), List.of(), false));
      }
      long start = entries.size() + 1L;
      appendHistory(entries, start(TurnStartReason.INPUT, SETTINGS, OWNER, null));
      appendHistory(entries, user("Question " + turn));
      ProviderRequest request = MATERIALIZER.materialize(new EntryPath(entries), spec);
      JsonNode wire =
          HarnessJson.STRICT_DECIMAL.readTree(ScriptedProvider.requestBody(provider, request));
      assertEquals("Agent\n\nEnvironment\n\nHarness\n\nPaths", request.systemInstruction());
      assertEquals(2 * turn + 1, wire.path("messages").size());
      assertTrue(wire.path("system").get(0).has("cache_control"));
      assertTrue(wire.path("tools").get(0).has("cache_control"));
      // Dynamic conversation endpoints move; compare durable message content, not these markers.
      for (JsonNode message : wire.path("messages")) {
        for (JsonNode block : message.path("content")) {
          ((ObjectNode) block).remove("cache_control");
        }
      }
      if (previous != null) {
        assertEquals(previous.path("system").toString(), wire.path("system").toString());
        assertEquals(previous.path("tools").toString(), wire.path("tools").toString());
        for (int i = 0; i < previous.path("messages").size(); i++) {
          assertEquals(
              previous.path("messages").get(i).toString(), wire.path("messages").get(i).toString());
        }
      }
      previous = wire;
      appendHistory(entries, assistant("Answer " + turn));
      appendHistory(entries, new TurnEndPayload(id(start), TurnEndOutcome.COMPLETED, false, null));
    }
  }

  @Test
  void projectsBaselineToolsAndInlineChangesForCapableAnthropicModel() {
    Entry root = entry(1, 0, new RootPayload(SETTINGS));
    Entry baseline =
        entry(
            2,
            1,
            new SystemPayload(
                Map.of("agent", "[agent]\nold"),
                List.of(),
                List.of(),
                List.of(),
                List.of(
                    new SystemHostedTool(
                        "web_search",
                        "{\"type\":\"web_search_20250305\",\"name\":\"web_search\"}")),
                List.of(),
                true));
    Entry change =
        entry(
            3,
            2,
            new SystemPayload(
                Map.of("agent", "[agent]\nnew"),
                List.of(),
                List.of(definitionOf(bashBinding())),
                List.of("obsolete"),
                List.of(
                    new SystemHostedTool(
                        "code_execution",
                        "{\"type\":\"code_execution_20250522\",\"name\":\"code_execution\"}")),
                List.of("web_search"),
                false));
    ModelVariant variant = variant();
    ModelRequestSpec spec =
        spec(
            ProviderType.ANTHROPIC,
            new ModelDescriptor(
                id(302),
                id(102),
                "model",
                Set.of(ModelInputModality.TEXT),
                true,
                true,
                true,
                false),
            variant,
            1024,
            List.of(bashBinding()),
            List.of(),
            null,
            Map.of("agent", "[agent]\nnew"));

    ProviderRequest request =
        MATERIALIZER.materialize(
            new EntryPath(
                List.of(
                    root,
                    baseline,
                    entry(4, 2, resolvedStart(TurnStartReason.INPUT, null)),
                    entry(7, 4, user("previous question")),
                    entry(6, 7, assistant("previous")),
                    entry(5, 6, new TurnEndPayload(id(4), TurnEndOutcome.COMPLETED, false, null)),
                    entry(3, 5, change.payload()),
                    entry(8, 3, resolvedStart(TurnStartReason.INPUT, null)))),
            spec);

    assertEquals("[agent]\nold", request.systemInstruction());
    assertEquals(1, request.tools().size());
    assertEquals("bash", request.tools().getFirst().name());
    assertFalse(request.baselineHasClientTools());
    assertEquals(
        "code_execution_20250522",
        request
            .variant()
            .protocolOptions()
            .copyOptions()
            .path("tools")
            .get(0)
            .path("type")
            .asString());
    assertEquals(3, request.messages().size());
    ProviderMessage system = request.messages().getLast();
    assertEquals(ProviderMessageRole.SYSTEM, system.role());
    assertEquals(1, system.contents().size());
    assertEquals(
        "This section replaces the earlier [agent] section.\n\n[agent]\nnew",
        ((ProviderTextBlock) system.contents().getFirst()).text());
  }

  /** 首个客户端工具变更在基线含工具时作为 system 消息增量编码，顶层只保留基线工具。 */
  @Test
  void keepsBaselineClientToolsAndAppendsFirstToolChangeInlineForAnthropic() {
    Entry root = entry(1, 0, new RootPayload(SETTINGS));
    ToolBinding baselineTool = bashBinding();
    ToolBinding addedTool = toolBinding("search");
    Entry baseline =
        entry(
            2,
            1,
            new SystemPayload(
                Map.of("agent", "[agent] baseline"),
                List.of(),
                List.of(definitionOf(baselineTool)),
                List.of(),
                List.of(),
                List.of(),
                true));
    Entry change =
        entry(
            3,
            2,
            new SystemPayload(
                Map.of(),
                List.of(),
                List.of(definitionOf(addedTool)),
                List.of(),
                List.of(),
                List.of(),
                false));
    ModelVariant variant = variant();
    ModelRequestSpec spec =
        spec(
            ProviderType.ANTHROPIC,
            new ModelDescriptor(
                id(302),
                id(102),
                "model",
                Set.of(ModelInputModality.TEXT),
                true,
                true,
                true,
                false),
            variant,
            1024,
            List.of(baselineTool, addedTool),
            List.of(),
            null,
            Map.of("agent", "[agent] current"));

    ProviderRequest request =
        MATERIALIZER.materialize(
            new EntryPath(
                List.of(
                    root,
                    baseline,
                    entry(4, 2, resolvedStart(TurnStartReason.INPUT, null)),
                    entry(7, 4, user("previous question")),
                    entry(6, 7, assistant("previous")),
                    entry(5, 6, new TurnEndPayload(id(4), TurnEndOutcome.COMPLETED, false, null)),
                    entry(3, 5, change.payload()),
                    entry(8, 3, resolvedStart(TurnStartReason.INPUT, null)))),
            spec);

    assertTrue(request.baselineHasClientTools());
    assertEquals("[agent] baseline", request.systemInstruction());
    assertEquals(List.of("bash"), request.tools().stream().map(tool -> tool.name()).toList());
    assertEquals(3, request.messages().size());
    ProviderMessage system = request.messages().getLast();
    assertEquals(ProviderMessageRole.SYSTEM, system.role());
    assertEquals(1, system.contents().size());
    assertEquals(
        "search", ((ProviderSystemToolAdditionBlock) system.contents().getFirst()).tool().name());
  }

  /** 历史已保存其实际 effort；外模型回复不参与当前模型的 effort 序列。 */
  @Test
  void replaysStoredAssistantEffortWithoutVariantLookup() {
    ModelRequestSpec base = liveSpec(bashBinding());
    ModelVariant current = new ModelVariant("v1", "max", PromptCacheRetention.NONE, null);
    ModelRequestSpec spec =
        spec(
            base.providerType(),
            base.model(),
            current,
            base.outputTokens(),
            base.systemInstruction(),
            base.toolBindings(),
            base.subagentBindings());
    List<Entry> entries = new ArrayList<>();
    entries.add(entry(1, 0, new RootPayload(SETTINGS)));
    List<MessagePayload> replies =
        List.of(
            assistantWithModelAndEffort(id(102), "old", "high"),
            assistantWithModelAndEffort(id(103), "old", "high"),
            assistantWithModelAndEffort(id(102), "missing", "high"),
            assistantWithModel(id(102), "unset"),
            assistant("unknown"));
    long previous = 1;
    for (int i = 0; i < replies.size(); i++) {
      long start = 2 + 4L * i;
      entries.add(entry(start, previous, resolvedStart(TurnStartReason.INPUT, null)));
      entries.add(entry(start + 1, start, user("input")));
      entries.add(entry(start + 2, start + 1, replies.get(i)));
      entries.add(
          entry(
              start + 3,
              start + 2,
              new TurnEndPayload(id(start), TurnEndOutcome.COMPLETED, false, null)));
      previous = start + 3;
    }
    List<ProviderMessage> messages =
        MATERIALIZER.materialize(new EntryPath(entries), spec).messages();
    List<String> assistantEfforts =
        messages.stream()
            .filter(message -> message.role() == ProviderMessageRole.ASSISTANT)
            .map(ProviderMessage::reasoningEffort)
            .toList();
    assertEquals(Arrays.asList("high", null, "high", null, null), assistantEfforts);
  }

  private static MessagePayload assistantWithModel(Long model, String variant) {
    return assistantWithModelAndEffort(model, variant, null);
  }

  private static MessagePayload assistantWithModelAndEffort(
      Long model, String variant, String effort) {
    return new MessagePayload(
        new AgentMessage(AgentMessageRole.ASSISTANT, List.of(new TextMessageContent("answer"))),
        new AssistantMessageMetadata(
            GenerationStopReason.COMPLETE,
            new ModelUsage(1L, 2L, 0L, 0L, Map.of(), 0L, 3L),
            null,
            ModelSelection.model(model, variant),
            null,
            null,
            effort,
            null),
        null);
  }

  /** 语义压缩先裁剪历史，再解析保留 assistant 的 effort，旧等级不能残留。 */
  @Test
  void compactionDiscardsOldEffortWithTheRemovedAssistant() {
    ModelRequestSpec base = liveSpec(bashBinding());
    ModelVariant current = new ModelVariant("v1", "max", PromptCacheRetention.NONE, null);
    ModelRequestSpec spec =
        spec(
            base.providerType(),
            base.model(),
            current,
            base.outputTokens(),
            base.systemInstruction(),
            base.toolBindings(),
            base.subagentBindings());
    CompactionStart compact = CompactionStart.pending(CompactionTrigger.THRESHOLD, id(7L));
    EntryPath path =
        new EntryPath(
            List.of(
                entry(1, 0, new RootPayload(SETTINGS)),
                entry(2, 1, resolvedStart(TurnStartReason.INPUT, null)),
                entry(3, 2, user("removed")),
                entry(4, 3, assistantWithModel(id(102), "old")),
                entry(5, 4, new TurnEndPayload(id(2L), TurnEndOutcome.COMPLETED, false, null)),
                entry(6, 5, resolvedStart(TurnStartReason.INPUT, null)),
                entry(7, 6, user("retained")),
                entry(8, 7, assistantWithModelAndEffort(id(102), "v1", "max")),
                entry(9, 8, new TurnEndPayload(id(6L), TurnEndOutcome.COMPLETED, false, null)),
                entry(10, 9, resolvedCompaction(compact)),
                entry(11, 10, new CompactionPayload("summary", null)),
                entry(
                    12,
                    11,
                    new CompactionEndPayload(id(10L), TurnEndOutcome.COMPLETED, true, null))));
    List<ProviderMessage> messages = MATERIALIZER.materialize(path, spec).messages();
    assertTrue(messages.stream().noneMatch(m -> "high".equals(m.reasoningEffort())));
    assertEquals("max", messages.getLast().reasoningEffort());
    assertTrue(messages.stream().noneMatch(m -> textOf(m).equals("removed")));
  }

  @Test
  void rematerializesTheSameLogicalRequestAfterCodecRoundTrip() {
    EntryPath path = conversationPath(2);
    ModelRequestSpec spec = liveSpec(bashBinding());

    ProviderRequest first = MATERIALIZER.materialize(path, spec);
    ModelRequestSpec restored = CODEC.decode(CODEC.encode(spec));
    ProviderRequest second = MATERIALIZER.materialize(path, restored);

    assertEquals(first, second);
    assertEquals("Test system instruction.", first.systemInstruction());
    assertEquals(4, first.messages().size());
    assertEquals("user-1", textOf(first.messages().get(0)));
    assertEquals("reply-1", textOf(first.messages().get(1)));
    assertEquals("user-2", textOf(first.messages().get(2)));
    assertEquals("reply-2", textOf(first.messages().get(3)));
    assertEquals(1, first.tools().size());
    assertEquals("bash", first.tools().get(0).name());
    assertEquals(
        new SchemaJsonCodec().encode(bashBinding().descriptor().inputSchema()),
        first.tools().get(0).inputSchemaJson());
  }

  @Test
  void encodedSpecSizeIsIndependentOfOrdinaryHistoryLength() {
    // 两条独立构造的等价 spec：模拟 resolver 只冻结 systemInstruction/bindings，不把普通历史写入 durable spec。
    EntryPath shortPath = conversationPath(1);
    EntryPath longPath = conversationPath(32);
    ModelRequestSpec shortSpec = specFromFrozenInputs(shortPath, bashBinding());
    ModelRequestSpec longSpec = specFromFrozenInputs(longPath, bashBinding());
    String shortEncoded = CODEC.encode(shortSpec);
    String longEncoded = CODEC.encode(longSpec);

    ProviderRequest shortRequest = MATERIALIZER.materialize(shortPath, shortSpec);
    ProviderRequest longRequest = MATERIALIZER.materialize(longPath, longSpec);

    assertEquals(shortSpec, longSpec);
    assertEquals(shortEncoded, longEncoded);
    assertEquals("Test system instruction.", shortRequest.systemInstruction());
    assertEquals("Test system instruction.", longRequest.systemInstruction());
    assertFalse(shortEncoded.contains("user-1"));
    assertFalse(longEncoded.contains("user-32"));
    assertFalse(longEncoded.contains("reply-32"));
    assertTrue(longRequest.messages().size() > shortRequest.messages().size());
    assertEquals(2, shortRequest.messages().size());
    assertEquals(64, longRequest.messages().size());
  }

  @Test
  void liveProjectionSkipsBoundariesErrorsAndUsesLatestCompleteCompaction() {
    List<Entry> entries = new ArrayList<>();
    entries.add(entry(1, 0, new RootPayload(SETTINGS)));
    entries.add(entry(2, 1, resolvedStart(TurnStartReason.INPUT, null)));
    entries.add(entry(3, 2, user("old-user")));
    entries.add(entry(4, 3, assistant("old-reply")));
    entries.add(entry(5, 4, new TurnEndPayload(id(2L), TurnEndOutcome.COMPLETED, false, null)));
    CompactionStart completed = CompactionStart.pending(CompactionTrigger.THRESHOLD, id(4L));
    entries.add(entry(6, 5, resolvedCompaction(completed)));
    entries.add(entry(7, 6, new CompactionPayload("kept summary", null)));
    entries.add(
        entry(8, 7, new CompactionEndPayload(id(6L), TurnEndOutcome.COMPLETED, true, null)));
    entries.add(entry(9, 8, resolvedStart(TurnStartReason.INPUT, null)));
    entries.add(entry(10, 9, user("kept-user")));
    entries.add(
        entry(
            11,
            10,
            new AssistantErrorPayload(new AssistantError("PLANNING_FAILED", "rejected"), null)));
    entries.add(
        entry(
            12,
            11,
            new TurnEndPayload(id(9L), TurnEndOutcome.FAILED, false, TurnEndReason.TURN_FAILED)));
    entries.add(entry(13, 12, resolvedStart(TurnStartReason.INPUT, null)));
    entries.add(entry(14, 13, user("latest-user")));

    ProviderRequest request =
        MATERIALIZER.materialize(new EntryPath(entries), liveSpec(bashBinding()));

    assertEquals(4, request.messages().size());
    assertEquals("Test system instruction.", request.systemInstruction());
    assertEquals(
        CompactionPrompts.compactedContext("kept summary"), textOf(request.messages().get(0)));
    assertEquals("old-reply", textOf(request.messages().get(1)));
    assertEquals("kept-user", textOf(request.messages().get(2)));
    assertEquals("latest-user", textOf(request.messages().get(3)));
  }

  /** 压缩重建 prompt 前缀后，只有 Claude 保留段不再重放旧签名 thinking；压缩后的新 assistant 与其它 Provider 原样保留。 */
  @Test
  void compactionDropsClaudeThinkingOnlyFromTheRetainedSegment() {
    List<Entry> entries = retainedSegmentPath(null);

    ProviderRequest anthropic =
        MATERIALIZER.materialize(new EntryPath(entries), anthropicSpec(bashBinding()));
    assertEquals(5, anthropic.messages().size());
    assertEquals(
        CompactionPrompts.compactedContext("summary"), textOf(anthropic.messages().get(0)));
    // 保留段（切点之后、压缩结果之前）的旧 assistant 移除 thinking。
    assertEquals(ProviderMessageRole.ASSISTANT, anthropic.messages().get(2).role());
    assertNoThinking(anthropic.messages().get(2));
    // 压缩之后的新 assistant 绑定新前缀，必须原样重放。
    assertTrue(
        anthropic.messages().get(4).contents().stream()
            .anyMatch(ProviderThinkingBlock.class::isInstance));

    ProviderRequest openai =
        MATERIALIZER.materialize(new EntryPath(entries), liveSpec(bashBinding()));
    assertTrue(
        openai.messages().get(2).contents().stream()
            .anyMatch(ProviderThinkingBlock.class::isInstance));
  }

  /** 压缩后工具续作：新 assistant 的 thinking 与工具调用必须原样重放，否则 Anthropic 要求工具环路以 thinking 开头。 */
  @Test
  void compactionKeepsPostCompactionToolLoopThinking() {
    List<Entry> entries =
        retainedSegmentPath(
            new AgentMessage(
                AgentMessageRole.ASSISTANT,
                List.of(
                    new ThinkingMessageContent("new thinking"),
                    new ToolCallMessageContent("call-1", "bash", "bash", "{}"))));

    ProviderRequest request =
        MATERIALIZER.materialize(new EntryPath(entries), anthropicSpec(bashBinding()));

    assertEquals(6, request.messages().size());
    ProviderMessage continuation = request.messages().get(4);
    assertEquals(ProviderMessageRole.ASSISTANT, continuation.role());
    assertInstanceOf(ProviderThinkingBlock.class, continuation.contents().getFirst());
    assertTrue(
        continuation.contents().stream().anyMatch(block -> block instanceof ProviderToolCallBlock));
    // 未收到结果的调用仍由历史正规化补齐 synthetic TOOL 结果，thinking 与调用成对保留。
    assertEquals(ProviderMessageRole.TOOL, request.messages().get(5).role());
  }

  /**
   * 真实压缩形状：切点落在第一个 TURN_END，保留段是其后完整 turn，压缩结果之后才是新 turn。
   *
   * @param postCompactionAssistant 压缩之后新 assistant 的消息；{@code null} 时使用带 thinking 的纯文本回复
   */
  private static List<Entry> retainedSegmentPath(AgentMessage postCompactionAssistant) {
    List<Entry> entries = new ArrayList<>();
    entries.add(entry(1, 0, new RootPayload(SETTINGS)));
    entries.add(entry(2, 1, resolvedStart(TurnStartReason.INPUT, null)));
    entries.add(entry(3, 2, user("summarized user")));
    entries.add(entry(4, 3, assistantWithThinking("summarized assistant")));
    Long summarizedEnd = id(5L);
    entries.add(entry(5, 4, new TurnEndPayload(id(2L), TurnEndOutcome.COMPLETED, false, null)));
    // 保留段：切点之后的完整 turn（assistant 仍绑定旧前缀）。
    entries.add(entry(6, 5, resolvedStart(TurnStartReason.INPUT, null)));
    entries.add(entry(7, 6, user("retained user")));
    entries.add(entry(8, 7, assistantWithThinking("retained assistant")));
    entries.add(entry(9, 8, new TurnEndPayload(id(6L), TurnEndOutcome.COMPLETED, false, null)));
    CompactionStart completed = CompactionStart.pending(CompactionTrigger.THRESHOLD, summarizedEnd);
    entries.add(entry(10, 9, resolvedCompaction(completed)));
    entries.add(entry(11, 10, new CompactionPayload("summary", null)));
    entries.add(
        entry(12, 11, new CompactionEndPayload(id(10L), TurnEndOutcome.COMPLETED, true, null)));
    entries.add(entry(13, 12, resolvedStart(TurnStartReason.INPUT, null)));
    entries.add(entry(14, 13, user("new user")));
    if (postCompactionAssistant == null) {
      entries.add(entry(15, 14, assistantWithThinking("new assistant")));
    } else {
      entries.add(
          new Entry(
              id(15L),
              id(100L),
              id(14L),
              new MessagePayload(
                  postCompactionAssistant,
                  new AssistantMessageMetadata(
                      GenerationStopReason.COMPLETE,
                      new ModelUsage(1L, 2L, 0L, 0L, Map.of(), 0L, 3L)),
                  null),
              T0));
    }
    return entries;
  }

  private static void assertNoThinking(ProviderMessage message) {
    assertFalse(message.contents().stream().anyMatch(ProviderThinkingBlock.class::isInstance));
  }

  private static MessagePayload assistantWithThinking(String text) {
    return new MessagePayload(
        new AgentMessage(
            AgentMessageRole.ASSISTANT,
            List.of(new ThinkingMessageContent("thinking-" + text), new TextMessageContent(text))),
        new AssistantMessageMetadata(
            GenerationStopReason.COMPLETE, new ModelUsage(1L, 2L, 0L, 0L, Map.of(), 0L, 3L)),
        null);
  }

  private static ModelRequestSpec anthropicSpec(ToolBinding binding) {
    return anthropicSpec(binding, PromptCacheRetention.NONE);
  }

  private static ModelRequestSpec anthropicSpec(
      ToolBinding binding, PromptCacheRetention promptCacheRetention) {
    ModelVariant variant = new ModelVariant("v1", null, promptCacheRetention, null);
    return spec(
        ProviderType.ANTHROPIC,
        new ModelDescriptor(
            id(302), id(102), "model", Set.of(ModelInputModality.TEXT), true, true, true, false),
        variant,
        1024,
        "Test system instruction.",
        List.of(binding),
        List.of());
  }

  /** 复用目标要跟随真实 wire 消息；原生 compaction 移除目标时不允许改标其它消息。 */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void compactionBranchMapsPrefixThroughNativeReplay(boolean targetSurvives) {
    Instant requestedAt = T0.minusSeconds(30);
    Instant branchAt = T0.plusSeconds(60);
    AssistantMessageMetadata metadata =
        cacheMetadata(id(102), "v1", requestedAt, 20L, Map.of(300L, 20L, 3600L, 0L));
    ProviderDescriptor provider =
        new ProviderDescriptor(
            "anthropic",
            ProviderType.ANTHROPIC,
            "https://api.anthropic.com/v1",
            ModelCallTimeoutPolicy.DEFAULT);
    AgentMessage nativeCompaction =
        new AgentMessage(
            AgentMessageRole.ASSISTANT,
            List.of(
                new NativeAssistantBlockContent(
                    "compaction",
                    new ProviderBlockData(
                        ProviderReplayFormat.ANTHROPIC_MESSAGES,
                        provider.affinity("model"),
                        JsonNodeFactory.instance.objectNode().put("content", "summary")))));
    ModelRequestSpec spec = anthropicSpec(bashBinding(), PromptCacheRetention.SHORT);
    List<Entry> entries = branchPath(branchAt, metadata);
    if (targetSurvives) {
      entries.add(2, entry(90, 2, user("summarized question")));
      entries.add(
          3, entry(91, 90, new MessagePayload(nativeCompaction, legacyCacheMetadata(), null)));
      entries.add(
          4, entry(92, 91, new TurnEndPayload(id(2L), TurnEndOutcome.COMPLETED, false, null)));
      entries.set(5, entry(3, 93, user("old question")));
      entries.add(5, entry(93, 92, resolvedStart(TurnStartReason.INPUT, null)));
      entries.set(
          8, entry(5, 4, new TurnEndPayload(id(93L), TurnEndOutcome.COMPLETED, false, null)));
    } else {
      entries.set(3, entry(4, 3, new MessagePayload(nativeCompaction, metadata, null)));
    }

    ProviderRequest request = MATERIALIZER.materialize(new EntryPath(entries), spec);
    assertEquals(
        new PrefixReuse(targetSurvives ? 2 : 0, 300L, requestedAt.plusSeconds(300)),
        request.cacheControl().prefixReuse());
    PrefixReuse prefixReuse = request.cacheControl().prefixReuse();
    ProviderMessage target = request.messages().get(prefixReuse.messageIndex());
    assertEquals("old question", textOf(target));
  }

  /** 证据不完整、归属错误、时间倒序或分支开始时已到期，都不生成候选。 */
  @ParameterizedTest
  @MethodSource("unusableCacheFacts")
  void compactionBranchUsesRegularCachingWithoutUsableFacts(AssistantMessageMetadata metadata) {
    ProviderRequest request =
        MATERIALIZER.materialize(
            new EntryPath(branchPath(T0.plusSeconds(60), metadata)),
            anthropicSpec(bashBinding(), PromptCacheRetention.SHORT));

    assertEquals(PromptCacheRetention.SHORT, request.cacheControl().retention());
    assertNull(request.cacheControl().prefixReuse());
  }

  private static Stream<AssistantMessageMetadata> unusableCacheFacts() {
    Map<Long, Long> shortWrite = Map.of(300L, 20L);
    return Stream.of(
        legacyCacheMetadata(),
        new AssistantMessageMetadata(
            GenerationStopReason.COMPLETE,
            null,
            null,
            new ModelSelection(id(102), "v1"),
            T0,
            null,
            null,
            new NativeStepMetadata("pi", null, null, null, null, null, null, false, false)),
        cacheMetadata(id(103), "v1", T0, 20L, shortWrite),
        cacheMetadata(id(102), "other-variant", T0, 20L, shortWrite),
        cacheMetadata(id(102), "v1", null, 20L, shortWrite),
        cacheMetadata(id(102), "v1", T0.plusSeconds(1), 20L, shortWrite),
        cacheMetadata(id(102), "v1", T0.minusSeconds(240), 20L, shortWrite),
        cacheMetadata(id(102), "v1", T0, 0L, Map.of(300L, 0L)),
        cacheMetadata(id(102), "v1", T0, 20L, Map.of()),
        cacheMetadata(id(102), "v1", T0, 20L, Map.of(300L, 10L, 3600L, 10L)));
  }

  private static AssistantMessageMetadata legacyCacheMetadata() {
    return new AssistantMessageMetadata(
        GenerationStopReason.COMPLETE, new ModelUsage(1L, 2L, 0L, 0L, Map.of(), 0L, null));
  }

  private static AssistantMessageMetadata cacheMetadata(
      Long model, String variant, Instant requestedAt, long writes, Map<Long, Long> byTtl) {
    return new AssistantMessageMetadata(
        GenerationStopReason.COMPLETE,
        new ModelUsage(1L, 2L, 0L, writes, byTtl, 0L, null),
        null,
        new ModelSelection(model, variant),
        requestedAt,
        null);
  }

  /** 切点前 assistant 所在的完整历史 + 分支 instruction。 */
  private static List<Entry> branchPath(Instant instructionAt, AssistantMessageMetadata metadata) {
    List<Entry> entries = new ArrayList<>();
    entries.add(entry(1, 0, new RootPayload(SETTINGS)));
    entries.add(entry(2, 1, resolvedStart(TurnStartReason.INPUT, null)));
    entries.add(entry(3, 2, user("old question")));
    entries.add(
        new Entry(
            id(4L),
            id(100L),
            id(3L),
            new MessagePayload(
                new AgentMessage(
                    AgentMessageRole.ASSISTANT, List.of(new TextMessageContent("old answer"))),
                metadata,
                null),
            T0));
    entries.add(entry(5, 4, new TurnEndPayload(id(2L), TurnEndOutcome.COMPLETED, false, null)));
    entries.add(
        new Entry(
            id(7L),
            id(100L),
            id(5L),
            new SettingsPayload(
                new BranchSettings(id(101), BuiltinExecution.of(id(102), "v1")), OWNER),
            instructionAt));
    entries.add(
        new Entry(
            id(8L),
            id(100L),
            id(7L),
            start(TurnStartReason.COMPACTION_BRANCH_INPUT, SETTINGS, OWNER, null),
            instructionAt));
    entries.add(
        new Entry(
            id(9L),
            id(100L),
            id(8L),
            new CustomMessagePayload(AgentMessage.user(CompactionBranchPrompts.instruction(1024))),
            instructionAt));
    return entries;
  }

  @Test
  void liveHistoryTransmitsProviderDataOnItsAssistantBlock() {
    ProviderBlockData providerData = sampleProviderBlockData("live");
    List<Entry> entries = new ArrayList<>();
    entries.add(entry(1, 0, new RootPayload(SETTINGS)));
    entries.add(entry(2, 1, resolvedStart(TurnStartReason.INPUT, null)));
    entries.add(entry(3, 2, user("user question")));
    entries.add(
        new Entry(id(4L), id(100L), id(3L), assistant("assistant answer", providerData), T0));

    ProviderRequest request =
        MATERIALIZER.materialize(new EntryPath(entries), liveSpec(bashBinding()));

    assertEquals(2, request.messages().size());
    assertEquals("Test system instruction.", request.systemInstruction());
    ProviderTextBlock assistantText =
        (ProviderTextBlock) request.messages().get(1).contents().getFirst();
    assertEquals(providerData, assistantText.providerBlockData());
  }

  @Test
  void compactionPreservesNativeDataOnRetainedAssistantBlocks() {
    ProviderBlockData oldProviderData = sampleProviderBlockData("old");
    ProviderBlockData newProviderData = sampleProviderBlockData("new");

    List<Entry> entries = new ArrayList<>();
    entries.add(entry(1, 0, new RootPayload(SETTINGS)));
    entries.add(entry(2, 1, resolvedStart(TurnStartReason.INPUT, null)));
    entries.add(entry(3, 2, user("old user")));
    // The cut assistant remains in the retained tail, including its block-native metadata.
    entries.add(
        new Entry(id(4L), id(100L), id(3L), assistant("old assistant", oldProviderData), T0));
    entries.add(entry(5, 4, new TurnEndPayload(id(2L), TurnEndOutcome.COMPLETED, false, null)));

    CompactionStart completed = CompactionStart.pending(CompactionTrigger.THRESHOLD, id(4L));
    entries.add(entry(6, 5, resolvedCompaction(completed)));
    entries.add(entry(7, 6, new CompactionPayload("summary", null)));
    entries.add(
        entry(8, 7, new CompactionEndPayload(id(6L), TurnEndOutcome.COMPLETED, true, null)));

    // compaction 之后的新 turn
    entries.add(entry(9, 8, resolvedStart(TurnStartReason.INPUT, null)));
    entries.add(entry(10, 9, user("new user")));
    entries.add(
        new Entry(id(11L), id(100L), id(10L), assistant("new assistant", newProviderData), T0));

    ProviderRequest request =
        MATERIALIZER.materialize(new EntryPath(entries), liveSpec(bashBinding()));

    // 结构：summary, retained old assistant, new user, new assistant。
    assertEquals(4, request.messages().size());
    assertEquals("Test system instruction.", request.systemInstruction());

    assertEquals(CompactionPrompts.compactedContext("summary"), textOf(request.messages().get(0)));
    assertEquals("old assistant", textOf(request.messages().get(1)));
    assertEquals(
        oldProviderData,
        ((ProviderTextBlock) request.messages().get(1).contents().getFirst()).providerBlockData());
    assertEquals("new user", textOf(request.messages().get(2)));
    assertEquals("new assistant", textOf(request.messages().get(3)));
    assertEquals(
        newProviderData,
        ((ProviderTextBlock) request.messages().get(3).contents().getFirst()).providerBlockData());
  }

  /** A current Environment switch must not rewrite historical tool calls or results. */
  @Test
  void environmentSwitchPreservesFrozenToolHistoryInProviderRequest() {
    EntryPath path = toolHistoryPath();

    ProviderRequest sameEnvironment =
        MATERIALIZER.materialize(path, liveSpec(environmentBinding("dev")));
    assertEquals(
        List.of(ProviderMessageRole.USER, ProviderMessageRole.ASSISTANT, ProviderMessageRole.TOOL),
        sameEnvironment.messages().stream().map(ProviderMessage::role).toList());
    assertEquals(1, sameEnvironment.messages().get(1).contents().size());

    ProviderRequest switchedEnvironment =
        MATERIALIZER.materialize(path, liveSpec(environmentBinding("prod")));
    assertEquals(sameEnvironment.messages(), switchedEnvironment.messages());
  }

  private static EntryPath toolHistoryPath() {
    List<Entry> entries = new ArrayList<>();
    entries.add(entry(1, 0, new RootPayload(SETTINGS)));
    entries.add(entry(2, 1, resolvedStart(TurnStartReason.INPUT, null)));
    entries.add(entry(3, 2, user("go")));
    entries.add(
        entry(
            4,
            3,
            new MessagePayload(
                new AgentMessage(
                    AgentMessageRole.ASSISTANT,
                    List.of(
                        new ToolCallMessageContent(
                            "call-1", "fs_read", "fs.read", "{\"path\":\"a.txt\"}", "read a.txt"))),
                new AssistantMessageMetadata(
                    GenerationStopReason.COMPLETE,
                    new ModelUsage(1L, 2L, 0L, 0L, Map.of(), 0L, 3L)),
                null)));
    entries.add(
        entry(
            5,
            4,
            new MessagePayload(
                new AgentMessage(
                    AgentMessageRole.TOOL,
                    List.of(
                        new ToolResultMessageContent(
                            "call-1",
                            "fs_read",
                            "fs.read",
                            List.of(new TextMessageContent("file body")),
                            false,
                            "{}"))),
                null,
                new ToolResultMetadata(
                    id(44L), id(4L), 0, ToolResultStatus.SUCCEEDED, null, null))));
    return new EntryPath(entries);
  }

  /** 冻结了 Environment 名的 fs_read binding：environmentName 是历史投影判定 native 资格的 durable 事实。 */
  private static ToolBinding environmentBinding(String environmentName) {
    return new ToolBinding(
        new AgentToolDefinition(
            new ToolDescriptor(
                "fs_read",
                "read a file",
                "fs.read",
                new InputSchema("arguments", Map.of(), Set.of(), false),
                ToolSideEffect.READ_ONLY,
                Duration.ofSeconds(30)),
            ToolVisibility.SELECTABLE),
        EnvironmentSupport.REQUIRED,
        new EnvironmentId(id(9L)),
        environmentName,
        (new EnvironmentId(id(9L))) == null ? null : "/workspace");
  }

  private static ProviderBlockData sampleProviderBlockData(String value) {
    return new ProviderBlockData(
        ProviderReplayFormat.ANTHROPIC_MESSAGES,
        new ProviderReplayAffinity(ProviderType.ANTHROPIC, "anthropic", "claude-3-5-sonnet"),
        JsonNodeFactory.instance.objectNode().put("k", value));
  }

  private static EntryPath conversationPath(int closedTurns) {
    List<Entry> entries = new ArrayList<>();
    entries.add(entry(1, 0, new RootPayload(SETTINGS)));
    long nextId = 2L;
    Long parent = id(1L);
    for (int i = 1; i <= closedTurns; i++) {
      Long start = id(nextId++);
      entries.add(entry(start, parent, resolvedStart(TurnStartReason.INPUT, null)));
      Long user = id(nextId++);
      entries.add(entry(user, start, user("user-" + i)));
      Long assistant = id(nextId++);
      entries.add(entry(assistant, user, assistant("reply-" + i)));
      Long end = id(nextId++);
      entries.add(
          entry(end, assistant, new TurnEndPayload(start, TurnEndOutcome.COMPLETED, false, null)));
      parent = end;
    }
    return new EntryPath(entries);
  }

  /**
   * Resolver 只把 systemInstruction/bindings 冻进 spec；path 上的普通历史不得进入编码。参数保留以证明调用方即使看到长 path 也不会把它写进
   * spec。
   */
  private static ModelRequestSpec specFromFrozenInputs(EntryPath path, ToolBinding binding) {
    Objects.requireNonNull(path, "path");
    return liveSpec(binding);
  }

  private static ModelRequestSpec liveSpec(ToolBinding binding) {
    return spec(
        ProviderType.OPENAI,
        descriptor(),
        variant(),
        1024,
        "Test system instruction.",
        List.of(binding),
        List.of());
  }

  private static TurnStartPayload start(
      TurnStartReason reason,
      BranchSettings settings,
      Long ownerThreadId,
      CompactionStart ignored) {
    var identity =
        new TurnIdentity(
            id(1001),
            ACTOR_ID,
            id(999),
            new TurnIdentity.AgentRef(settings.agentId(), OWNER, settings.execution().driver()),
            new TurnIdentity.Placement(ENVIRONMENT_ID, id(998), "/work"),
            List.of(),
            0);
    return new TurnStartPayload(reason, settings, ownerThreadId, identity);
  }

  private static EntryPayload resolvedCompaction(CompactionStart compaction) {
    return new CompactionStartPayload(compaction, SETTINGS, OWNER, null);
  }

  private static TurnStartPayload resolvedStart(
      TurnStartReason reason, CompactionStart compaction) {
    return start(reason, SETTINGS, OWNER, compaction);
  }

  private static ToolBinding toolBinding(String name) {
    return new ToolBinding(
        new AgentToolDefinition(
            new ToolDescriptor(
                name,
                "run " + name,
                name,
                new InputSchema("arguments", Map.of(), Set.of(), false),
                ToolSideEffect.READ_ONLY,
                Duration.ofSeconds(30)),
            ToolVisibility.SELECTABLE),
        EnvironmentSupport.NONE,
        null,
        null,
        null);
  }

  private static ProviderToolDefinition definitionOf(ToolBinding binding) {
    ToolDescriptor descriptor = binding.descriptor();
    return new ProviderToolDefinition(
        descriptor.name(),
        descriptor.description(),
        new SchemaJsonCodec().encode(descriptor.inputSchema()));
  }

  private static ToolBinding bashBinding() {
    return new ToolBinding(
        new AgentToolDefinition(
            new ToolDescriptor(
                "bash",
                "run bash",
                "bash",
                new InputSchema("arguments", Map.of(), Set.of(), false),
                ToolSideEffect.READ_ONLY,
                Duration.ofSeconds(30)),
            ToolVisibility.SELECTABLE),
        EnvironmentSupport.NONE,
        null,
        null,
        null);
  }

  private static ModelDescriptor descriptor() {
    return new ModelDescriptor(
        id(301), id(102), "model", Set.of(ModelInputModality.TEXT), true, true, false, false);
  }

  private static ModelVariant variant() {
    return new ModelVariant("v1", null, PromptCacheRetention.NONE, null);
  }

  private static void appendHistory(List<Entry> entries, EntryPayload payload) {
    long sequence = entries.size() + 1L;
    entries.add(entry(sequence, sequence - 1L, payload));
  }

  private static Entry entry(long id, long parent, EntryPayload payload) {
    return new Entry(id(id), id(100L), parent == 0L ? null : id(parent), payload, T0);
  }

  private static Entry entry(Long id, Long parent, EntryPayload payload) {
    return new Entry(id, id(100L), parent, payload, T0);
  }

  private static MessagePayload user(String text) {
    return new MessagePayload(
        new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent(text))), null, null);
  }

  private static MessagePayload assistant(String text) {
    return assistant(text, null);
  }

  private static MessagePayload assistant(String text, ProviderBlockData providerBlockData) {
    return new MessagePayload(
        new AgentMessage(
            AgentMessageRole.ASSISTANT, List.of(new TextMessageContent(text, providerBlockData))),
        new AssistantMessageMetadata(
            GenerationStopReason.COMPLETE, new ModelUsage(1L, 2L, 0L, 0L, Map.of(), 0L, 3L)),
        null);
  }

  @Test
  void materializesOneReminderFromStructuredNotificationWithoutChangingTheReport() {
    String original = SystemReminder.wrap("subagent execution completed");
    var receipt =
        new JobReceipt(
            "701",
            JobKind.SUBAGENT,
            JobStatus.COMPLETED,
            "Check",
            null,
            id(98L),
            original,
            null,
            null,
            JobSource.KK);
    var notification =
        new NotificationPayload(key(99L), NotificationKind.JOB_RESULT, id(98L), receipt, null);
    Entry entry = entry(3L, 2L, notification);
    var path =
        new EntryPath(
            List.of(
                entry(1L, 0L, new RootPayload(SETTINGS)),
                entry(2L, 1L, start(TurnStartReason.INPUT, SETTINGS, id(100L), null)),
                entry));
    String expected = SystemReminder.wrap(NotificationText.render(notification));
    assertTrue(
        expected.contains(
            "&lt;system-reminder&gt;\nsubagent execution completed\n&lt;/system-reminder&gt;"));
    assertEquals(TokenEstimator.estimateTextTokens(expected), TokenEstimator.estimateTokens(entry));
    for (int i = 0; i < 2; i++) {
      ProviderRequest request = MATERIALIZER.materialize(path, liveSpec(bashBinding()));
      assertEquals(1, request.messages().size());
      ProviderMessage projected = request.messages().getFirst();
      assertEquals(ProviderMessageRole.USER, projected.role());
      assertEquals(expected, textOf(projected));
      assertEquals(original, notification.job().report());
    }
  }

  /** 测试意图：二次压缩切点不早于首次已完成压缩回合结束位置时，派生的压缩子分支能投影出前次压缩摘要以及保留段回合 B、C。 */
  @Test
  void secondCompactionChildBranchProjectsPreviousSummaryAndRetainedTurns() {
    List<Entry> entries = new ArrayList<>();
    entries.add(entry(1, 0, new RootPayload(SETTINGS)));
    // Turn A (summarized by first compaction)
    entries.add(entry(2, 1, resolvedStart(TurnStartReason.INPUT, null)));
    entries.add(entry(3, 2, user("turn-A-user")));
    entries.add(entry(4, 3, assistant("turn-A-reply")));
    entries.add(entry(5, 4, new TurnEndPayload(id(2L), TurnEndOutcome.COMPLETED, false, null)));
    // Turn B (retained after first compaction cut)
    entries.add(entry(6, 5, resolvedStart(TurnStartReason.INPUT, null)));
    entries.add(entry(7, 6, user("turn-B-user")));
    entries.add(entry(8, 7, assistant("turn-B-reply")));
    entries.add(entry(9, 8, new TurnEndPayload(id(6L), TurnEndOutcome.COMPLETED, false, null)));
    // Turn C (retained after first compaction cut)
    entries.add(entry(10, 9, resolvedStart(TurnStartReason.INPUT, null)));
    entries.add(entry(11, 10, user("turn-C-user")));
    entries.add(entry(12, 11, assistant("turn-C-reply")));
    entries.add(entry(13, 12, new TurnEndPayload(id(10L), TurnEndOutcome.COMPLETED, false, null)));
    // First compaction cut at end of Turn A (id(5))
    CompactionStart firstCompaction = CompactionStart.pending(CompactionTrigger.THRESHOLD, id(5L));
    entries.add(entry(14, 13, resolvedCompaction(firstCompaction)));
    entries.add(entry(15, 14, new CompactionPayload("summary-of-A", null)));
    entries.add(
        entry(16, 15, new CompactionEndPayload(id(14L), TurnEndOutcome.COMPLETED, true, null)));
    // Second compaction child branch cut at first compaction turn end (id(16))
    entries.add(entry(18, 16, new SettingsPayload(SETTINGS, OWNER)));
    entries.add(entry(19, 18, resolvedStart(TurnStartReason.COMPACTION_BRANCH_INPUT, null)));
    entries.add(
        entry(
            20,
            19,
            new CustomMessagePayload(
                AgentMessage.user(CompactionBranchPrompts.instruction(1024)))));

    ProviderRequest request =
        MATERIALIZER.materialize(new EntryPath(entries), liveSpec(bashBinding()));
    List<ProviderMessage> messages = request.messages();

    assertEquals(6, messages.size());
    assertEquals(CompactionPrompts.compactedContext("summary-of-A"), textOf(messages.get(0)));
    assertEquals("turn-B-user", textOf(messages.get(1)));
    assertEquals("turn-B-reply", textOf(messages.get(2)));
    assertEquals("turn-C-user", textOf(messages.get(3)));
    assertEquals("turn-C-reply", textOf(messages.get(4)));
    assertEquals(CompactionBranchPrompts.instruction(1024), textOf(messages.get(5)));
    assertFalse(messages.stream().anyMatch(m -> textOf(m).contains("turn-A")));
  }

  /**
   * 测试意图：增量 SYSTEM 变更遇到自定义消息、系统通知与用户消息等用户侧输入时，均按 USER -> SYSTEM -> ASSISTANT 顺序紧随用户侧消息之后排空，且可被
   * Anthropic 请求编码器正常编码。
   */
  @Test
  void userSidePayloadsDrainIncrementalSystemChangesInUserThenSystemOrder() throws Exception {
    ToolBinding baselineTool = bashBinding();
    ToolBinding toolAfterCustom = toolBinding("grep");
    ToolBinding toolAfterNotification = toolBinding("find");
    ToolBinding toolAfterUser = toolBinding("edit");

    List<Entry> entries = new ArrayList<>();
    entries.add(entry(1, 0, new RootPayload(SETTINGS)));
    entries.add(
        entry(
            2,
            1,
            new SystemPayload(
                Map.of("agent", "[agent] base"),
                List.of(definitionOf(baselineTool)),
                List.of(),
                true)));
    entries.add(entry(3, 2, resolvedStart(TurnStartReason.INPUT, null)));
    entries.add(entry(4, 3, user("first turn")));
    entries.add(entry(5, 4, assistant("first reply")));
    entries.add(entry(6, 5, new TurnEndPayload(id(3L), TurnEndOutcome.COMPLETED, false, null)));

    // 1) Incremental SYSTEM + CustomMessagePayload + ASSISTANT
    entries.add(
        entry(
            7,
            6,
            new SystemPayload(Map.of(), List.of(definitionOf(toolAfterCustom)), List.of(), false)));
    entries.add(entry(8, 7, resolvedStart(TurnStartReason.INPUT, null)));
    entries.add(entry(9, 8, new CustomMessagePayload(AgentMessage.user("custom input"))));
    entries.add(entry(10, 9, assistant("custom reply")));
    entries.add(entry(11, 10, new TurnEndPayload(id(8L), TurnEndOutcome.COMPLETED, false, null)));

    // 2) Incremental SYSTEM + NotificationPayload + ASSISTANT
    entries.add(
        entry(
            12,
            11,
            new SystemPayload(
                Map.of(), List.of(definitionOf(toolAfterNotification)), List.of(), false)));
    entries.add(entry(13, 12, resolvedStart(TurnStartReason.INPUT, null)));
    entries.add(
        entry(
            14,
            13,
            new NotificationPayload(
                key(91L),
                NotificationKind.JOB_RESULT,
                id(92L),
                new JobReceipt(
                    "701",
                    JobKind.SUBAGENT,
                    JobStatus.COMPLETED,
                    "agent",
                    null,
                    null,
                    null,
                    null,
                    null,
                    JobSource.KK),
                null)));
    entries.add(entry(15, 14, assistant("notification reply")));
    entries.add(entry(16, 15, new TurnEndPayload(id(13L), TurnEndOutcome.COMPLETED, false, null)));

    // 3) Incremental SYSTEM + USER + ASSISTANT
    entries.add(
        entry(
            17,
            16,
            new SystemPayload(Map.of(), List.of(definitionOf(toolAfterUser)), List.of(), false)));
    entries.add(entry(19, 17, resolvedStart(TurnStartReason.INPUT, null)));
    entries.add(entry(20, 19, user("user input")));
    entries.add(entry(21, 20, assistant("user reply")));

    ModelRequestSpec spec =
        spec(
            ProviderType.ANTHROPIC,
            new ModelDescriptor(
                id(302),
                id(215),
                "claude-sonnet-4-6",
                Set.of(ModelInputModality.TEXT),
                true,
                true,
                true,
                true),
            variant(),
            1024,
            List.of(baselineTool, toolAfterCustom, toolAfterNotification, toolAfterUser),
            List.of(),
            null,
            Map.of("agent", "[agent] base"));

    ProviderRequest request = MATERIALIZER.materialize(new EntryPath(entries), spec);
    assertEquals(
        List.of(
            ProviderMessageRole.USER,
            ProviderMessageRole.ASSISTANT,
            ProviderMessageRole.USER,
            ProviderMessageRole.SYSTEM,
            ProviderMessageRole.ASSISTANT,
            ProviderMessageRole.USER,
            ProviderMessageRole.SYSTEM,
            ProviderMessageRole.ASSISTANT,
            ProviderMessageRole.USER,
            ProviderMessageRole.SYSTEM,
            ProviderMessageRole.ASSISTANT),
        request.messages().stream().map(ProviderMessage::role).toList());
    assertEquals("user input", textOf(request.messages().get(8)));

    ProviderDescriptor provider =
        new ProviderDescriptor(
            "anthropic",
            ProviderType.ANTHROPIC,
            "https://api.anthropic.com/v1",
            ModelCallTimeoutPolicy.DEFAULT);
    JsonNode wire =
        HarnessJson.STRICT_DECIMAL.readTree(ScriptedProvider.requestBody(provider, request));
    assertTrue(wire.path("messages").size() >= 8);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void laterReplayKeepsContinuationSystemBeforeItsResponse(boolean aborted) {
    ToolBinding tool = bashBinding();
    ModelRequestSpec spec = anthropicSpec(tool);
    List<Entry> entries = new ArrayList<>();
    appendHistory(entries, new RootPayload(SETTINGS));
    appendHistory(
        entries,
        new SystemPayload(
            Map.of("agent", "initial"), List.of(definitionOf(tool)), List.of(), true));
    appendHistory(entries, resolvedStart(TurnStartReason.INPUT, null));
    Long input = entries.getLast().id();
    ModelUsage usage = new ModelUsage(1L, 2L, 0L, 0L, Map.of(), 0L, 3L);
    appendHistory(entries, user("Check the project"));
    appendHistory(
        entries,
        new MessagePayload(
            assistant("Checking").message(),
            new AssistantMessageMetadata(GenerationStopReason.CONTINUE, usage),
            null));
    appendHistory(entries, new TurnEndPayload(input, TurnEndOutcome.COMPLETED, true, null));
    appendHistory(
        entries, new SystemPayload(Map.of("agent", "updated"), List.of(), List.of(), false));
    appendHistory(entries, resolvedStart(TurnStartReason.CONTINUATION, null));
    Long continuation = entries.getLast().id();
    List<ProviderMessage> prefix =
        MATERIALIZER.materialize(new EntryPath(entries), spec).messages();
    assertEquals(ProviderMessageRole.SYSTEM, prefix.getLast().role());

    if (aborted) {
      appendHistory(entries, new AssistantAbortedPayload(assistant("Partial reply").message()));
      appendHistory(
          entries,
          new TurnEndPayload(continuation, TurnEndOutcome.STOPPED, false, TurnEndReason.USER_STOP));
      appendHistory(entries, resolvedStart(TurnStartReason.INPUT, null));
      appendHistory(entries, user("Next question"));
    } else {
      appendHistory(
          entries,
          new MessagePayload(
              new AgentMessage(
                  AgentMessageRole.ASSISTANT,
                  List.of(new ToolCallMessageContent("check-1", "bash", "bash", "{}"))),
              new AssistantMessageMetadata(GenerationStopReason.COMPLETE, usage),
              null));
      Long assistantId = entries.getLast().id();
      appendHistory(
          entries,
          new MessagePayload(
              new AgentMessage(
                  AgentMessageRole.TOOL,
                  List.of(
                      new ToolResultMessageContent(
                          "check-1",
                          "bash",
                          "bash",
                          List.of(new TextMessageContent("ok")),
                          false,
                          "{}"))),
              null,
              new ToolResultMetadata(
                  id(1001), assistantId, 0, ToolResultStatus.SUCCEEDED, null, null)));
      appendHistory(
          entries, new TurnEndPayload(continuation, TurnEndOutcome.COMPLETED, true, null));
      appendHistory(entries, resolvedStart(TurnStartReason.CONTINUATION, null));
    }

    List<ProviderMessage> replay =
        MATERIALIZER.materialize(new EntryPath(entries), spec).messages();
    assertEquals(prefix, replay.subList(0, prefix.size()));
    assertEquals(ProviderMessageRole.ASSISTANT, replay.get(prefix.size()).role());
    if (aborted) {
      assertEquals("Next question", textOf(replay.getLast()));
    } else {
      ProviderToolResultBlock result =
          assertInstanceOf(ProviderToolResultBlock.class, replay.getLast().contents().getFirst());
      assertEquals("check-1", result.toolCallId());
      assertFalse(result.error());
    }
  }

  private static String textOf(ProviderMessage message) {
    StringBuilder text = new StringBuilder();
    for (var block : message.contents()) {
      text.append(((ProviderTextBlock) block).text());
    }
    return text.toString();
  }
}
