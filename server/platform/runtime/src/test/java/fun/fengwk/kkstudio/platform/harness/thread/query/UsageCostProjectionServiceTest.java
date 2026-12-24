package fun.fengwk.kkstudio.platform.harness.thread.query;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.harness.api.compaction.CompactionMode;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionStart;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionTrigger;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.entry.ModelSelection;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.CompactionPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryCurrentState;
import fun.fengwk.kkstudio.harness.api.history.EntrySlice;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.api.session.NativeStepMetadata;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinExecution;
import fun.fengwk.kkstudio.harness.model.FrozenModelIdentity;
import fun.fengwk.kkstudio.harness.model.ModelInputModality;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.cache.PromptCacheRetention;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelAbilitiesDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelConfigDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelLimitDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelPricingDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelPricingRuleDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelRateSetDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelVariantDTO;
import fun.fengwk.kkstudio.platform.catalog.model.Model;
import fun.fengwk.kkstudio.platform.catalog.model.ModelKind;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRepository;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRuntimeConfigParser;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessUsageCostDTO;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 读取时费用投影契约：按每个 ASSISTANT 结果 metadata 记录的真实型号取<b>当前</b> catalog 价格并现算，且整次投影只读。
 *
 * <p>测试固定三件容易被后续实现悄悄弄错的事实：模型中途切换时逐条按各自当时的型号计价；无法定价（模型已删除或定义损坏）绝不伪装成 0 费用；每个出现过的模型在一次投影里至多查一次
 * catalog。
 */
class UsageCostProjectionServiceTest {

  private static final Instant NOW = Instant.parse("2026-08-17T00:00:00Z");
  private static final UUID THREAD_ID = new UUID(0L, 1L);
  private static final UUID OWNER_ID = new UUID(0L, 90L);
  private static final UUID AGENT_ID = new UUID(0L, 91L);
  private static final UUID SESSION_ID = new UUID(0L, 100L);
  private static final UUID ROOT_ID = new UUID(0L, 2L);
  private static final UUID TURN_A_ID = new UUID(0L, 3L);
  private static final UUID USER_A_ID = new UUID(0L, 4L);
  private static final UUID ASSISTANT_A_ID = new UUID(0L, 5L);
  private static final UUID TURN_END_A_ID = new UUID(0L, 9L);
  private static final UUID TURN_B_ID = new UUID(0L, 6L);
  private static final UUID USER_B_ID = new UUID(0L, 7L);
  private static final UUID ASSISTANT_B_ID = new UUID(0L, 8L);

  private static final BranchSettings LOCAL_SETTINGS =
      new BranchSettings(
          UUID.nameUUIDFromBytes("local-agent".getBytes(StandardCharsets.UTF_8)),
          new ExecutionSelection("local", "{\"runtime\":\"pi\"}"));

  private static final ModelSelection MODEL_A = executionModel(OWNER_ID, "model-a");
  private static final ModelSelection MODEL_B = executionModel(OWNER_ID, "model-b");

  private final ModelRepository modelRepository = mock(ModelRepository.class);
  private final ModelRuntimeConfigParser configParser =
      new ModelRuntimeConfigParser(JsonMapper.builder().build());

  private final UsageCostProjectionService service =
      new UsageCostProjectionService(modelRepository, configParser);

  /**
   * 测试意图：同一 Session 内模型切换时，每条 Assistant 结果都按自己 metadata 记录的型号与当前价格计价，而不是「当前 branch
   * settings」或最后一条消息。
   */
  @Test
  void projectsEachAssistantAgainstItsOwnTurnModelWithCurrentPrices() {
    stubModel(
        "provider-a",
        "model-a",
        pricing(new BigDecimal("3"), new BigDecimal("15"), new BigDecimal("0.3")));
    stubModel(
        "provider-b",
        "model-b",
        pricing(new BigDecimal("1"), new BigDecimal("2"), BigDecimal.ZERO));

    Map<UUID, HarnessUsageCostDTO> costs =
        service.project(
            List.of(
                root(settings("provider-a", "model-a")),
                turnStart(TURN_A_ID, ROOT_ID, settings("provider-a", "model-a")),
                user(USER_A_ID, TURN_A_ID),
                assistant(
                    ASSISTANT_A_ID,
                    USER_A_ID,
                    MODEL_A,
                    new ModelUsage(1_000_000, 1_000_000, 1_000_000, 0, Map.of(), 0L, 3_000_000L)),
                turnStart(TURN_B_ID, ASSISTANT_A_ID, settings("provider-b", "model-b")),
                user(USER_B_ID, TURN_B_ID),
                assistant(
                    ASSISTANT_B_ID,
                    USER_B_ID,
                    MODEL_B,
                    new ModelUsage(2_000_000, 0, 0, 0, Map.of(), 0L, 2_000_000L))));

    HarnessUsageCostDTO costA = costs.get(ASSISTANT_A_ID);
    assertEquals("USD", costA.getCurrency());
    assertEquals("18.3", costA.getAmount());
    HarnessUsageCostDTO costB = costs.get(ASSISTANT_B_ID);
    assertEquals("USD", costB.getCurrency());
    assertEquals("2", costB.getAmount());

    // 只有记录了模型用量的 ASSISTANT 结果才有投影；控制 Entry 与用户消息一律缺席。
    assertEquals(2, costs.size());
    assertFalse(costs.containsKey(USER_A_ID));
    assertFalse(costs.containsKey(TURN_A_ID));
    assertFalse(costs.containsKey(ROOT_ID));
    assertThrows(UnsupportedOperationException.class, () -> costs.put(USER_A_ID, costA));

    // 每个出现过的模型只查一次 catalog，且绝不写入。
    verify(modelRepository).getById(OWNER_ID, modelId("model-a"));
    verify(modelRepository).getById(OWNER_ID, modelId("model-b"));
    verifyNoMoreInteractions(modelRepository);
  }

  /** 同一 Thread 的两条回复分别按各自模型计价；删除其中一个模型后仅该回复费用缺席，另一条不变。 */
  @Test
  void pricesTwoRepliesByTheirOwnModelsAndLeavesOnlyDeletedModelReplyAbsent() {
    stubModel(
        "provider-a",
        "model-a",
        pricing(new BigDecimal("3"), new BigDecimal("15"), new BigDecimal("0.3")));
    Model modelB =
        Model.builder()
            .id(modelId("model-b"))
            .ownerUserId(OWNER_ID)
            .kind(ModelKind.MODEL)
            .providerName("provider-b")
            .name("model-b")
            .configJson(
                configParser.encode(
                    config(pricing(new BigDecimal("1"), new BigDecimal("2"), BigDecimal.ZERO))))
            .build();
    when(modelRepository.getById(OWNER_ID, modelId("model-b"))).thenReturn(modelB);
    List<Entry> entries =
        List.of(
            root(settings("provider-a", "model-a")),
            turnStart(TURN_A_ID, ROOT_ID, settings("provider-a", "model-a")),
            user(USER_A_ID, TURN_A_ID),
            assistant(
                ASSISTANT_A_ID,
                USER_A_ID,
                MODEL_A,
                new ModelUsage(1_000_000, 1_000_000, 1_000_000, 0, Map.of(), 0L, 3_000_000L)),
            turnStart(TURN_B_ID, ASSISTANT_A_ID, settings("provider-b", "model-b")),
            user(USER_B_ID, TURN_B_ID),
            assistant(
                ASSISTANT_B_ID,
                USER_B_ID,
                MODEL_B,
                new ModelUsage(2_000_000, 0, 0, 0, Map.of(), 0L, 2_000_000L)));

    Map<UUID, HarnessUsageCostDTO> before = service.project(entries);
    assertEquals("18.3", before.get(ASSISTANT_A_ID).getAmount());
    assertEquals("2", before.get(ASSISTANT_B_ID).getAmount());

    when(modelRepository.getById(OWNER_ID, modelId("model-b"))).thenReturn(null);
    Map<UUID, HarnessUsageCostDTO> afterDelete = service.project(entries);
    assertEquals("18.3", afterDelete.get(ASSISTANT_A_ID).getAmount());
    assertFalse(afterDelete.get(ASSISTANT_A_ID).isEstimated());
    assertNull(afterDelete.get(ASSISTANT_B_ID));
    assertEquals(1, afterDelete.size());
  }

  /** 组选择只负责路由；费用必须使用 metadata 记录的实际成员型号，而不是按所选组计价。 */
  @Test
  void pricesActualGroupMemberInsteadOfSelectedGroup() {
    stubModel(
        "group-provider",
        "model-group",
        pricing(new BigDecimal("100"), BigDecimal.ZERO, BigDecimal.ZERO));
    stubModel(
        "member-provider",
        "member-a",
        pricing(new BigDecimal("1"), BigDecimal.ZERO, BigDecimal.ZERO));

    Map<UUID, HarnessUsageCostDTO> costs =
        service.project(
            List.of(
                root(settings("group-provider", "model-group")),
                turnStart(TURN_A_ID, ROOT_ID, settings("group-provider", "model-group")),
                user(USER_A_ID, TURN_A_ID),
                assistant(
                    ASSISTANT_A_ID,
                    USER_A_ID,
                    executionModel(OWNER_ID, "member-a"),
                    new ModelUsage(1_000_000, 0, 0, 0, Map.of(), 0L, 1_000_000L))));

    assertEquals("1", costs.get(ASSISTANT_A_ID).getAmount());
    assertFalse(costs.get(ASSISTANT_A_ID).isEstimated());
    verify(modelRepository).getById(OWNER_ID, modelId("member-a"));
    verifyNoMoreInteractions(modelRepository);
  }

  /** 测试意图：模型已从 catalog 删除时该结果如实缺席（未计价），绝不退化成 0 费用或整次投影失败。 */
  @Test
  void keepsUnpricedEntriesAbsentInsteadOfFakingZero() {
    stubModel("provider-a", "model-a", pricing(BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ZERO));
    when(modelRepository.getById(OWNER_ID, modelId("model-b"))).thenReturn(null);

    Map<UUID, HarnessUsageCostDTO> costs =
        service.project(
            List.of(
                root(settings("provider-a", "model-a")),
                turnStart(TURN_A_ID, ROOT_ID, settings("provider-a", "model-a")),
                user(USER_A_ID, TURN_A_ID),
                assistant(
                    ASSISTANT_A_ID,
                    USER_A_ID,
                    MODEL_A,
                    new ModelUsage(1_000_000, 0, 0, 0, Map.of(), 0L, 1_000_000L)),
                turnStart(TURN_B_ID, ASSISTANT_A_ID, settings("provider-b", "model-b")),
                user(USER_B_ID, TURN_B_ID),
                assistant(
                    ASSISTANT_B_ID,
                    USER_B_ID,
                    MODEL_B,
                    new ModelUsage(1_000_000, 0, 0, 0, Map.of(), 0L, 1_000_000L))));

    assertEquals("1", costs.get(ASSISTANT_A_ID).getAmount());
    assertFalse(costs.get(ASSISTANT_A_ID).isEstimated());
    assertNull(costs.get(ASSISTANT_B_ID));
    assertEquals(1, costs.size());
  }

  /** 测试意图：执行过的单模型改名或删除后同名被模型组复用时，组没有该模型的价格：该结果如实缺席，不让整段历史读取失败。 */
  @Test
  void keepsEntriesAbsentWhenTheExecutedModelNameNowBelongsToAGroup() {
    stubModel("provider-a", "model-a", pricing(BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ZERO));
    when(modelRepository.getById(OWNER_ID, modelId("model-b")))
        .thenReturn(
            Model.builder()
                .id(modelId("model-b"))
                .ownerUserId(OWNER_ID)
                .kind(ModelKind.GROUP)
                .name("model-b")
                .build());

    Map<UUID, HarnessUsageCostDTO> costs =
        service.project(
            List.of(
                root(settings("provider-a", "model-a")),
                turnStart(TURN_A_ID, ROOT_ID, settings("provider-a", "model-a")),
                user(USER_A_ID, TURN_A_ID),
                assistant(
                    ASSISTANT_A_ID,
                    USER_A_ID,
                    MODEL_A,
                    new ModelUsage(1_000_000, 0, 0, 0, Map.of(), 0L, 1_000_000L)),
                turnStart(TURN_B_ID, ASSISTANT_A_ID, settings("provider-b", "model-b")),
                user(USER_B_ID, TURN_B_ID),
                assistant(
                    ASSISTANT_B_ID,
                    USER_B_ID,
                    MODEL_B,
                    new ModelUsage(1_000_000, 0, 0, 0, Map.of(), 0L, 1_000_000L))));

    assertEquals("1", costs.get(ASSISTANT_A_ID).getAmount());
    assertFalse(costs.get(ASSISTANT_A_ID).isEstimated());
    assertNull(costs.get(ASSISTANT_B_ID));
    assertEquals(1, costs.size());
  }

  /**
   * 测试意图：压缩 Turn 实际调用的是 {@code compaction.executionModel}（fallback 时与用户所选 model 不同），因此必须以真实调用型号的
   * 价格计价，绝不用 settings.model 冒充。
   */
  @Test
  void pricesCompactionCallsWithTheRecordedExecutionModel() {
    // 用户所选 model-a 与压缩实际所用的 model-b 价格明显不同，任何误用 settings.model 都会立刻改变金额。
    stubModel(
        "provider-a", "model-a", pricing(new BigDecimal("100"), BigDecimal.ZERO, BigDecimal.ZERO));
    stubModel("provider-b", "model-b", pricing(BigDecimal.ONE, BigDecimal.ZERO, BigDecimal.ZERO));

    Map<UUID, HarnessUsageCostDTO> costs =
        service.project(
            List.of(
                root(settings("provider-a", "model-a")),
                compactionTurnStart(TURN_A_ID, ROOT_ID),
                assistant(
                    ASSISTANT_A_ID,
                    TURN_A_ID,
                    MODEL_B,
                    new ModelUsage(1_000_000, 0, 0, 0, Map.of(), 0L, 1_000_000L))));

    assertEquals("1", costs.get(ASSISTANT_A_ID).getAmount());
    assertFalse(costs.get(ASSISTANT_A_ID).isEstimated());
    verify(modelRepository).getById(OWNER_ID, modelId("model-b"));
    verifyNoMoreInteractions(modelRepository);
  }

  /**
   * 测试意图：压缩结果本身是真实模型输出，其 canonical metadata 的用量同样按 executionModel 计价；纯摘要（无 metadata）绝不 伪装成 0
   * 用量而进入投影。
   */
  @Test
  void pricesCompactionResultMetadataWithTheRecordedExecutionModel() {
    stubModel(
        "provider-a", "model-a", pricing(new BigDecimal("100"), BigDecimal.ZERO, BigDecimal.ZERO));
    stubModel("provider-b", "model-b", pricing(BigDecimal.ONE, BigDecimal.ZERO, BigDecimal.ZERO));

    Map<UUID, HarnessUsageCostDTO> costs =
        service.project(
            List.of(
                root(settings("provider-a", "model-a")),
                compactionTurnStart(TURN_A_ID, ROOT_ID),
                compactionResult(
                    ASSISTANT_A_ID,
                    TURN_A_ID,
                    MODEL_B,
                    new ModelUsage(1_000_000, 0, 0, 0, Map.of(), 0L, 1_000_000L)),
                compactionResult(ASSISTANT_B_ID, ASSISTANT_A_ID, MODEL_B, null)));

    assertEquals("1", costs.get(ASSISTANT_A_ID).getAmount());
    assertFalse(costs.get(ASSISTANT_A_ID).isEstimated());
    assertNull(costs.get(ASSISTANT_B_ID));
    assertEquals(1, costs.size());
    verify(modelRepository).getById(OWNER_ID, modelId("model-b"));
    verifyNoMoreInteractions(modelRepository);
  }

  /** 每条回复按自身保存的模型信息计价，不依赖回合起止上下文。 */
  @Test
  void pricesAssistantWithoutTurnContextByItsOwnModel() {
    stubModel("provider-a", "model-a", pricing(BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ZERO));

    Map<UUID, HarnessUsageCostDTO> costs =
        service.project(
            List.of(
                root(settings("provider-b", "model-b")),
                user(USER_A_ID, ROOT_ID),
                assistant(
                    ASSISTANT_A_ID,
                    USER_A_ID,
                    MODEL_A,
                    new ModelUsage(1_000_000, 0, 0, 0, Map.of(), 0L, 1_000_000L))));

    assertEquals(1, costs.size());
    assertEquals("1", costs.get(ASSISTANT_A_ID).getAmount());
    assertFalse(costs.get(ASSISTANT_A_ID).isEstimated());
    verify(modelRepository).getById(OWNER_ID, modelId("model-a"));
    verifyNoMoreInteractions(modelRepository);
  }

  @Test
  void doesNotPriceMatchingLogicalNames() {
    stubModel("provider-a", "model-a", pricing(BigDecimal.ONE, BigDecimal.ZERO, BigDecimal.ZERO));
    stubModel(
        "member-provider", "member-a", pricing(BigDecimal.ONE, BigDecimal.ZERO, BigDecimal.ZERO));
    Map<UUID, HarnessUsageCostDTO> costs =
        service.project(
            List.of(
                turnStart(TURN_A_ID, ROOT_ID, settings("provider-a", "model-a")),
                assistant(
                    ASSISTANT_A_ID,
                    TURN_A_ID,
                    new ModelSelection("model-a", "default"),
                    oneMillionInputTokens()),
                turnStart(TURN_B_ID, ASSISTANT_A_ID, settings("group-provider", "model-group")),
                assistant(
                    ASSISTANT_B_ID,
                    TURN_B_ID,
                    new ModelSelection("member-a", "default"),
                    oneMillionInputTokens())));

    assertEquals(Map.of(), costs);
    verifyNoInteractions(modelRepository);
  }

  @Test
  void skipsForeignOwnersUnselectedAssetsAndGroupIdsBeforeLookup() {
    Entry single = turnStart(TURN_A_ID, ROOT_ID, settings("provider-a", "model-a"));
    Entry group = turnStart(TURN_B_ID, ROOT_ID, settings("group-provider", "model-group"));
    ModelSelection foreign = executionModel(new UUID(0L, 92L), "model-a");
    ModelSelection groupId = executionModel(OWNER_ID, "model-group");

    assertTrue(
        service
            .project(
                List.of(
                    single,
                    assistant(ASSISTANT_A_ID, TURN_A_ID, foreign, oneMillionInputTokens()),
                    assistant(ASSISTANT_B_ID, ASSISTANT_A_ID, MODEL_B, oneMillionInputTokens())))
            .isEmpty());
    assertTrue(
        service
            .project(
                List.of(
                    group,
                    assistant(ASSISTANT_A_ID, TURN_B_ID, groupId, oneMillionInputTokens()),
                    assistant(ASSISTANT_B_ID, ASSISTANT_A_ID, MODEL_A, oneMillionInputTokens())))
            .isEmpty());
    verify(modelRepository, times(4)).getById(any(), any());
  }

  @Test
  void cachesMissingModelsWithinOneProjection() {
    List<Entry> entries =
        List.of(
            turnStart(TURN_A_ID, ROOT_ID, settings("provider-a", "model-a")),
            assistant(ASSISTANT_A_ID, TURN_A_ID, MODEL_A, oneMillionInputTokens()),
            assistant(ASSISTANT_B_ID, ASSISTANT_A_ID, MODEL_A, oneMillionInputTokens()));

    assertTrue(service.project(entries).isEmpty());
    verify(modelRepository).getById(OWNER_ID, modelId("model-a"));
    verifyNoMoreInteractions(modelRepository);
  }

  /** 测试意图：同一模型的多条结果共用一次 catalog 读取——整棵 Entry tree 的投影成本与消息数无关，绝不能逐消息请求。 */
  @Test
  void readsEachModelAtMostOncePerProjection() {
    stubModel("provider-a", "model-a", pricing(BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ZERO));

    Map<UUID, HarnessUsageCostDTO> costs =
        service.project(
            List.of(
                root(settings("provider-a", "model-a")),
                turnStart(TURN_A_ID, ROOT_ID, settings("provider-a", "model-a")),
                user(USER_A_ID, TURN_A_ID),
                assistant(
                    ASSISTANT_A_ID,
                    USER_A_ID,
                    MODEL_A,
                    new ModelUsage(1_000_000, 0, 0, 0, Map.of(), 0L, 1_000_000L)),
                user(USER_B_ID, ASSISTANT_A_ID),
                assistant(
                    ASSISTANT_B_ID,
                    USER_B_ID,
                    MODEL_A,
                    new ModelUsage(2_000_000, 0, 0, 0, Map.of(), 0L, 2_000_000L))));

    assertEquals("1", costs.get(ASSISTANT_A_ID).getAmount());
    assertFalse(costs.get(ASSISTANT_A_ID).isEstimated());
    assertEquals("2", costs.get(ASSISTANT_B_ID).getAmount());
    verify(modelRepository, times(1)).getById(OWNER_ID, modelId("model-a"));
    verifyNoMoreInteractions(modelRepository);
  }

  /**
   * 测试意图：投影只做精确十进制求和，绝不在读取侧定标或舍入；远小于 {@code 1e-12} 的微成本必须原样保留，不能被截断成 0 或补零成固定 小数位。展示层的最终定标（如最多 6
   * 位小数）由调用方在累加后决定。
   */
  @Test
  void preservesSubPicocentAmountsWithoutReadTimeRounding() {
    stubModel(
        "provider-a",
        "model-a",
        pricing(new BigDecimal("0.0000001"), BigDecimal.ZERO, BigDecimal.ZERO));

    Map<UUID, HarnessUsageCostDTO> costs =
        service.project(
            List.of(
                root(settings("provider-a", "model-a")),
                turnStart(TURN_A_ID, ROOT_ID, settings("provider-a", "model-a")),
                user(USER_A_ID, TURN_A_ID),
                assistant(
                    ASSISTANT_A_ID,
                    USER_A_ID,
                    MODEL_A,
                    new ModelUsage(1, 0, 0, 0, Map.of(), 0L, 1L))));

    String amount = costs.get(ASSISTANT_A_ID).getAmount();
    // 单价 1e-7 × 1 token ÷ 1e6 = 1e-13，精确文本必须保留全部有效位。
    assertEquals("0.0000000000001", amount);
    assertTrue(new BigDecimal(amount).signum() > 0, amount);
  }

  /** 内置 Turn 的成功输出 metadata 缺少实际执行型号属于数据损坏，必须失败而不是猜测或静默跳过。 */
  @Test
  void failsClosedWhenAssistantMetadataHasNoActualModel() {
    List<Entry> entries =
        List.of(
            turnStart(TURN_A_ID, ROOT_ID, settings("provider-a", "model-a")),
            user(USER_A_ID, TURN_A_ID),
            assistantWithoutModel(ASSISTANT_A_ID, USER_A_ID));

    IllegalStateException error =
        assertThrows(IllegalStateException.class, () -> service.project(entries));
    assertEquals(
        "assistant metadata is missing the actual model selection: entry=" + ASSISTANT_A_ID,
        error.getMessage());
    verifyNoInteractions(modelRepository);
  }

  /** Local 用量不带 Catalog 型号；无论切片是否包含回合起点，都不计价也不校验型号。 */
  @Test
  void neitherPricesNorRejectsLocalUsageWithOrWithoutItsTurnStart() {
    Entry localTurn =
        new Entry(
            TURN_A_ID,
            SESSION_ID,
            ROOT_ID,
            new TurnStartPayload(
                TurnStartReason.INPUT,
                LOCAL_SETTINGS,
                THREAD_ID,
                null,
                new TurnIdentity(
                    TURN_A_ID,
                    OWNER_ID,
                    new UUID(0L, 999L),
                    new TurnIdentity.AgentRef(LOCAL_SETTINGS.agentId(), OWNER_ID, "local"),
                    null,
                    List.of(),
                    ROOT_ID,
                    0)),
            NOW);
    Entry user = user(USER_A_ID, TURN_A_ID);
    Entry assistant = assistantWithoutModel(ASSISTANT_A_ID, USER_A_ID);

    assertTrue(service.project(List.of(localTurn, user, assistant)).isEmpty());
    assertTrue(service.project(List.of(user, assistant)).isEmpty());
    assertTrue(service.project(List.of(assistant)).isEmpty());
    EntryCurrentState state =
        new EntryCurrentState(assistant, assistant, localTurn, null, LOCAL_SETTINGS);
    assertTrue(service.project(new EntrySlice(USER_A_ID, List.of(assistant)), state).isEmpty());
    Entry nativeResult =
        new Entry(
            ASSISTANT_A_ID,
            SESSION_ID,
            USER_A_ID,
            new MessagePayload(
                new AgentMessage(
                    AgentMessageRole.ASSISTANT, List.of(new TextMessageContent("native"))),
                new AssistantMessageMetadata(
                    GenerationStopReason.COMPLETE,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    new NativeStepMetadata(
                        "pi",
                        null,
                        null,
                        null,
                        null,
                        new BigDecimal("0.0123456789"),
                        "USD",
                        false,
                        false)),
                null),
            NOW);
    var nativeCost = service.project(List.of(localTurn, user, nativeResult)).get(ASSISTANT_A_ID);
    assertEquals("0.0123456789", nativeCost.getAmount());
    assertEquals("USD", nativeCost.getCurrency());
    assertTrue(nativeCost.isEstimated());
    var nativeWithoutTurn = service.project(List.of(user, nativeResult)).get(ASSISTANT_A_ID);
    assertEquals("0.0123456789", nativeWithoutTurn.getAmount());
    assertTrue(nativeWithoutTurn.isEstimated());
    Entry unknownCost =
        new Entry(
            ASSISTANT_B_ID,
            SESSION_ID,
            USER_A_ID,
            new MessagePayload(
                new AgentMessage(
                    AgentMessageRole.ASSISTANT, List.of(new TextMessageContent("unknown"))),
                new AssistantMessageMetadata(
                    GenerationStopReason.COMPLETE,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    new NativeStepMetadata("pi", null, null, null, null, null, null, false, false)),
                null),
            NOW);
    assertTrue(service.project(List.of(localTurn, user, unknownCost)).isEmpty());
    verifyNoInteractions(modelRepository);
  }

  /** Compaction 的 metadata 同样必须记录实际型号，不能通过 Turn 设置猜测。 */
  @Test
  void rejectsCompactionMetadataWithoutActualModel() {
    List<Entry> entries =
        List.of(
            root(settings("provider-a", "model-a")),
            compactionTurnStart(TURN_A_ID, ROOT_ID),
            compactionResult(
                ASSISTANT_A_ID, TURN_A_ID, null, new ModelUsage(1, 0, 0, 0, Map.of(), 0L, 1L)));

    IllegalStateException error =
        assertThrows(IllegalStateException.class, () -> service.project(entries));
    assertEquals(
        "assistant metadata is missing the actual model selection: entry=" + ASSISTANT_A_ID,
        error.getMessage());
    verifyNoInteractions(modelRepository);
  }

  /** 测试意图：catalog 定义本身非法属于数据损坏，照常抛出而不是静默把该 Entry 降级为「未计价」。 */
  @Test
  void propagatesMalformedCatalogConfigInsteadOfUnpricingTheEntry() {
    Model broken =
        Model.builder()
            .id(modelId("model-a"))
            .ownerUserId(OWNER_ID)
            .kind(ModelKind.MODEL)
            .providerName("provider-a")
            .name("model-a")
            .configJson("{}")
            .build();
    when(modelRepository.getById(OWNER_ID, modelId("model-a"))).thenReturn(broken);

    List<Entry> entries =
        List.of(
            root(settings("provider-a", "model-a")),
            turnStart(TURN_A_ID, ROOT_ID, settings("provider-a", "model-a")),
            user(USER_A_ID, TURN_A_ID),
            assistant(
                ASSISTANT_A_ID,
                USER_A_ID,
                MODEL_A,
                new ModelUsage(1_000_000, 0, 0, 0, Map.of(), 0L, 1_000_000L)));

    IllegalArgumentException error =
        assertThrows(IllegalArgumentException.class, () -> service.project(entries));
    assertTrue(error.getMessage().startsWith("invalid agent model"), error.getMessage());
  }

  /** Pricing rules derive the current cost from durable usage facts. */
  @Test
  void projectsRulePricingFromUsageFacts() {
    ModelPricingDTO pricing = pricing(BigDecimal.ONE, BigDecimal.ZERO, BigDecimal.ZERO);
    ModelPricingRuleDTO range = new ModelPricingRuleDTO();
    range.setType("input_token_range");
    range.setMinInputTokens(0);
    range.setInput(new BigDecimal("2"));
    pricing.setRules(List.of(range));
    pricing.setChanges(List.of());
    stubModel("provider-a", "model-a", pricing);

    ModelUsage usage = new ModelUsage(1_000_000, 0, 0, 0, Map.of(), null, null);
    Entry assistant = assistantWithPricing(new UUID(0L, 20L), USER_A_ID, usage);

    Map<UUID, HarnessUsageCostDTO> costs =
        service.project(
            List.of(
                root(settings("provider-a", "model-a")),
                turnStart(TURN_A_ID, ROOT_ID, settings("provider-a", "model-a")),
                assistant));

    assertEquals("2", costs.get(assistant.id()).getAmount());
  }

  /** 实时增量在回合中途开始：用 head 处未关闭回合已接受的身份计价，结果与完整读取一致。 */
  @Test
  void pricesIncrementalAssistantUsingOpenTurn() {
    stubModel("provider-a", "model-a", pricing(BigDecimal.ONE, BigDecimal.ZERO, BigDecimal.ZERO));
    BranchSettings settings = settings("provider-a", "model-a");
    Entry start = turnStart(TURN_A_ID, ROOT_ID, settings);
    Entry assistant = assistant(ASSISTANT_A_ID, USER_A_ID, MODEL_A, oneMillionInputTokens());
    EntrySlice full =
        new EntrySlice(null, List.of(root(settings), start, user(USER_A_ID, TURN_A_ID), assistant));
    EntrySlice delta = new EntrySlice(USER_A_ID, List.of(assistant));

    EntryCurrentState state = new EntryCurrentState(assistant, assistant, start, null, settings);
    Map<UUID, HarnessUsageCostDTO> fullCosts = service.project(full, state);
    assertEquals("1", fullCosts.get(ASSISTANT_A_ID).getAmount());
    assertEquals(fullCosts, service.project(delta, state));
  }

  /** 增量以该回合的 TURN_END 结束：用 TURN_END 引用的回合身份计价。 */
  @Test
  void pricesIncrementalAssistantUsingTurnReferencedByEnd() {
    stubModel("provider-a", "model-a", pricing(BigDecimal.ONE, BigDecimal.ZERO, BigDecimal.ZERO));
    Entry assistant = assistant(ASSISTANT_A_ID, USER_A_ID, MODEL_A, oneMillionInputTokens());
    Entry end = turnEnd(TURN_END_A_ID, ASSISTANT_A_ID, TURN_A_ID);
    BranchSettings settings = settings("provider-a", "model-a");
    Entry start = turnStart(TURN_A_ID, ROOT_ID, settings);
    EntryCurrentState state = new EntryCurrentState(end, end, null, start, settings);
    EntrySlice delta = new EntrySlice(USER_A_ID, List.of(assistant, end));
    HarnessUsageCostDTO expected = new HarnessUsageCostDTO();
    expected.setCurrency("USD");
    expected.setAmount("1");

    assertEquals(Map.of(ASSISTANT_A_ID, expected), service.project(delta, state));
  }

  /** 增量跨回合时，前一回合与当前回合的回复都按各自保存的实际模型计价。 */
  @Test
  void pricesEarlierClosedTurnEntriesInCrossTurnIncrementalSliceByOwnMetadata() {
    stubModel("provider-a", "model-a", pricing(BigDecimal.ONE, BigDecimal.ZERO, BigDecimal.ZERO));
    BranchSettings settings = settings("provider-a", "model-a");
    Entry assistantA = assistant(ASSISTANT_A_ID, USER_A_ID, MODEL_A, oneMillionInputTokens());
    Entry endA = turnEnd(TURN_END_A_ID, ASSISTANT_A_ID, TURN_A_ID);
    Entry startB = turnStart(TURN_B_ID, TURN_END_A_ID, settings);
    Entry assistantB = assistant(ASSISTANT_B_ID, USER_B_ID, MODEL_A, oneMillionInputTokens());
    EntrySlice delta =
        new EntrySlice(
            USER_A_ID, List.of(assistantA, endA, startB, user(USER_B_ID, TURN_B_ID), assistantB));
    EntryCurrentState state = new EntryCurrentState(assistantB, assistantB, startB, null, settings);

    Map<UUID, HarnessUsageCostDTO> costs = service.project(delta, state);
    assertEquals(2, costs.size());
    assertEquals("1", costs.get(ASSISTANT_A_ID).getAmount());
    assertEquals("1", costs.get(ASSISTANT_B_ID).getAmount());
  }

  private static ModelUsage oneMillionInputTokens() {
    return new ModelUsage(1_000_000, 0, 0, 0, Map.of(), 0L, 1_000_000L);
  }

  private static Entry turnEnd(UUID id, UUID parentEntryId, UUID turnStartId) {
    return new Entry(
        id,
        SESSION_ID,
        parentEntryId,
        new TurnEndPayload(turnStartId, TurnEndOutcome.COMPLETED, false, null, null),
        NOW);
  }

  private static Entry assistantWithPricing(UUID id, UUID parentEntryId, ModelUsage usage) {
    return new Entry(
        id,
        SESSION_ID,
        parentEntryId,
        new MessagePayload(
            new AgentMessage(AgentMessageRole.ASSISTANT, List.of(new TextMessageContent("hi"))),
            new AssistantMessageMetadata(
                GenerationStopReason.COMPLETE, usage, null, MODEL_A, NOW, null, null, null),
            null),
        NOW);
  }

  private void stubModel(String providerName, String modelName, ModelPricingDTO pricing) {
    Model model =
        Model.builder()
            .id(modelId(modelName))
            .ownerUserId(OWNER_ID)
            .kind(ModelKind.MODEL)
            .providerName(providerName)
            .name(modelName)
            .configJson(configParser.encode(config(pricing)))
            .build();
    when(modelRepository.getById(OWNER_ID, modelId(modelName))).thenReturn(model);
  }

  private static ModelPricingDTO pricing(
      BigDecimal inputPerMillionTokens,
      BigDecimal outputPerMillionTokens,
      BigDecimal cacheReadPerMillionTokens) {
    ModelPricingDTO pricing = new ModelPricingDTO();
    ModelRateSetDTO base = new ModelRateSetDTO();
    base.setInput(inputPerMillionTokens);
    base.setOutput(outputPerMillionTokens);
    base.setCacheRead(cacheReadPerMillionTokens);
    base.setCacheWrite(BigDecimal.ZERO);
    base.setCacheWriteByTtl(Map.of());
    base.setReasoning(null);
    pricing.setBase(base);
    pricing.setRules(List.of());
    pricing.setChanges(List.of());
    return pricing;
  }

  private static ModelConfigDTO config(ModelPricingDTO pricing) {
    ModelConfigDTO config = new ModelConfigDTO();
    ModelLimitDTO limit = new ModelLimitDTO();
    limit.setContext(32768);
    limit.setOutput(4096);
    config.setLimit(limit);

    ModelAbilitiesDTO abilities = new ModelAbilitiesDTO();
    abilities.setTools(true);
    abilities.setReasoning(false);
    abilities.setInputModalities(List.of(ModelInputModality.TEXT));
    config.setAbilities(abilities);

    ModelVariantDTO variant = new ModelVariantDTO();
    variant.setId("default");
    variant.setPromptCacheRetention(PromptCacheRetention.NONE);
    config.setVariants(List.of(variant));
    config.setDefaultVariant("default");
    config.setPricing(pricing);
    return config;
  }

  private static BranchSettings settings(String providerName, String modelName) {
    return new BranchSettings(
        UUID.nameUUIDFromBytes("assistant".getBytes(StandardCharsets.UTF_8)),
        BuiltinExecution.of(modelId(modelName), "default"));
  }

  private static Entry root(BranchSettings settings) {
    return new Entry(ROOT_ID, SESSION_ID, null, new RootPayload(settings), NOW);
  }

  /** COMPACTION Turn：settings 仍是用户所选 model，实际调用型号由当前 Agent 的模型决定。 */
  private static Entry compactionTurnStart(UUID id, UUID parentEntryId) {
    return new Entry(
        id,
        SESSION_ID,
        parentEntryId,
        new TurnStartPayload(
            TurnStartReason.COMPACTION,
            settings("provider-a", "model-a"),
            THREAD_ID,
            new CompactionStart(
                CompactionMode.SUMMARY,
                CompactionTrigger.THRESHOLD,
                1024L,
                ROOT_ID,
                new UUID(0L, 50L),
                new UUID(0L, 51L)),
            turnIdentity(settings("provider-a", "model-b"))),
        NOW);
  }

  private static Entry turnStart(UUID id, UUID parentEntryId, BranchSettings settings) {
    return new Entry(
        id,
        SESSION_ID,
        parentEntryId,
        new TurnStartPayload(
            TurnStartReason.INPUT, settings, THREAD_ID, null, turnIdentity(settings)),
        NOW);
  }

  private static TurnIdentity turnIdentity(BranchSettings settings) {
    TurnIdentity.AgentRef agent =
        new TurnIdentity.AgentRef(settings.agentId(), OWNER_ID, "builtin");
    return new TurnIdentity(
        TURN_A_ID, OWNER_ID, new UUID(0L, 999L), agent, null, List.of(), ROOT_ID, 0);
  }

  private static ModelSelection executionModel(UUID owner, String name) {
    return new ModelSelection(new FrozenModelIdentity(owner, modelId(name)).encode(), "default");
  }

  private static UUID modelId(String name) {
    return UUID.nameUUIDFromBytes(name.getBytes(StandardCharsets.UTF_8));
  }

  private static Entry user(UUID id, UUID parentEntryId) {
    return new Entry(
        id,
        SESSION_ID,
        parentEntryId,
        new MessagePayload(
            new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent("hello"))),
            null,
            null),
        NOW);
  }

  private static Entry assistant(
      UUID id, UUID parentEntryId, ModelSelection model, ModelUsage usage) {
    return new Entry(
        id,
        SESSION_ID,
        parentEntryId,
        new MessagePayload(
            new AgentMessage(AgentMessageRole.ASSISTANT, List.of(new TextMessageContent("hi"))),
            new AssistantMessageMetadata(
                GenerationStopReason.COMPLETE, usage, null, model, NOW, null),
            null),
        NOW);
  }

  private static Entry assistantWithoutModel(UUID id, UUID parentEntryId) {
    return new Entry(
        id,
        SESSION_ID,
        parentEntryId,
        new MessagePayload(
            new AgentMessage(AgentMessageRole.ASSISTANT, List.of(new TextMessageContent("hi"))),
            new AssistantMessageMetadata(
                GenerationStopReason.COMPLETE, new ModelUsage(1, 0, 0, 0, Map.of(), 0L, 1L), null),
            null),
        NOW);
  }

  /** COMPACTION 结果 Entry：真实模型输出携带 canonical metadata；纯摘要 usage 为 null。 */
  private static Entry compactionResult(
      UUID id, UUID parentEntryId, ModelSelection model, ModelUsage usage) {
    return new Entry(
        id,
        SESSION_ID,
        parentEntryId,
        new CompactionPayload(
            "compacted summary",
            usage == null
                ? null
                : new AssistantMessageMetadata(
                    GenerationStopReason.COMPLETE, usage, null, model, NOW, null)),
        NOW);
  }
}
