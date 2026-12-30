package fun.fengwk.kkstudio.web.runtime;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.findJoin;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.loadCommandsByThread;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.projectJoinReceipt;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.requireJoin;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.requireJoinReceipt;
import static fun.fengwk.kkstudio.web.WebTestIds.nextId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

import fun.fengwk.kkstudio.chatspace.ChatSpaceService;
import fun.fengwk.kkstudio.chatspace.ChatSpaceSessionCreation;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceSessionCreateDTO;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.OpeningTurn;
import fun.fengwk.kkstudio.harness.api.StopResult;
import fun.fengwk.kkstudio.harness.api.TurnCommand;
import fun.fengwk.kkstudio.harness.api.TurnStopCommand;
import fun.fengwk.kkstudio.harness.api.command.CommandKeyKind;
import fun.fengwk.kkstudio.harness.api.command.NotificationCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandState;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandType;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.AssistantErrorPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.NotificationKind;
import fun.fengwk.kkstudio.harness.api.history.NotificationPayload;
import fun.fengwk.kkstudio.harness.api.history.NotificationText;
import fun.fengwk.kkstudio.harness.api.history.StopPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.job.JobCancelReason;
import fun.fengwk.kkstudio.harness.api.job.JobSource;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;
import fun.fengwk.kkstudio.harness.api.join.JoinDelivery;
import fun.fengwk.kkstudio.harness.api.join.SubagentTaskReceipt;
import fun.fengwk.kkstudio.harness.api.join.SubagentTaskRejectedException;
import fun.fengwk.kkstudio.harness.api.join.SubagentTaskRequest;
import fun.fengwk.kkstudio.harness.api.join.SubagentTaskStart;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoin;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoinOutcome;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoinReceipt;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageContent;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolCallMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolResultMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.StopCommand;
import fun.fengwk.kkstudio.harness.api.thread.StoppedThreadReceipt;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadRuntimeStatus;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinWorkType;
import fun.fengwk.kkstudio.harness.builtin.processor.ModelProcessor;
import fun.fengwk.kkstudio.harness.codec.ThreadCommandPayloadJsonCodec;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.join.ThreadJoinCompletion;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessor;
import fun.fengwk.kkstudio.harness.runtime.processor.ToolProcessor;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TurnControlCommands;
import fun.fengwk.kkstudio.harness.runtime.thread.ThreadInputDemand;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.harness.tool.ToolCall;
import fun.fengwk.kkstudio.harness.tool.builtin.subagent.SubagentRunner;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentAccessQuery;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentAccessQuery.Edge;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntime;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntimeReader;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentService;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentUpdateDTO;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.HostAgentContext;
import fun.fengwk.kkstudio.platform.events.PostCommitDispatcher;
import fun.fengwk.kkstudio.platform.harness.AgentRuntimeAdapter;
import fun.fengwk.kkstudio.platform.harness.access.HarnessTurnAuthorization;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.harness.dispatch.HarnessWorkDispatcher;
import fun.fengwk.kkstudio.platform.harness.dispatch.HarnessWorkDispatcherConfig;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessUserMessageContentDTO;
import fun.fengwk.kkstudio.platform.harness.response.HarnessResponseCatalog;
import fun.fengwk.kkstudio.platform.harness.response.HarnessRuntimeResponseMapper;
import fun.fengwk.kkstudio.platform.harness.store.HarnessExecutionEligibility;
import fun.fengwk.kkstudio.platform.harness.task.HarnessExecutionEligibilitySweep;
import fun.fengwk.kkstudio.platform.orchestration.relay.SkillRelay;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsService;
import fun.fengwk.kkstudio.platform.settings.dto.SystemSettingsUpdateDTO;
import fun.fengwk.kkstudio.web.WebPostgresTestSupport;

import javax.xml.parsers.DocumentBuilderFactory;

import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * 异步执行树（thread join）在真实 PostgreSQL + 真实 Runtime + 真实 dispatcher/processor 上的端到端集成测试。
 *
 * <p>测试意图：把只有真实事务、真实 advisory 锁、真实 work 调度与真实 Processor 才能证明的事情钉死在集成层。推进由 durable work 行驱动（{@link
 * HarnessWorkDispatcher} 从 {@code durable_work} claim 并交给真实 Processor），join 的首次 idle 匹配与父消息交付都在
 * Processor 的事务里完成。
 *
 * <ul>
 *   <li>配额是硬约束：并发接受共享同一份持久额度事实，越限者整体回滚，绝不留悬挂 Session/Thread/Command/Join；
 *   <li>父暂停 + 恢复：显式 stop 的父只保存已匹配 receipt，绝不唤醒；父真实接受新输入时原子交付旧结果且恰好一次；
 *   <li>并发重复接受：同一 invocation 的并发接受只有一次真正写入，另一侧按既有 command 幂等键重放；
 *   <li>重启无 NOTIFY：接受阶段没有任何调度器在跑，durable work 行是唯一恢复面，调度器启动后自行读取并推进；
 *   <li>首 idle 固定结果：receipt 一旦匹配就冻结在 {@code terminalEntryId}，子执行后续历史绝不改写它；
 *   <li>忙子 resume：向仍在执行（已有未消费命令）的子追加源 prompt 立即被接受，并在真正下一次 Idle 结算；
 *   <li>三层执行树：结果沿不可变 parent 链逐级传递，每级都把下一级的报告带回自己的报告里，父级状态只由自身 durable 执行控制与本地投影表达。
 * </ul>
 *
 * <p>调度隔离：每个用例自持一个真实 {@link HarnessWorkDispatcher} 实例与私有 executor，并在用例结束时停止，因此没有任何用例依赖
 * 其它用例的执行顺序或共享调度状态（测试上下文里生产 dispatcher 由 {@code workers-enabled=false} 保持关闭）。回显模型不产生 tool
 * call，父执行因而绝不会重复委派，用例的树形状完全由测试显式构造。
 *
 * <p>唯一被替换的外部依赖是真实模型：{@link EchoModelGateway} 把最后一条 USER 消息原样回显，因此每个 turn 的产出确定且能证明结果沿树传递。
 * 其余全部是产品路径。等待一律是有界轮询 + 明确超时，不使用固定 sleep。
 *
 * <p>每个用例结束后关闭自己的上下文：dispatcher executor 收尾不等于 Model 执行线程与退出确认事务已经结束。由 Spring 关闭 processor、等待其
 * execution executor 与其它数据库后台任务退出后，下一用例才允许重建共享 Schema。
 */
@Import(ThreadJoinDelegationPostgresIntegrationTest.EchoModelGatewayConfiguration.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class ThreadJoinDelegationPostgresIntegrationTest extends WebPostgresTestSupport {

  private Long unplacedSpaceId;
  private final Map<Long, Long> childCandidates = new ConcurrentHashMap<>();

  private static final int MAX_DEPTH = 3;

  private static final int MAX_CONCURRENT_CHILDREN = 2;

  private static final int MAX_CONCURRENT_THREADS = 8;

  /** 有界等待上界：链路本身只需数秒，超时说明状态机没有收敛。 */
  private static final long AWAIT_SECONDS = 60;

  @Autowired private SystemSettingsService systemSettings;
  @Autowired private SubagentRunner productionRunner;
  @Autowired private EchoModelGateway echoGateway;
  @Autowired private ChatSpaceSessionCreation sessionCreation;
  @Autowired private EnvironmentHostQueries hostQueries;
  @Autowired private HarnessRuntime runtime;
  @Autowired private HarnessExecutionEligibility eligibility;
  @Autowired private HarnessStore store;
  @Autowired private ThreadProcessor threadProcessor;
  @Autowired private ModelProcessor modelProcessor;
  @Autowired private ToolProcessor toolProcessor;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private AgentAccessQuery agentAccess;
  @Autowired private PostCommitDispatcher postCommitDispatcher;
  @Autowired private AgentRuntimeReader agentSnapshots;
  @Autowired private HarnessTurnAuthorization turnAuthorization;
  @Autowired private AgentService agents;
  @Autowired private ChatSpaceService chatSpaces;
  @Autowired private PlatformTransactionManager transactionManager;
  private AgentRuntime frozenAgent;

  @BeforeEach
  void freezeFixtureAgent() {
    Long agentId =
        jdbc.queryForObject(
            "select id from agent where owner_user_id=1 and name='default-assistant'", Long.class);
    frozenAgent =
        new TransactionTemplate(transactionManager)
            .execute(status -> agentSnapshots.resolve(agentId, null));
    unplacedSpaceId = chatSpaces.create(frozenAgent.ownerId(), "join-fixture").id();
  }

  private final List<HarnessWorkDispatcher> testDispatchers = new ArrayList<>();

  /** 用例自持 executor：与 dispatcher 一起在用例结束时停掉，绝不让后台线程跨用例继续改动数据库。 */
  private final List<ExecutorService> testExecutors = new ArrayList<>();

  /**
   * 收紧 dispatcher 的 periodic poll：测试不依赖通知链路，只要 durable work 存在就应快速收敛。
   *
   * <p>该属性同时让本类使用独立 Spring 上下文，本类启动的都是自持 dispatcher，不影响其它测试类。
   */
  @DynamicPropertySource
  static void tightenDispatcherPoll(DynamicPropertyRegistry registry) {
    registry.add("kk-studio.harness.dispatcher.poll-interval", () -> "100ms");
  }

  /** 用回显模型替代真实 Provider：见 {@link EchoModelGateway}。 */
  static class EchoModelGatewayConfiguration {
    @Bean
    @Primary
    SkillRelay testSkillRelay() {
      return mock(SkillRelay.class);
    }

    @Bean
    @Primary
    EnvironmentHostQueries controlledHostQueries() {
      return mock(EnvironmentHostQueries.class);
    }

    @Bean
    @Primary
    EchoModelGateway echoModelGateway() {
      return new EchoModelGateway();
    }
  }

  /**
   * 用例结束必须让调度完全静默：先停止 dispatcher，再关闭并等待其私有 executor 退出，避免残留后台事务与下一个用例的 schema reset 互相
   * 等待（dispatcher.stop 本身不中断已接受的 Processor task）。
   */
  @AfterEach
  void stopTestDispatchers() throws InterruptedException {
    for (HarnessWorkDispatcher dispatcher : testDispatchers) {
      dispatcher.stop();
    }
    testDispatchers.clear();
    for (ExecutorService executor : testExecutors) {
      executor.shutdownNow();
    }
    for (ExecutorService executor : testExecutors) {
      if (!executor.awaitTermination(30, TimeUnit.SECONDS)) {
        throw new IllegalStateException("test executor did not terminate: " + executor);
      }
    }
    testExecutors.clear();
  }

  private enum DelegationRevocation {
    REMOVE_EDGE,
    LOST_REGRANT,
    REMOVE_AND_REGRANT,
    DELETE_PARENT
  }

  @Test
  void delegationEpochsExcludeShortcutsAndUnrelatedChildren() {
    Long owner = frozenAgent.ownerId();
    Long leaf = agents.createAgent(owner, builtinAgent("edge-leaf", List.of())).getId();
    Long other = agents.createAgent(owner, builtinAgent("edge-other", List.of())).getId();
    Long middle = agents.createAgent(owner, builtinAgent("edge-middle", List.of(leaf))).getId();
    Long root =
        agents.createAgent(owner, builtinAgent("edge-root", List.of(middle, leaf, other))).getId();
    Edge first = new Edge(root, middle);
    Edge second = new Edge(middle, leaf);

    assertEquals(
        Map.of(first, delegationEpoch(first), second, delegationEpoch(second)),
        agentAccess.delegationEpochs(Set.of(first, second)));
  }

  private long delegationEpoch(Edge edge) {
    return jdbc.queryForObject(
        "select authorization_epoch from agent_subagent where agent_id = ? and subagent_id = ?",
        Long.class,
        edge.parent(),
        edge.child());
  }

  // Revoking a parent delegation stops its affected subtree without reviving it on regrant.
  @ParameterizedTest
  @EnumSource(DelegationRevocation.class)
  void delegationRevocationStopsOnlyAffectedWorkAndRegrantDoesNotReviveIt(
      DelegationRevocation revocation) throws InterruptedException {
    Long ownerId = frozenAgent.ownerId();
    AgentDTO grandchildAgent =
        agents.createAgent(ownerId, builtinAgent("revoked-grandchild", List.of()));
    AgentDTO childAgent =
        agents.createAgent(
            ownerId, builtinAgent("revoked-child", List.of(grandchildAgent.getId())));
    AgentDTO parentAgent =
        agents.createAgent(ownerId, builtinAgent("delegation-parent", List.of(childAgent.getId())));
    AgentDTO unrelatedAgent = agents.createAgent(ownerId, builtinAgent("unrelated", List.of()));
    AgentRuntime parentSnapshot = resolveAgent(parentAgent.getId());
    AgentRuntime childSnapshot = resolveAgent(childAgent.getId());
    AgentRuntime grandchildSnapshot = resolveAgent(grandchildAgent.getId());
    AgentRuntime unrelatedSnapshot = resolveAgent(unrelatedAgent.getId());

    ChatSpaceService.Space space = chatSpaces.create(ownerId, "delegation-revocation-test");
    Long environmentId = nextId();
    jdbc.update(
        """
        insert into environment (id, owner_user_id, name, registration_token_hash, config)
        values (?, ?, ?, repeat('a', 64), '{}'::jsonb)
        """,
        environmentId,
        ownerId,
        "delegation-revocation-" + environmentId);

    Long parentThreadId = nextId();
    Long parentSessionId = nextId();
    acceptPlacedRootSession(
        parentSessionId,
        parentThreadId,
        parentSnapshot,
        space.id(),
        environmentId,
        0,
        "parent work");
    Long unrelatedThreadId = nextId();
    Long unrelatedSessionId = nextId();
    acceptPlacedRootSession(
        unrelatedSessionId,
        unrelatedThreadId,
        unrelatedSnapshot,
        space.id(),
        environmentId,
        1,
        "unrelated work");

    Long invocationId = nextId();
    Long childThreadId = childThreadId(invocationId);
    TurnIdentity parentTurn = placedTurnIdentity(parentThreadId, parentSnapshot);
    lockDelegation(parentThreadId, parentTurn, childAgent.getId());
    startPlacedChild(parentThreadId, invocationId, childSnapshot, parentTurn);
    TurnIdentity childIdentity =
        ((UserMessageCommandPayload) commandsOf(childThreadId).getFirst().payload()).identity();
    Long grandchildInvocationId = nextId();
    Long grandchildThreadId = childThreadId(grandchildInvocationId);
    lockDelegation(parentThreadId, childIdentity, grandchildAgent.getId());
    startPlacedChild(childThreadId, grandchildInvocationId, grandchildSnapshot, childIdentity);
    assertEquals(ThreadExecutionControl.RUNNABLE, threadState(parentThreadId).executionControl());
    assertEquals(ThreadExecutionControl.RUNNABLE, threadState(childThreadId).executionControl());
    assertEquals(
        ThreadExecutionControl.RUNNABLE, threadState(grandchildThreadId).executionControl());
    assertEquals(
        ThreadExecutionControl.RUNNABLE, threadState(unrelatedThreadId).executionControl());

    Long restoredChild = null;
    switch (revocation) {
      case LOST_REGRANT -> {
        postCommitDispatcher.stop();
        try {
          var removed =
              agents.updateAgent(
                  ownerId,
                  parentAgent.getId(),
                  builtinAgentUpdate(parentAgent.getVersion(), List.of()));
          agents.updateAgent(
              ownerId,
              parentAgent.getId(),
              builtinAgentUpdate(removed.getVersion(), List.of(childAgent.getId())));
        } finally {
          postCommitDispatcher.start();
        }
        assertTrue(eligibility.revoked(childIdentity));
        assertFalse(eligibility.revoked(parentTurn));
        assertThrows(
            DomainException.class,
            () -> lockDelegation(parentThreadId, childIdentity, grandchildAgent.getId()));
        lockDelegation(parentThreadId, parentTurn, childAgent.getId());
        Long invocation = nextId();
        startPlacedChild(parentThreadId, invocation, childSnapshot, parentTurn);
        restoredChild = childThreadId(invocation);
        new HarnessExecutionEligibilitySweep(runtime, eligibility).sweep();
      }
      case REMOVE_AND_REGRANT -> restoredChild =
          acceptChildBeforeDelayedRevocation(parentAgent, childSnapshot, space.id(), environmentId);
      case REMOVE_EDGE -> agents.updateAgent(
          ownerId, parentAgent.getId(), builtinAgentUpdate(parentAgent.getVersion(), List.of()));
      case DELETE_PARENT -> agents.deleteAgent(
          ownerId, parentAgent.getId(), parentAgent.getVersion());
    }

    boolean stopParent = revocation == DelegationRevocation.DELETE_PARENT;
    awaitTrue(
        () ->
            (!stopParent
                    || threadState(parentThreadId).executionControl()
                        == ThreadExecutionControl.STOPPED)
                && threadState(childThreadId).executionControl() == ThreadExecutionControl.STOPPED
                && threadState(grandchildThreadId).executionControl()
                    == ThreadExecutionControl.STOPPED,
        "delegation revocation to stop affected threads");
    assertEquals(
        stopParent ? ThreadExecutionControl.STOPPED : ThreadExecutionControl.RUNNABLE,
        threadState(parentThreadId).executionControl());
    assertEquals(
        ThreadExecutionControl.STOPPED,
        threadState(childThreadId).executionControl(),
        "the delegated child must stop even though its command was only queued");
    assertEquals(
        ThreadExecutionControl.STOPPED,
        threadState(grandchildThreadId).executionControl(),
        "the revoked child’s derived subtree must stop with it");
    assertEquals(
        ThreadExecutionControl.RUNNABLE,
        threadState(unrelatedThreadId).executionControl(),
        "another root in the same placed ChatSpace is unrelated");
    Long childHead = headEntryId(childThreadId);
    assertRevokedBoundary(childThreadId);
    Long grandchildHead = headEntryId(grandchildThreadId);
    assertRevokedBoundary(grandchildThreadId);
    assertEquals(ThreadCommandState.CANCELLED, commandsOf(childThreadId).getFirst().state());
    assertEquals(ThreadCommandState.CANCELLED, commandsOf(grandchildThreadId).getFirst().state());
    assertEquals(
        stopParent ? ThreadCommandState.CANCELLED : ThreadCommandState.QUEUED,
        commandsOf(parentThreadId).getFirst().state());
    assertTrue(
        commandsOf(unrelatedThreadId).stream()
            .anyMatch(command -> command.state() == ThreadCommandState.QUEUED));
    assertEquals(!stopParent, hasWork(WorkTargetType.THREAD, parentThreadId));
    assertTrue(hasWork(WorkTargetType.THREAD, unrelatedThreadId));
    assertFalse(hasWork(WorkTargetType.THREAD, childThreadId));
    assertFalse(hasWork(WorkTargetType.THREAD, grandchildThreadId));

    if (revocation == DelegationRevocation.REMOVE_EDGE) {
      agents.updateAgent(
          ownerId,
          parentAgent.getId(),
          builtinAgentUpdate(parentAgent.getVersion() + 1, List.of(childAgent.getId())));
    }
    assertEquals(ThreadExecutionControl.STOPPED, threadState(childThreadId).executionControl());
    assertEquals(childHead, headEntryId(childThreadId));
    assertEquals(ThreadCommandState.CANCELLED, commandsOf(childThreadId).getFirst().state());
    assertEquals(
        ThreadExecutionControl.STOPPED, threadState(grandchildThreadId).executionControl());
    assertEquals(grandchildHead, headEntryId(grandchildThreadId));
    assertEquals(ThreadCommandState.CANCELLED, commandsOf(grandchildThreadId).getFirst().state());
    if (restoredChild != null) {
      assertEquals(ThreadExecutionControl.RUNNABLE, threadState(restoredChild).executionControl());
      assertEquals(ThreadCommandState.QUEUED, commandsOf(restoredChild).getFirst().state());
      assertTrue(hasWork(WorkTargetType.THREAD, restoredChild));
    }
  }

  // Hold the real dispatcher until the restored edge admits a child of a fresh root.
  private Long acceptChildBeforeDelayedRevocation(
      AgentDTO parent, AgentRuntime child, Long spaceId, Long environmentId)
      throws InterruptedException {
    Long owner = child.ownerId();
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch drained = new CountDownLatch(1);
    var release = new CompletableFuture<Void>();
    postCommitDispatcher.submit(
        "hold-delegation-revocation",
        () -> {
          entered.countDown();
          release.join();
        });
    Long invocation = nextId();
    try {
      assertTrue(entered.await(10, TimeUnit.SECONDS), "Dispatcher barrier did not start");
      var removed =
          agents.updateAgent(
              owner, parent.getId(), builtinAgentUpdate(parent.getVersion(), List.of()));
      agents.updateAgent(
          owner,
          parent.getId(),
          builtinAgentUpdate(removed.getVersion(), List.of(child.agentId())));
      AgentRuntime restoredParent = resolveAgent(parent.getId());
      Long root = nextId();
      acceptPlacedRootSession(
          nextId(), root, restoredParent, spaceId, environmentId, 2, "restored parent work");
      TurnIdentity parentTurn = placedTurnIdentity(root, restoredParent);
      lockDelegation(root, parentTurn, child.agentId());
      startPlacedChild(root, invocation, child, parentTurn);
      assertEquals(
          ThreadCommandState.QUEUED, commandsOf(childThreadId(invocation)).getFirst().state());
    } finally {
      postCommitDispatcher.submit("delegation-revocation-drained", drained::countDown);
      release.complete(null);
    }
    assertTrue(
        drained.await(10, TimeUnit.SECONDS), "Dispatcher did not drain delegation revocation");
    return childThreadId(invocation);
  }

  private void startPlacedChild(
      Long parentThreadId, Long invocationId, AgentRuntime child, TurnIdentity parent) {
    runtime.startSubagentTask(
        new SubagentTaskStart(
            new SubagentTaskRequest(
                invocationId,
                parentThreadId,
                "delegated work",
                "agent",
                null,
                "Agent execution",
                null,
                childThreadId(invocationId)),
            headEntryId(parentThreadId),
            child.agentId(),
            MAX_DEPTH,
            MAX_CONCURRENT_CHILDREN,
            MAX_CONCURRENT_THREADS,
            (thread, epoch) ->
                new UserMessageCommandPayload(
                    AgentMessage.user("delegated work"),
                    new TurnIdentity(
                        nextId(),
                        parent.actorId(),
                        parent.spaceId(),
                        AgentRuntimeAdapter.ref(child),
                        parent.placement(),
                        childDelegationPath(parent),
                        epoch),
                    new BranchSettings(child.agentId(), child.executionOverride()),
                    null)));
  }

  /**
   * 父停止语义：父本地 turn 未消费即显式 stop 必须写下 durable 停止边界并保持 {@code STOPPED}；有界停止传播到子执行后 join 完成首次匹配并 冻结
   * receipt，父已停止因此不排队、不唤醒、不遗留 Work。停止边界是当前 head 路径上的祖先（历史可继续 append NOTIFICATION），不要求恰为当前
   * head；重放不产生第二次交付。
   */
  @Test
  void stoppedParentKeepsStoppedAndDeliversHeldReceiptOnlyOnNextInput() {
    Long parentThreadId = nextId();
    acceptRootSession(nextId(), parentThreadId, "coordinate the work");

    Long childSessionId = nextId();
    Long invocationId = nextId();
    Long childThreadId = childThreadId(invocationId);
    acceptChildSession(parentThreadId, invocationId, headEntryId(parentThreadId), "child work");

    // 父仍欠自己的 turn（本地有工作）：durable 执行控制是 RUNNABLE。
    assertEquals(ThreadExecutionControl.RUNNABLE, threadState(parentThreadId).executionControl());

    // 真实 idle Stop：父必须写下自己的 durable STOP 边界，而不是让子结果照常唤醒它。
    UUID stopRequestId = UUID.randomUUID();
    StopResult stop =
        runtime.stopTurn(
            TurnControlCommands.stop(
                runtime,
                new StopCommand(
                    parentThreadId, stopRequestId, threadState(parentThreadId).version())));
    assertFalse(stop.replayed());
    Long parentStopBoundary = stopBoundaryEntryId(stop, parentThreadId);
    assertNotNull(parentStopBoundary);
    assertStoppedHead(parentThreadId, parentStopBoundary);

    // 停止传播所有执行后代：子命令被取消、子写出 STOP 边界，join 因此完成首次匹配并冻结 receipt。
    // 停止同时解除父自身的本地义务：父不再有排队工作（其停止边界就是它的 head），durable 执行控制为 STOPPED。
    assertEquals(ThreadExecutionControl.STOPPED, threadState(parentThreadId).executionControl());
    ThreadJoin join = requireJoin(store, invocationId);
    assertTrue(join.matched(), "stopped parent must still freeze the child receipt");
    // 父也在停止集合内：匹配结果不排队、不唤醒，直接物化为 APPLIED NOTIFICATION 并 append 到父历史。
    assertNotNull(join.deliveryCommandSequence());
    assertStoppedHead(childThreadId, threadState(childThreadId).headEntryId());
    assertEquals(ThreadExecutionControl.STOPPED, threadState(childThreadId).executionControl());

    // 精确的子树回执：Stop 覆盖整棵受影响执行子树（父 + 直接子），每个节点各一条回执，携带各自身份的停止请求
    // （root 用请求自身 id，子节点用 root+子身份派生的确定 id）、各自自有停止边界与取消输入，绝不多收无关节点。
    assertEquals(
        Set.of(parentThreadId, childThreadId),
        stop.stoppedThreads().stream()
            .map(StoppedThreadReceipt::threadId)
            .collect(Collectors.toSet()),
        "stop must emit exactly one receipt per stopped node of the execution subtree");
    StoppedThreadReceipt parentReceipt = receipt(stop, parentThreadId);
    StoppedThreadReceipt childReceipt = receipt(stop, childThreadId);
    assertEquals(
        stopRequestId, parentReceipt.stopRequestId(), "root receipt keeps the requested stop id");
    assertNotEquals(
        stopRequestId,
        childReceipt.stopRequestId(),
        "child receipt must not reuse the root stop id");
    assertEquals(
        derivedChildStopRequestId(stopRequestId, childThreadId),
        childReceipt.stopRequestId(),
        "child receipt carries the deterministic root+child derived stop id");
    assertEquals(parentStopBoundary, parentReceipt.stopBoundaryEntryId());
    assertEquals(1, parentReceipt.cancelledCommandCount());
    assertEquals(
        "coordinate the work",
        messageText(
            ((UserMessageCommandPayload) parentReceipt.cancelledInputs().getFirst().payload())
                .message()));
    assertEquals(threadState(childThreadId).headEntryId(), childReceipt.stopBoundaryEntryId());
    assertEquals(1, childReceipt.cancelledCommandCount());
    assertEquals(1, childReceipt.cancelledInputs().size());
    assertEquals(
        "child work",
        messageText(
            ((UserMessageCommandPayload) childReceipt.cancelledInputs().getFirst().payload())
                .message()));

    ThreadJoinReceipt receipt = requireJoinReceipt(store, invocationId);
    assertEquals(ThreadJoinOutcome.CANCELLED, receipt.outcome());
    assertEquals(childThreadId, receipt.childThreadId());

    // 交付是历史物化而非 QUEUED/唤醒：恰一条 APPLIED NOTIFICATION 命令，父无 queued 命令、无残留 Work。
    List<ThreadCommand> delivered = resultCommands(parentThreadId);
    assertEquals(1, delivered.size(), "stopped parent receives exactly one materialized result");
    ThreadCommand delivery = delivered.getFirst();
    assertEquals(CommandKeyKind.JOB_RESULT.forInvocation(invocationId), delivery.idempotencyKey());
    assertEquals(ThreadCommandState.APPLIED, delivery.state());
    assertNotNull(delivery.appliedEntryId());
    String deliveredText = resultMessageText(delivery);
    assertTrue(deliveredText.contains("<job_result"), deliveredText);
    assertTrue(deliveredText.contains("status=\"CANCELLED\""), deliveredText);
    assertTrue(deliveredText.contains(childThreadId.toString()), deliveredText);
    assertTrue(
        store.<Boolean>transaction(
            tx -> {
              tx.threads().lock(parentThreadId);
              return tx.commands().loadQueued(parentThreadId).isEmpty();
            }),
        "stopped parent must not keep queued commands");
    assertFalse(hasWork(WorkTargetType.THREAD, parentThreadId));
    assertFalse(hasWork(WorkTargetType.THREAD, childThreadId));
    assertEquals(ThreadExecutionControl.STOPPED, threadState(parentThreadId).executionControl());

    // 重放同一 stop：返回持久回执集合，不产生第二次通知，也不遗留 Work。
    var cancelledInput =
        store.transaction(
            tx -> {
              var command =
                  tx.commands().loadCancelledByRequest(parentThreadId, stopRequestId).getFirst();
              return ((UserMessageCommandPayload) command.payload()).identity();
            });
    StopResult replayedStop =
        runtime.stopTurn(
            new TurnStopCommand(
                parentThreadId,
                cancelledInput.actorId(),
                cancelledInput.controlId(),
                stopRequestId,
                threadState(parentThreadId).version()));
    assertTrue(replayedStop.replayed());
    assertEquals(
        Set.of(parentThreadId, childThreadId),
        replayedStop.stoppedThreads().stream()
            .map(StoppedThreadReceipt::threadId)
            .collect(Collectors.toSet()));
    assertEquals(1, resultCommands(parentThreadId).size());
  }

  /**
   * 重复接受同一 invocation：并发接受不可能产生第二套 Session/Thread/Command/Join——败者要么按既有 command 幂等键重放，要么整体
   * 回滚；已提交后的顺序重放必须精确重放（HTTP 重试语义），且持久事实计数保持不变。
   */
  @Test
  void duplicateJoinAcceptanceKeepsExactlyOneChildExecution() throws Exception {
    Long parentThreadId = nextId();
    acceptRootSession(nextId(), parentThreadId, "coordinate the work");

    Long invocationId = nextId();
    Long childThreadId = childThreadId(invocationId);
    Long expectedParentHead = headEntryId(parentThreadId);
    SubagentTaskStart request =
        childTaskStart(parentThreadId, "child work", invocationId, expectedParentHead, MAX_DEPTH);

    ExecutorService pool = Executors.newFixedThreadPool(2);
    List<SubagentTaskReceipt> outcomes;
    try {
      CountDownLatch start = new CountDownLatch(1);
      Callable<SubagentTaskReceipt> acceptance =
          () -> {
            start.await();
            return runtime.startSubagentTask(request);
          };
      Future<SubagentTaskReceipt> first = pool.submit(acceptance);
      Future<SubagentTaskReceipt> second = pool.submit(acceptance);
      start.countDown();
      outcomes = new ArrayList<>(2);
      outcomes.add(first.get(AWAIT_SECONDS, TimeUnit.SECONDS));
      outcomes.add(second.get(AWAIT_SECONDS, TimeUnit.SECONDS));
    } finally {
      pool.shutdownNow();
    }

    assertEquals(outcomes.get(0), outcomes.get(1));
    Long sessionId = threadState(childThreadId).sessionId();
    assertEquals(1, count("harness_session", "id", sessionId));
    assertEquals(1, count("harness_thread", "id", childThreadId));
    assertEquals(1, count("harness_thread_command", "thread_id", childThreadId));
    assertEquals(1, count("harness_thread_join", "invocation_id", invocationId));
    assertEquals(1, commandsOf(parentThreadId).size());

    ThreadState beforeReplay = threadState(childThreadId);
    SubagentTaskReceipt replay = runtime.startSubagentTask(request);
    assertEquals(outcomes.get(0), replay);
    assertEquals(beforeReplay, threadState(childThreadId));

    SubagentTaskRequest sameInvocationNewRequest =
        new SubagentTaskRequest(
            invocationId,
            parentThreadId,
            "child work",
            "agent",
            null,
            "Agent execution",
            null,
            childThreadId);
    SubagentTaskStart replayByJoinOnly =
        new SubagentTaskStart(
            sameInvocationNewRequest,
            expectedParentHead,
            request.agentId(),
            MAX_DEPTH,
            MAX_CONCURRENT_CHILDREN,
            MAX_CONCURRENT_THREADS,
            (thread, epoch) -> new UserMessageCommandPayload(AgentMessage.user("child work")));
    assertEquals(replay, runtime.startSubagentTask(replayByJoinOnly));
    assertEquals(1, count("harness_thread_join", "invocation_id", invocationId));
  }

  @Test
  void concurrentJoinAcceptanceSerializesParentQuotaAndRollsBackLosers() throws Exception {
    Long parentThreadId = nextId();
    acceptRootSession(nextId(), parentThreadId, "coordinate the work");

    int attempts = 6;
    List<Long> invocations = new ArrayList<>();
    List<Long> childThreads = new ArrayList<>();
    for (int index = 0; index < attempts; index++) {
      Long invocation = nextId();
      invocations.add(invocation);
      childThreads.add(childThreadId(invocation));
    }
    int sessionsBefore = jdbc.queryForObject("select count(*) from harness_session", Integer.class);

    ExecutorService pool = Executors.newFixedThreadPool(attempts);
    try {
      CountDownLatch start = new CountDownLatch(1);
      List<Future<Boolean>> futures = new ArrayList<>();
      for (int index = 0; index < attempts; index++) {
        int attempt = index;
        futures.add(
            pool.submit(
                (Callable<Boolean>)
                    () -> {
                      start.await();
                      try {
                        runtime.startSubagentTask(
                            childTaskStart(
                                parentThreadId,
                                "child work",
                                invocations.get(attempt),
                                headEntryId(parentThreadId),
                                MAX_DEPTH));
                        return true;
                      } catch (SubagentTaskRejectedException rejected) {
                        return false;
                      }
                    }));
      }
      start.countDown();
      int accepted = 0;
      for (Future<Boolean> result : futures) {
        if (result.get(AWAIT_SECONDS, TimeUnit.SECONDS)) {
          accepted++;
        }
      }

      assertEquals(MAX_CONCURRENT_CHILDREN, accepted);
      assertEquals(
          sessionsBefore + MAX_CONCURRENT_CHILDREN,
          jdbc.queryForObject("select count(*) from harness_session", Integer.class));
      int acceptedChildren = 0;
      for (int index = 0; index < attempts; index++) {
        Long childId = childThreads.get(index);
        if (count("harness_thread", "id", childId) == 1) {
          acceptedChildren++;
          Long sessionId = threadState(childId).sessionId();
          assertEquals(1, count("harness_session", "id", sessionId));
          assertTrue(count("harness_entry", "session_id", sessionId) >= 1);
          assertEquals(1, count("harness_thread_command", "thread_id", childId));
          assertEquals(1, count("harness_thread_join", "invocation_id", invocations.get(index)));
        } else {
          assertEquals(0, count("harness_thread_command", "thread_id", childId));
          assertEquals(0, count("harness_thread_join", "invocation_id", invocations.get(index)));
        }
      }
      assertEquals(MAX_CONCURRENT_CHILDREN, acceptedChildren);
      assertEquals(1, count("harness_thread", "id", parentThreadId));
      assertEquals(ThreadExecutionControl.RUNNABLE, threadState(parentThreadId).executionControl());
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void joinDepthQuotaRejectionRollsBackGrandChild() {
    Long rootThreadId = nextId();
    acceptRootSession(nextId(), rootThreadId, "root work");

    Long childInvocationId = nextId();
    Long childThreadId = childThreadId(childInvocationId);
    acceptedChildSession(
        rootThreadId, childInvocationId, headEntryId(rootThreadId), "child work", 2);

    Long grandChildInvocationId = nextId();
    Long grandChildThreadId = childThreadId(grandChildInvocationId);
    int sessionsBefore = jdbc.queryForObject("select count(*) from harness_session", Integer.class);
    SubagentTaskRejectedException rejected =
        assertThrows(
            SubagentTaskRejectedException.class,
            () ->
                runtime.startSubagentTask(
                    childTaskStart(
                        childThreadId,
                        "grandchild work",
                        grandChildInvocationId,
                        headEntryId(childThreadId),
                        2)));
    assertEquals("join depth quota exceeded", rejected.getMessage());

    assertEquals(
        sessionsBefore, jdbc.queryForObject("select count(*) from harness_session", Integer.class));
    assertEquals(0, count("harness_thread", "id", grandChildThreadId));
    assertEquals(0, count("harness_thread_command", "thread_id", grandChildThreadId));
    assertEquals(0, count("harness_thread_join", "invocation_id", grandChildInvocationId));
    assertEquals(1, count("harness_thread", "id", childThreadId));
    assertEquals(1, count("harness_thread_join", "invocation_id", childInvocationId));
  }

  @Test
  void acceptedWorkIsRecoveredFromDurableRowsWithoutAnyNotification() {
    Long parentThreadId = nextId();
    acceptRootSession(nextId(), parentThreadId, "coordinate the work");

    Long childSessionId = nextId();
    Long invocationId = nextId();
    Long childThreadId = childThreadId(invocationId);
    ThreadState accepted =
        acceptChildSession(parentThreadId, invocationId, headEntryId(parentThreadId), "child work");

    // 没有任何后台推进：子执行仍停在 ROOT，只有 durable 事实（command/join/work）。
    assertEquals(accepted.headEntryId(), threadState(childThreadId).headEntryId());
    assertEquals(1, commandsOf(childThreadId).size());
    assertTrue(hasWork(WorkTargetType.THREAD, childThreadId));
    assertTrue(projectJoinReceipt(store, invocationId).isEmpty());
    assertTrue(resultCommands(parentThreadId).isEmpty());

    startTestDispatcher();

    awaitTrue(
        () -> projectJoinReceipt(store, invocationId).isPresent(),
        "durable work must be recovered without any notification");
    assertEquals(
        ThreadJoinOutcome.COMPLETED,
        requireJoinReceipt(store, invocationId).outcome(),
        () -> "Child receipt: " + requireJoinReceipt(store, invocationId));
    assertNotNull(requireJoin(store, invocationId).deliveryCommandSequence());
    assertEquals(1, resultCommands(parentThreadId).size());
  }

  /**
   * 首 idle 固定结果：receipt 冻结在首次匹配时的 terminalEntryId；子执行随后被直接继续使用（Thread API 直达子 Thread，不受 join
   * 是否交付影响）并产生不同报告，旧 receipt 仍然保持不变。
   */
  @Test
  void firstIdleFreezesReceiptAndLaterChildHistoryNeverChangesIt() throws Exception {
    Long parentThreadId = nextId();
    acceptRootSession(nextId(), parentThreadId, "root work");

    Long childSessionId = nextId();
    Long invocationId = nextId();
    Long childThreadId = childThreadId(invocationId);
    acceptChildSession(parentThreadId, invocationId, headEntryId(parentThreadId), "child work");

    startTestDispatcher();

    awaitTrue(
        () -> projectJoinReceipt(store, invocationId).isPresent(),
        "child must settle at its first idle");
    ThreadJoinReceipt frozen = requireJoinReceipt(store, invocationId);
    assertEquals(ThreadJoinOutcome.COMPLETED, frozen.outcome());
    assertEquals("ACK:child work", frozen.report());

    ThreadJoin matched = requireJoin(store, invocationId);
    Long terminalEntryId = matched.terminalEntryId();
    Long finalAnswerEntryId = matched.finalAnswerEntryId();
    assertNotNull(terminalEntryId);
    assertEquals(
        terminalEntryId,
        threadState(childThreadId).headEntryId(),
        "first idle terminal head is frozen");
    assertNotNull(finalAnswerEntryId, "a completed join freezes its final answer entry");
    assertNotNull(matched.deliveryCommandSequence());

    // 交付结果是父线程上的真实命令，幂等键由 invocation 身份派生。
    List<ThreadCommand> delivered = resultCommands(parentThreadId);
    assertEquals(1, delivered.size());
    assertEquals(
        CommandKeyKind.JOB_RESULT.forInvocation(invocationId),
        delivered.getFirst().idempotencyKey());
    assertTrue(resultMessageText(delivered.getFirst()).contains("ACK:child work"));

    // 子 Thread 已收敛后经真实续用入口继续：创建新 Job，但旧 Join 与冻结 receipt 不被改写。
    Long childHead = headEntryId(childThreadId);
    stopTestDispatchers();
    Long followUpJobId = acceptOnThread(childThreadId, "follow-up");
    startTestDispatcher();
    assertNotEquals(invocationId, followUpJobId);

    awaitTrue(
        () -> projectJoinReceipt(store, followUpJobId).isPresent(),
        "follow-up job must settle through the real processor");
    assertTrue(
        assistantTexts(runtime.getThreadHistory(childThreadId).path().entries())
            .contains("ACK:follow-up"),
        "follow-up turn must produce its own report");
    assertTrue(!headEntryId(childThreadId).equals(childHead), "follow-up must advance the head");

    // 旧 receipt 的冻结不因后续历史与新 Job 改变。
    ThreadJoin afterFollowUp = requireJoin(store, invocationId);
    assertEquals(terminalEntryId, afterFollowUp.terminalEntryId());
    assertEquals(finalAnswerEntryId, afterFollowUp.finalAnswerEntryId());
    assertEquals("ACK:child work", requireJoinReceipt(store, invocationId).report());
    assertEquals(2, resultCommands(parentThreadId).size());
  }

  /** 正在运行的 Job 经续用入口追加输入，不被第二个 Join 替换。 */
  @Test
  void startSubagentTaskAddsInputToUnfinishedJobWithoutReplacingIt() {
    Long parentThreadId = nextId();
    acceptRootSession(nextId(), parentThreadId, "root work");

    Long firstInvocationId = nextId();
    Long childThreadId = childThreadId(firstInvocationId);
    acceptChildSession(
        parentThreadId, firstInvocationId, headEntryId(parentThreadId), "child work");
    assertEquals(ThreadExecutionControl.RUNNABLE, threadState(childThreadId).executionControl());

    Long resumeInvocationId = nextId();
    SubagentTaskReceipt appended =
        runtime.startSubagentTask(
            resumeTaskStart(
                childThreadId,
                parentThreadId,
                resumeInvocationId,
                "more child work",
                headEntryId(parentThreadId)));
    assertTrue(appended.appended());
    assertEquals(firstInvocationId, appended.jobId());
    assertTrue(findJoin(store, resumeInvocationId).isEmpty());
    assertEquals(2, commandsOf(childThreadId).size());
  }

  @Test
  void threeLevelTreePropagatesResultsUpTheParentChain() {
    Long rootThreadId = nextId();
    acceptRootSession(nextId(), rootThreadId, "root work");

    Long childSessionId = nextId();
    Long childInvocationId = nextId();
    Long childThreadId = childThreadId(childInvocationId);
    acceptChildSession(rootThreadId, childInvocationId, headEntryId(rootThreadId), "child work");

    var dispatch = runtime.findActiveThreadTurn(childThreadId).orElseThrow();
    Long grandChildInvocationId = nextId();
    Long grandChildThreadId = childThreadId(grandChildInvocationId);
    acceptChildSession(
        childThreadId, grandChildInvocationId, headEntryId(childThreadId), "grandchild work");

    // 两级父此刻都仍欠各自的 turn：durable 执行控制是 RUNNABLE。
    assertEquals(ThreadExecutionControl.RUNNABLE, threadState(rootThreadId).executionControl());
    assertEquals(ThreadExecutionControl.RUNNABLE, threadState(childThreadId).executionControl());

    startTestDispatcher();

    awaitTrue(
        () -> projectJoinReceipt(store, grandChildInvocationId).isPresent(),
        "grandchild must settle first");
    ThreadJoinReceipt grandChildReceipt = requireJoinReceipt(store, grandChildInvocationId);
    assertEquals(ThreadJoinOutcome.COMPLETED, grandChildReceipt.outcome());
    assertEquals("ACK:grandchild work", grandChildReceipt.report());

    awaitTrue(
        () -> projectJoinReceipt(store, childInvocationId).isPresent(),
        "child must freeze its own final");
    ThreadJoinReceipt childReceipt = requireJoinReceipt(store, childInvocationId);
    assertEquals(ThreadJoinOutcome.COMPLETED, childReceipt.outcome(), childReceipt::error);
    // 子执行的上游 final 来自消费孙报告之后的新回合：报告携带孙身份与孙报告，证明结果自底向上传播；
    // 子执行在仍欠孙 Join 时产生的过早 final 绝不作为委派回执交付给父。
    assertTrue(
        childReceipt.report().contains(grandChildThreadId.toString()), childReceipt.report());
    assertTrue(childReceipt.report().contains("ACK:grandchild work"), childReceipt.report());
    var childEntries = runtime.getThreadHistory(childThreadId).path().entries();
    var notification =
        childEntries.stream()
            .filter(
                entry ->
                    entry.payload() instanceof NotificationPayload payload
                        && payload
                            .notificationId()
                            .equals(ThreadJoinCompletion.notificationId(grandChildInvocationId)))
            .findFirst()
            .orElseThrow();
    var ancestor = notification;
    while (!(ancestor.payload() instanceof TurnStartPayload)) {
      var parentId = ancestor.parentEntryId();
      ancestor =
          childEntries.stream()
              .filter(entry -> entry.id().equals(parentId))
              .findFirst()
              .orElseThrow();
    }
    var childNotificationTurn = (TurnStartPayload) ancestor.payload();
    assertEquals(TurnStartReason.INPUT, childNotificationTurn.reason());
    assertEquals(dispatch, childNotificationTurn.identity());

    // 孙代与子代都记录同一个不可变执行根。
    assertEquals(rootThreadId, runtime.findRootThreadId(grandChildThreadId).orElseThrow());
    assertEquals(rootThreadId, runtime.findRootThreadId(childThreadId).orElseThrow());
    assertEquals(grandChildThreadId, threadState(grandChildThreadId).id());
    assertEquals(childThreadId, threadState(grandChildThreadId).parentThreadId());

    // 每直接父恰收一次结果通知：child 收孙结果，root 收 child 的 first-final；typed payload 精确表达
    // target/source/idempotencyKey/notificationId，祖先绝不下传孙身份。
    awaitTrue(
        () -> resultCommands(childThreadId).size() == 1,
        "child must receive the grandchild result exactly once");
    ThreadCommand childDelivery = resultCommands(childThreadId).getFirst();
    assertSubagentDelivery(
        childDelivery, childThreadId, grandChildThreadId, grandChildInvocationId);
    assertTrue(
        resultMessageText(childDelivery).contains("status=\"COMPLETED\""),
        resultMessageText(childDelivery));

    awaitTrue(
        () -> resultCommands(rootThreadId).size() == 1,
        "root must receive the child result exactly once");
    ThreadCommand rootDelivery = resultCommands(rootThreadId).getFirst();
    assertSubagentDelivery(rootDelivery, rootThreadId, childThreadId, childInvocationId);
    // 祖先只收直接 child 的 first-final：target/source/keys 都不带孙身份。
    NotificationPayload rootPayload = notificationOf(rootDelivery);
    assertNotEquals(
        CommandKeyKind.JOB_RESULT.forInvocation(grandChildInvocationId),
        rootDelivery.idempotencyKey());
    assertNotEquals(grandChildThreadId, rootPayload.sourceThreadId());
    assertNotEquals(
        ThreadJoinCompletion.notificationId(grandChildInvocationId), rootPayload.notificationId());
  }

  /**
   * 并行兄弟隔离：R 直接派发 A 与 B，A 再派发孙 C。每个 invocation 的结果通知只交付给它的直接派发者——C 只到 A、A/B 只到 R， B 与 R 绝不收到 C
   * 的通知；typed payload 的 target/source/idempotencyKey/notificationId 精确对应，交付不重复、不遗留 pending/Work。
   *
   * <p>测试意图：只有真实 dispatcher + 真实 join 持久化 + 真实 Processor 才能证明「结果严格沿直接父边界路由」这一并行隔离事实，而不是靠 文本或树形状猜测。
   */
  @Test
  void parallelSiblingsDeliverEachResultOnlyToItsImmediateDispatcher() {
    Long rootThreadId = nextId();
    acceptRootSession(nextId(), rootThreadId, "root work");

    Long invocationA = nextId();
    Long childAThreadId = childThreadId(invocationA);
    acceptChildSession(rootThreadId, invocationA, headEntryId(rootThreadId), "A work");

    Long invocationB = nextId();
    Long childBThreadId = childThreadId(invocationB);
    acceptChildSession(rootThreadId, invocationB, headEntryId(rootThreadId), "B work");

    Long invocationC = nextId();
    Long grandChildCThreadId = childThreadId(invocationC);
    acceptChildSession(childAThreadId, invocationC, headEntryId(childAThreadId), "C work");

    // 订阅关系（join 的 parent/child）来自接受时的不可变事实：C 的直接派发者是 A，A/B 的直接派发者是 R。
    assertEquals(childAThreadId, requireJoin(store, invocationC).parentThreadId());
    assertEquals(grandChildCThreadId, requireJoin(store, invocationC).childThreadId());
    assertEquals(rootThreadId, requireJoin(store, invocationA).parentThreadId());
    assertEquals(childAThreadId, requireJoin(store, invocationA).childThreadId());
    assertEquals(rootThreadId, requireJoin(store, invocationB).parentThreadId());

    startTestDispatcher();

    awaitTrue(() -> projectJoinReceipt(store, invocationC).isPresent(), "grandchild C must settle");
    awaitTrue(() -> projectJoinReceipt(store, invocationA).isPresent(), "child A must settle");
    awaitTrue(() -> projectJoinReceipt(store, invocationB).isPresent(), "child B must settle");
    awaitTrue(
        () -> resultCommands(childAThreadId).size() == 1, "A must receive exactly the C result");
    awaitTrue(
        () -> resultCommands(rootThreadId).size() == 2,
        "root must receive exactly the A and B results");

    // C 的交付只落在 A：target/source/keys 全部精确。
    assertSubagentDelivery(
        resultCommands(childAThreadId).getFirst(),
        childAThreadId,
        grandChildCThreadId,
        invocationC);

    // 兄弟 B 绝不收到 C 的结果。
    assertTrue(resultCommands(childBThreadId).isEmpty(), "sibling B must not receive C's result");

    // R 只收 A/B 的直接结果：没有 C 的 idempotencyKey、没有 C 的 source、也没有 C 派生的 notificationId。
    List<ThreadCommand> deliveriesToRoot = resultCommands(rootThreadId);
    assertEquals(
        Set.of(
            CommandKeyKind.JOB_RESULT.forInvocation(invocationA),
            CommandKeyKind.JOB_RESULT.forInvocation(invocationB)),
        deliveriesToRoot.stream().map(ThreadCommand::idempotencyKey).collect(Collectors.toSet()));
    for (ThreadCommand delivery : deliveriesToRoot) {
      assertEquals(rootThreadId, delivery.threadId());
      NotificationPayload payload = notificationOf(delivery);
      assertTrue(
          payload.sourceThreadId().equals(childAThreadId)
              || payload.sourceThreadId().equals(childBThreadId),
          "root only sees direct children as sources");
      assertNotEquals(grandChildCThreadId, payload.sourceThreadId());
      assertNotEquals(ThreadJoinCompletion.notificationId(invocationC), payload.notificationId());
    }

    // 订阅关系在交付后保持不变。
    assertEquals(childAThreadId, requireJoin(store, invocationC).parentThreadId());
    assertEquals(grandChildCThreadId, requireJoin(store, invocationC).childThreadId());

    // 整棵树收敛回 IDLE 后：没有任何 pending delivery、没有排队命令、也没有残留 THREAD Work——
    // 结算不会重复通知或重复唤醒任何节点。
    awaitTrue(
        () -> allIdle(rootThreadId, childAThreadId, childBThreadId, grandChildCThreadId),
        "the whole tree must converge back to IDLE");
    assertEquals(1, resultCommands(childAThreadId).size(), "A keeps exactly one C result");
    assertEquals(2, resultCommands(rootThreadId).size(), "root keeps exactly A and B results");
    assertTrue(resultCommands(childBThreadId).isEmpty(), "sibling B never receives C's result");
    assertEquals(
        0,
        store
            .<Integer>transaction(tx -> tx.joins().countIncompleteChildren(rootThreadId))
            .intValue(),
        "no incomplete child join may remain on the root");
    assertEquals(
        0,
        store
            .<Integer>transaction(tx -> tx.joins().countIncompleteChildren(childAThreadId))
            .intValue(),
        "no incomplete child join may remain on A");
    for (Long threadId :
        List.of(rootThreadId, childAThreadId, childBThreadId, grandChildCThreadId)) {
      assertFalse(hasWork(WorkTargetType.THREAD, threadId), "no residual wake for " + threadId);
      assertTrue(
          store.<Boolean>transaction(
              tx -> {
                tx.threads().lock(threadId);
                return tx.commands().loadQueued(threadId).isEmpty();
              }),
          "no queued command may remain for " + threadId);
    }
  }

  /** 四个执行节点都投影为本地 IDLE：durable work 已全部消费完毕。 */
  private boolean allIdle(Long... threadIds) {
    for (Long threadId : threadIds) {
      if (runtime.getThreadSnapshot(threadId).runtimeStatus() != ThreadRuntimeStatus.IDLE) {
        return false;
      }
    }
    return true;
  }

  /** 子任务报告超过 16 KiB 时，持久通知和 XML 解码后的结果必须逐字相同。 */
  @Test
  void largeJobReportRoundTripsThroughStorageAndXml() throws Exception {
    Long parentThreadId = nextId();
    acceptRootSession(nextId(), parentThreadId, "root work");

    String prompt = "界".repeat(6000) + "plan <task>inner & \"quoted\" 'apos'</task>\nsecond\tline";
    Long invocationId = nextId();
    Long childThreadId = childThreadId(invocationId);
    acceptChildSession(parentThreadId, invocationId, headEntryId(parentThreadId), prompt);

    startTestDispatcher();

    awaitTrue(
        () -> resultCommands(parentThreadId).size() == 1,
        "the receipt must be delivered exactly once");
    ThreadCommand delivery = resultCommands(parentThreadId).getFirst();
    assertSubagentDelivery(delivery, parentThreadId, childThreadId, invocationId);

    assertEquals("ACK:" + prompt, notificationOf(delivery).job().report());
    Document document = parseXml(resultMessageText(delivery));
    Element root = document.getDocumentElement();
    assertEquals("job_result", root.getTagName());
    assertEquals("COMPLETED", root.getAttribute("status"));
    assertEquals(childThreadId.toString(), directChildText(root, "thread_id"));
    // 渲染器在 <result> 正文两侧各加一个换行；解析后的正文必须与完整报告逐字相同。
    assertEquals("\nACK:" + prompt + "\n", directChildText(root, "result"));
  }

  /**
   * 父先把自己的 turn 跑完（真实 dispatcher 收敛为本地 IDLE），此时接受子执行：父的 durable 执行控制保持 RUNNABLE，本地投影只按父自身的 事实表达为
   * IDLE，不再递归祖先表达"等孩子"；子执行随后由重新启动的 dispatcher 仅凭 durable work 推进，整棵树最终收敛回 IDLE。
   */
  @Test
  void parentWithActiveChildStaysRunnableWithLocalIdleAndConvergesAfterChildSettles() {
    Long parentThreadId = nextId();
    acceptRootSession(nextId(), parentThreadId, "parent work");

    HarnessWorkDispatcher first = startTestDispatcher();
    awaitTrue(
        () -> runtime.getThreadSnapshot(parentThreadId).runtimeStatus() == ThreadRuntimeStatus.IDLE,
        "parent must finish its own turn first");
    // 停止调度构造"父空闲 + 子活跃"的确定窗口：不依赖 sleep，也不依赖别的用例的执行顺序。
    first.stop();

    Long childSessionId = nextId();
    Long invocationId = nextId();
    Long childThreadId = childThreadId(invocationId);
    acceptChildSession(parentThreadId, invocationId, headEntryId(parentThreadId), "child work");

    // 父没有本地工作但有直接发出的未完成 NOTIFY_PARENT 委派：durable 执行控制保持 RUNNABLE，状态投影为 WAITING。
    assertEquals(ThreadExecutionControl.RUNNABLE, threadState(parentThreadId).executionControl());
    HarnessThreadDTO parentDto =
        HarnessRuntimeResponseMapper.toThreadDto(
            runtime.getThreadSnapshot(parentThreadId), HarnessResponseCatalog.Lookup.empty());
    assertEquals(ThreadRuntimeStatus.WAITING, parentDto.getStatus());
    assertEquals(ThreadExecutionControl.RUNNABLE, parentDto.getExecutionControl());
    assertNull(parentDto.getParentThreadId());
    // 子执行尚未被消费：有排队输入，对外处于本地待启动 RUNNING，并携带不可变执行父关系。
    HarnessThreadDTO childDto =
        HarnessRuntimeResponseMapper.toThreadDto(
            runtime.getThreadSnapshot(childThreadId), HarnessResponseCatalog.Lookup.empty());
    assertEquals(ThreadRuntimeStatus.RUNNING, childDto.getStatus());
    assertEquals(ThreadExecutionControl.RUNNABLE, childDto.getExecutionControl());
    assertEquals(parentThreadId.toString(), childDto.getParentThreadId());
    // 子未收敛前父不可能拿到结果。
    assertFalse(requireJoin(store, invocationId).matched());
    assertTrue(resultCommands(parentThreadId).isEmpty());

    // 重新启动调度：durable work 是唯一恢复面，子执行与父交付都自行收敛。
    startTestDispatcher();
    awaitTrue(
        () -> projectJoinReceipt(store, invocationId).isPresent(),
        "restarted dispatcher must settle the child without any notification");
    awaitTrue(
        () ->
            runtime.getThreadSnapshot(childThreadId).runtimeStatus() == ThreadRuntimeStatus.IDLE
                && runtime.getThreadSnapshot(parentThreadId).runtimeStatus()
                    == ThreadRuntimeStatus.IDLE,
        "the whole tree must converge back to IDLE once every descendant settled");
    assertEquals(ThreadJoinOutcome.COMPLETED, requireJoinReceipt(store, invocationId).outcome());
    assertEquals(1, resultCommands(parentThreadId).size());
    assertEquals("ACK:child work", requireJoinReceipt(store, invocationId).report());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "COMPLETED",
        "COMPACTION",
        "FAILED",
        "CANCELLED",
        "STOPPED",
        "APPEND",
        "TASK_APPEND",
        "TASK_APPEND_TWO",
        "TASK_APPEND_STOP",
        "RACE_APPEND_FIRST",
        "RACE_COMPLETE_FIRST",
        "NESTED_TASK_APPEND",
        "RESTART",
        "REPLAY",
        "RESUME",
        "NESTED",
        "SEQUENTIAL",
        "SIMULTANEOUS"
      })
  void productionTaskReturnsBeforeChildCompletesAndAutomaticallyResumesParent(String mode) {
    runProductionScenario(mode);
  }

  @Test
  void cancellingLeafUnderWaitingSubagentLetsItContinueAndReport() {
    runProductionScenario("NESTED_CANCEL");
  }

  @Test
  void cancellingChildDuringParentGenerationPreservesTheRequestHead() {
    runProductionScenario("CANCEL_DURING_REPLY");
  }

  @Test
  void cancellingOneOfTwoJobsKeepsParentWaitingUntilTheOtherCompletes() {
    runProductionScenario("CANCEL_ONE");
  }

  @Test
  void defaultDepthRejectsThirdLevelWithoutChangingSystemDefaults() {
    runProductionScenario("DEFAULT_DEPTH");
  }

  private void runProductionScenario(String mode) {
    boolean nested = mode.startsWith("NESTED") || mode.equals("DEFAULT_DEPTH");
    Long owner = frozenAgent.ownerId();
    if (mode.startsWith("NESTED")) {
      var current = systemSettings.get();
      assertEquals(2, current.getAiRuntime().getSubagentMaxDepth());
      SystemSettingsUpdateDTO update = new SystemSettingsUpdateDTO();
      update.setExpectedVersion(current.getVersion());
      update.setTool(current.getTool());
      update.setAiRuntime(current.getAiRuntime());
      update.setEnvironment(current.getEnvironment());
      update.setBackendNetwork(current.getBackendNetwork());
      update.setStorageMedia(current.getStorageMedia());
      update.setMux(current.getMux());
      update.setAdvanced(current.getAdvanced());
      update.getAiRuntime().setSubagentMaxDepth(3);
      systemSettings.update(update);
    }
    AgentDTO leaf = agents.createAgent(owner, builtinAgent("async-leaf", List.of()));
    AgentCreateDTO workerConfig =
        builtinAgent("async-worker", nested ? List.of(leaf.getId()) : List.of());
    if (nested) {
      workerConfig.setTools(List.of("task"));
    }
    AgentDTO worker = agents.createAgent(owner, workerConfig);
    AgentCreateDTO parentConfig = builtinAgent("async-parent", List.of(worker.getId()));
    parentConfig.setTools(List.of("task"));
    AgentDTO coordinator = agents.createAgent(owner, parentConfig);
    frozenAgent = resolveAgent(coordinator.getId());
    boolean pair =
        mode.equals("SEQUENTIAL") || mode.equals("SIMULTANEOUS") || mode.equals("CANCEL_ONE");
    String heldPrompt = "controlled background report";
    String childPrompt = nested ? "ASYNC_TASK|" + leaf.getName() + "|" + heldPrompt : heldPrompt;
    echoGateway.hold(heldPrompt);
    String secondPrompt = "second background report";
    if (pair) {
      echoGateway.hold(secondPrompt);
    }
    String rootPrompt =
        pair
            ? "ASYNC_PAIR|" + worker.getName() + "|" + heldPrompt + "|" + secondPrompt
            : "ASYNC_TASK|" + worker.getName() + "|" + childPrompt;
    if (mode.equals("CANCEL_DURING_REPLY")) {
      echoGateway.hold("reply:" + rootPrompt);
    }
    if (mode.equals("DEFAULT_DEPTH")) {
      echoGateway.hold("reply:" + childPrompt);
    }
    when(hostQueries.ready(any()))
        .thenAnswer(
            invocation -> Optional.of(new HostStamp(invocation.getArgument(0), new UUID(0, 1))));
    when(hostQueries.directory(any(), any(), any())).thenReturn(true);
    when(hostQueries.agentContext(any(), any(), any(), any(), eq(false), eq(false)))
        .thenReturn(HostAgentContext.EMPTY);
    var space = chatSpaces.create(owner, "async production task");
    Long environmentId = nextId();
    jdbc.update(
        "insert into environment (id, owner_user_id, name, registration_token_hash, config) values (?, ?, ?, repeat('a',64), '{}'::jsonb)",
        environmentId,
        owner,
        "async-environment");
    Long parentId =
        sessionCreation
            .create(
                owner,
                space.id(),
                UUID.randomUUID(),
                new ChatSpaceSessionCreateDTO(
                    "Async task",
                    null,
                    environmentId,
                    "/workspace",
                    WorkspaceMode.EXISTING,
                    coordinator.getId(),
                    List.of(new HarnessUserMessageContentDTO.TextDTO(rootPrompt))))
            .threadId();
    AtomicBoolean pauseParent = new AtomicBoolean();
    CountDownLatch releaseParent = new CountDownLatch(1);
    HarnessWorkDispatcher firstNode =
        startTestDispatcher(
            claim -> {
              if (claim.target().id().equals(parentId) && pauseParent.get()) {
                try {
                  assertTrue(releaseParent.await(AWAIT_SECONDS, TimeUnit.SECONDS));
                } catch (InterruptedException interrupted) {
                  Thread.currentThread().interrupt();
                  throw new IllegalStateException(interrupted);
                }
              }
              threadProcessor.process(claim);
            });
    SubagentTaskRequest appendedRequest = null;
    try {
      awaitTrue(
          () -> {
            var status = runtime.getThreadSnapshot(parentId).runtimeStatus();
            assertNotEquals(
                ThreadRuntimeStatus.IDLE,
                status,
                () ->
                    runtime.getThreadHistory(parentId).path().entries().stream()
                        .filter(
                            entry ->
                                entry.payload() instanceof MessagePayload message
                                    && message.message().role() == AgentMessageRole.TOOL)
                        .map(entry -> entry.payload().toString())
                        .toList()
                        .toString());
            return mode.equals("CANCEL_DURING_REPLY")
                ? echoGateway.started("reply:" + rootPrompt)
                : status == ThreadRuntimeStatus.WAITING;
          },
          "task must return and parent must answer before the child completes");
      List<Long> initialJobs =
          jdbc.queryForList(
              "select invocation_id from harness_thread_join where parent_thread_id = ? order by tool_call_id",
              Long.class,
              parentId);
      assertEquals(pair ? 2 : 1, initialJobs.size());
      Long jobId = initialJobs.getFirst();
      ThreadJoin job = requireJoin(store, jobId);
      assertEquals(JoinDelivery.NOTIFY_PARENT, job.delivery());
      assertEquals("Review task", job.title());
      assertEquals("Review task", threadState(job.childThreadId()).name());
      assertEquals(pair ? "async-task-0" : "async-task-call", job.toolCallId());
      assertFalse(job.matched());
      var projectedJob =
          runtime.getThreadSnapshot(parentId).jobs().stream()
              .filter(value -> value.jobId().equals(jobId.toString()))
              .findFirst()
              .orElseThrow();
      assertEquals(job.childThreadId(), projectedJob.childThreadId());
      assertEquals(job.title(), projectedJob.title());
      assertEquals(job.toolCallId(), projectedJob.toolCallId());

      var before = runtime.getThreadHistory(parentId).path().entries();
      assertFalse(assistantTexts(before).isEmpty());
      TurnIdentity identity = TurnControlCommands.identity(runtime, parentId);
      int callsBeforeCompletion = -1;
      if (mode.equals("CANCEL_DURING_REPLY")) {
        Long requestHead = headEntryId(parentId);
        int calls = echoGateway.calls();
        runtime.stopTurn(
            TurnControlCommands.stop(
                runtime,
                new StopCommand(
                    job.childThreadId(),
                    UUID.randomUUID(),
                    threadState(job.childThreadId()).version())));
        echoGateway.release(heldPrompt);
        awaitTrue(() -> resultCommands(parentId).size() == 1, "cancel receipt must be queued");
        assertEquals(requestHead, headEntryId(parentId));
        assertEquals(ThreadCommandState.QUEUED, resultCommands(parentId).getFirst().state());
        echoGateway.release("reply:" + rootPrompt);
        awaitTrue(
            () ->
                resultCommands(parentId).getFirst().state() == ThreadCommandState.APPLIED
                    && runtime.getThreadSnapshot(parentId).runtimeStatus()
                        == ThreadRuntimeStatus.IDLE,
            "parent generation must commit before recording the cancellation");
        assertEquals(calls, echoGateway.calls());
        var history = runtime.getThreadHistory(parentId).path().entries();
        assertInstanceOf(NotificationPayload.class, history.getLast().payload());
        assertInstanceOf(TurnEndPayload.class, history.get(history.size() - 2).payload());
        assertEquals(ThreadJoinOutcome.CANCELLED, requireJoinReceipt(store, jobId).outcome());
        assertTrue(assistantTexts(history).getLast().contains(rootPrompt));
        return;
      }
      if (mode.equals("DEFAULT_DEPTH")) {
        awaitTrue(
            () -> echoGateway.started("reply:" + childPrompt),
            "depth rejection must reach the middle Agent");
        assertEquals(2, systemSettings.get().getAiRuntime().getSubagentMaxDepth());
        assertTrue(
            runtime.getThreadHistory(job.childThreadId()).path().entries().stream()
                .anyMatch(
                    entry ->
                        entry.payload() instanceof MessagePayload message
                            && message.message().role() == AgentMessageRole.TOOL
                            && message.toString().contains("join depth quota exceeded")));
        assertEquals(
            0,
            jdbc.queryForObject(
                "select count(*) from harness_thread_join where parent_thread_id = ?",
                Integer.class,
                job.childThreadId()));
        echoGateway.release("reply:" + childPrompt);
      }
      long middleSteps = -1;
      if (mode.equals("NESTED_CANCEL")) {
        awaitTrue(
            () ->
                echoGateway.started(heldPrompt)
                    && runtime.getThreadSnapshot(job.childThreadId()).runtimeStatus()
                        == ThreadRuntimeStatus.WAITING,
            "middle Agent must have answered and be waiting only for the leaf");
        middleSteps =
            runtime.getThreadHistory(job.childThreadId()).path().entries().stream()
                .filter(entry -> entry.payload() instanceof TurnStartPayload)
                .count();
        Long leafJobId =
            jdbc.queryForObject(
                "select invocation_id from harness_thread_join where parent_thread_id = ?",
                Long.class,
                job.childThreadId());
        Long leafId = requireJoin(store, leafJobId).childThreadId();
        runtime.stopTurn(
            TurnControlCommands.stop(
                runtime,
                new StopCommand(leafId, UUID.randomUUID(), threadState(leafId).version())));
        echoGateway.release(heldPrompt);
        awaitTrue(
            () -> requireJoin(store, leafJobId).matched(),
            "leaf cancellation must freeze its receipt");
        assertEquals(ThreadJoinOutcome.CANCELLED, requireJoinReceipt(store, leafJobId).outcome());
      }
      if (mode.equals("CANCEL_ONE")) {
        runtime.stopTurn(
            TurnControlCommands.stop(
                runtime,
                new StopCommand(
                    job.childThreadId(),
                    UUID.randomUUID(),
                    threadState(job.childThreadId()).version())));
        echoGateway.release(heldPrompt);
        awaitTrue(
            () ->
                resultCommands(parentId).size() == 1
                    && resultCommands(parentId).getFirst().state() == ThreadCommandState.APPLIED,
            "the cancellation must be recorded without starting a parent step");
        assertEquals(
            ThreadRuntimeStatus.WAITING, runtime.getThreadSnapshot(parentId).runtimeStatus());
        assertFalse(requireJoin(store, initialJobs.get(1)).matched());
        echoGateway.release(secondPrompt);
      }
      if (mode.equals("REPLAY")) {
        var original =
            before.stream()
                .filter(entry -> entry.payload() instanceof MessagePayload)
                .flatMap(entry -> ((MessagePayload) entry.payload()).message().contents().stream())
                .filter(ToolCallMessageContent.class::isInstance)
                .map(ToolCallMessageContent.class::cast)
                .findFirst()
                .orElseThrow();
        ToolCall call =
            new ToolCall(original.toolCallId(), original.toolName(), original.argumentsJson());
        var replayed =
            productionRunner.accept(
                SubagentTaskRequest.parseArguments(
                    HarnessJson.STRICT, jobId, parentId, call, job.childThreadId()));
        assertEquals(jobId, replayed.jobId());
        assertEquals(job.childThreadId(), replayed.threadId());
      }
      if (mode.equals("RESTART")) {
        firstNode.stop();
        startTestDispatcher();
      }
      if (mode.startsWith("RACE_")) {
        String direction =
            "ASYNC_RESUME|" + worker.getName() + "|" + job.childThreadId() + "|racing direction";
        echoGateway.hold(direction);
        try {
          runtime.submitTurn(
              new TurnCommand.Append(
                  parentId,
                  owner,
                  UUID.randomUUID(),
                  identity.controlId(),
                  AgentMessage.user(direction)),
              AcceptancePreflight.IDENTITY);
          awaitTrue(
              () -> echoGateway.started(direction),
              "parent must be generating the competing continuation call");
          if (mode.equals("RACE_COMPLETE_FIRST")) {
            echoGateway.release(heldPrompt);
            awaitTrue(
                () -> requireJoin(store, jobId).matched(),
                "child convergence must win before the continuation is accepted");
          }
          echoGateway.release(direction);
          String expectedKind = mode.equals("RACE_APPEND_FIRST") ? "job.appended" : "job.started";
          awaitTrue(
              () ->
                  runtime.getThreadHistory(parentId).path().entries().stream()
                      .anyMatch(
                          entry ->
                              entry.payload() instanceof MessagePayload message
                                  && message.toolResultMetadata() != null
                                  && !message.toolResultMetadata().invocationId().equals(jobId)
                                  && message.message().contents().stream()
                                      .anyMatch(
                                          content ->
                                              content instanceof ToolResultMessageContent result
                                                  && expectedKind.equals(
                                                      HarnessJson.STRICT
                                                          .readTree(result.detailsJson())
                                                          .path("kind")
                                                          .asString()))),
              "continuation result must reflect the winning tree-lock boundary");
          echoGateway.release(heldPrompt);
          int jobs = mode.equals("RACE_APPEND_FIRST") ? 1 : 2;
          awaitTrue(
              () ->
                  resultCommands(parentId).size() == jobs
                      && runtime.getThreadSnapshot(parentId).runtimeStatus()
                          == ThreadRuntimeStatus.IDLE,
              "every accepted message must belong to a Job and settle");
          assertEquals(
              jobs,
              jdbc.queryForObject(
                  "select count(*) from harness_thread_join where child_thread_id = ?",
                  Integer.class,
                  job.childThreadId()));
          assertTrue(
              runtime.getThreadHistory(job.childThreadId()).path().entries().stream()
                  .anyMatch(
                      entry ->
                          entry.payload() instanceof MessagePayload message
                              && message.toString().contains("ACK:racing direction")));
          return;
        } finally {
          echoGateway.release(direction);
        }
      }
      if (mode.startsWith("TASK_APPEND") || mode.equals("NESTED_TASK_APPEND")) {
        if (mode.equals("NESTED_TASK_APPEND")) {
          awaitTrue(
              () ->
                  runtime.getThreadSnapshot(job.childThreadId()).runtimeStatus()
                      == ThreadRuntimeStatus.WAITING,
              "middle child must be waiting for its grandchild");
        }
        awaitTrue(() -> echoGateway.started(heldPrompt), "child must be generating before append");
        runtime.submitTurn(
            new TurnCommand.Append(
                parentId,
                owner,
                UUID.randomUUID(),
                identity.controlId(),
                AgentMessage.user(
                    "ASYNC_RESUME|"
                        + worker.getName()
                        + "|"
                        + job.childThreadId()
                        + "|added direction")),
            AcceptancePreflight.IDENTITY);
        awaitTrue(
            () ->
                runtime.getThreadHistory(parentId).path().entries().stream()
                    .anyMatch(
                        entry ->
                            entry.payload() instanceof MessagePayload message
                                && message.toString().contains("job.appended")),
            "task must acknowledge the append immediately");
        var appendResult =
            runtime.getThreadHistory(parentId).path().entries().stream()
                .filter(
                    entry ->
                        entry.payload() instanceof MessagePayload message
                            && message.toString().contains("job.appended"))
                .map(entry -> (MessagePayload) entry.payload())
                .findFirst()
                .orElseThrow();
        appendedRequest =
            new SubagentTaskRequest(
                appendResult.toolResultMetadata().invocationId(),
                parentId,
                "added direction",
                null,
                job.childThreadId(),
                null,
                "async-task-call",
                null);
        var replay = productionRunner.accept(appendedRequest);
        assertTrue(replay.appended());
        assertEquals(jobId, replay.jobId());
        assertEquals(job.childThreadId(), replay.threadId());
        Long appendInvocationId = appendedRequest.invocationId();
        var replayedBadRole =
            productionRunner.accept(
                new SubagentTaskRequest(
                    appendInvocationId,
                    parentId,
                    "bad role",
                    "another-role",
                    job.childThreadId(),
                    null,
                    "bad",
                    null));
        assertTrue(replayedBadRole.appended());
        assertEquals(jobId, replayedBadRole.jobId());
        SubagentTaskRequest notMine =
            new SubagentTaskRequest(
                nextId(), nextId(), "not mine", null, job.childThreadId(), null, "bad", null);
        assertThrows(
            SubagentTaskRejectedException.class, () -> runtime.appendSubagentTask(notMine));
        assertEquals(
            1,
            jdbc.queryForObject(
                "select count(*) from harness_thread_join where child_thread_id = ?",
                Integer.class,
                job.childThreadId()));
        if (mode.equals("NESTED_TASK_APPEND")) {
          awaitTrue(
              () ->
                  assistantTexts(runtime.getThreadHistory(job.childThreadId()).path().entries())
                      .stream()
                      .anyMatch(text -> text.contains("added direction")),
              "waiting child must respond before the grandchild completes");
          assertFalse(requireJoin(store, jobId).matched());
        }
        var inputs =
            commandsOf(job.childThreadId()).stream()
                .filter(c -> c.type() == ThreadCommandType.USER_MESSAGE)
                .toList();
        assertEquals(2, inputs.size());
        var appended = inputs.getLast();
        if (mode.equals("NESTED_TASK_APPEND")) {
          assertEquals(ThreadCommandState.APPLIED, appended.state());
          assertNull(appended.payload());
          var entries = runtime.getThreadHistory(job.childThreadId()).path().entries();
          var firstStart =
              entries.stream()
                  .filter(e -> e.id().equals(inputs.getFirst().appliedEntryId()))
                  .findFirst()
                  .orElseThrow();
          var appendStart =
              entries.stream()
                  .filter(e -> e.id().equals(appended.appliedEntryId()))
                  .findFirst()
                  .orElseThrow();
          assertEquals(
              ((TurnStartPayload) firstStart.payload()).identity().controlId(),
              ((TurnStartPayload) appendStart.payload()).identity().controlId());
          assertTrue(
              entries.stream()
                  .anyMatch(
                      entry ->
                          entry.payload() instanceof MessagePayload message
                              && message.message().role() == AgentMessageRole.USER
                              && messageText(message.message()).equals("added direction")));
          assertEquals(replay, productionRunner.accept(appendedRequest));
        } else {
          var message = assertInstanceOf(UserMessageCommandPayload.class, appended.payload());
          assertTrue(message.isAppend());
          assertEquals("added direction", messageText(message.message()));
        }
      }
      if (mode.equals("TASK_APPEND_TWO")) {
        awaitTrue(
            () ->
                runtime.getThreadSnapshot(parentId).runtimeStatus() == ThreadRuntimeStatus.WAITING,
            "parent must finish acknowledging first append");
        runtime.submitTurn(
            new TurnCommand.Append(
                parentId,
                owner,
                UUID.randomUUID(),
                identity.controlId(),
                AgentMessage.user(
                    "ASYNC_RESUME|"
                        + worker.getName()
                        + "|"
                        + job.childThreadId()
                        + "|second added direction")),
            AcceptancePreflight.IDENTITY);
        awaitTrue(
            () ->
                commandsOf(job.childThreadId()).stream()
                        .filter(
                            command ->
                                command.payload() instanceof UserMessageCommandPayload message
                                    && message.isAppend())
                        .count()
                    == 2,
            "both appends must be queued");
        var messages =
            commandsOf(job.childThreadId()).stream()
                .filter(
                    command ->
                        command.payload() instanceof UserMessageCommandPayload message
                            && message.isAppend())
                .map(
                    command -> ((UserMessageCommandPayload) command.payload()).message().toString())
                .toList();
        assertTrue(messages.get(0).contains("added direction"));
        assertFalse(messages.get(0).contains("second added direction"));
        assertTrue(messages.get(1).contains("second added direction"));
      }
      if (mode.equals("TASK_APPEND_STOP")) {
        awaitTrue(
            () ->
                runtime.getThreadSnapshot(parentId).runtimeStatus() == ThreadRuntimeStatus.WAITING,
            "parent must finish the append tool batch before stopping");
        runtime.stopTurn(
            TurnControlCommands.stop(
                runtime,
                new StopCommand(parentId, UUID.randomUUID(), threadState(parentId).version())));
        echoGateway.release(heldPrompt);
        awaitTrue(
            () ->
                requireJoin(store, jobId).matched()
                    && runtime.getThreadSnapshot(parentId).runtimeStatus()
                        == ThreadRuntimeStatus.IDLE,
            "stop must converge the appended child without executing queued messages");
        var appends =
            commandsOf(job.childThreadId()).stream()
                .filter(
                    command ->
                        command.payload() instanceof UserMessageCommandPayload message
                            && message.isAppend())
                .toList();
        assertEquals(1, appends.size());
        assertEquals(ThreadCommandState.CANCELLED, appends.getFirst().state());
        assertEquals(
            ThreadExecutionControl.STOPPED, threadState(job.childThreadId()).executionControl());
        assertEquals(ThreadJoinOutcome.CANCELLED, requireJoinReceipt(store, jobId).outcome());
        return;
      }
      if (mode.equals("COMPACTION")) {
        CompactionTestSettings.setKeepRecent(systemSettings);
        for (int index = 0; index < 2; index++) {
          String history = ("history-" + index + " ").repeat(1600);
          runtime.submitTurn(
              new TurnCommand.Append(
                  parentId,
                  owner,
                  UUID.randomUUID(),
                  identity.controlId(),
                  AgentMessage.user(history)),
              AcceptancePreflight.IDENTITY);
          awaitTrue(
              () ->
                  runtime.getThreadSnapshot(parentId).runtimeStatus() == ThreadRuntimeStatus.WAITING
                      && assistantTexts(runtime.getThreadHistory(parentId).path().entries())
                          .stream()
                          .anyMatch(text -> text.contains(history.strip())),
              "parent must finish the appended history while the child stays live");
        }
        String checkpoint = "compact checkpoint";
        echoGateway.contextLimitOnce(checkpoint);
        runtime.submitTurn(
            new TurnCommand.Append(
                parentId,
                owner,
                UUID.randomUUID(),
                identity.controlId(),
                AgentMessage.user(checkpoint)),
            AcceptancePreflight.IDENTITY);
        awaitTrue(
            () ->
                echoGateway.contexts().stream()
                        .anyMatch(
                            text ->
                                text.contains("Running background tasks at compaction commit")
                                    && text.contains(jobId.toString())
                                    && text.contains(job.childThreadId().toString()))
                    && runtime.getThreadSnapshot(parentId).runtimeStatus()
                        == ThreadRuntimeStatus.WAITING,
            "a post-compaction model request must retain the authoritative running Job inventory");
        assertFalse(requireJoin(store, jobId).matched());
      }
      if (mode.equals("APPEND")) {
        runtime.submitTurn(
            new TurnCommand.Append(
                parentId,
                owner,
                UUID.randomUUID(),
                identity.controlId(),
                AgentMessage.user("additional direction while waiting")),
            AcceptancePreflight.IDENTITY);
        awaitTrue(
            () ->
                assistantTexts(runtime.getThreadHistory(parentId).path().entries()).stream()
                    .anyMatch(text -> text.contains("ACK:additional direction while waiting")),
            "waiting execution must answer appended input before the child completes");
        assertFalse(requireJoin(store, jobId).matched());
      }
      if (mode.equals("FAILED")) {
        echoGateway.fail(childPrompt);
      }
      if (mode.equals("CANCELLED") || mode.equals("STOPPED")) {
        Long stopped = mode.equals("STOPPED") ? parentId : job.childThreadId();
        runtime.stopTurn(
            TurnControlCommands.stop(
                runtime,
                new StopCommand(stopped, UUID.randomUUID(), threadState(stopped).version())));
        echoGateway.release(heldPrompt);
        awaitTrue(
            () ->
                requireJoin(store, jobId).matched()
                    && runtime.getThreadSnapshot(parentId).runtimeStatus()
                        == ThreadRuntimeStatus.IDLE,
            "cancellation must settle without a new parent step");
        awaitTrue(
            () ->
                resultCommands(parentId).size() == 1
                    && resultCommands(parentId).getFirst().state() == ThreadCommandState.APPLIED,
            "non-waking cancellation must be recorded at the closed-step boundary");
        assertEquals(ThreadJoinOutcome.CANCELLED, requireJoinReceipt(store, jobId).outcome());
        assertEquals(
            before.stream().filter(entry -> entry.payload() instanceof TurnStartPayload).count(),
            runtime.getThreadHistory(parentId).path().entries().stream()
                .filter(entry -> entry.payload() instanceof TurnStartPayload)
                .count());
        assertEquals(1, resultCommands(parentId).size());
        assertEquals(ThreadCommandState.APPLIED, resultCommands(parentId).getFirst().state());
        assertEquals(
            mode.equals("STOPPED")
                ? ThreadExecutionControl.STOPPED
                : ThreadExecutionControl.RUNNABLE,
            threadState(parentId).executionControl());
        return;
      }
      if (mode.equals("SIMULTANEOUS")) {
        awaitTrue(
            () -> echoGateway.started(heldPrompt) && echoGateway.started(secondPrompt),
            "both child model requests must be admitted");
        callsBeforeCompletion = echoGateway.calls();
        pauseParent.set(true);
        echoGateway.release(heldPrompt);
        echoGateway.release(secondPrompt);
        awaitTrue(
            () -> resultCommands(parentId).size() == 2,
            "both results must queue before the parent INPUT boundary");
        releaseParent.countDown();
      } else if (mode.equals("SEQUENTIAL")) {
        echoGateway.release(heldPrompt);
        awaitTrue(
            () ->
                resultCommands(parentId).size() == 1
                    && runtime.getThreadSnapshot(parentId).runtimeStatus()
                        == ThreadRuntimeStatus.WAITING,
            "the first result must wake once while the second task stays live");
        assertFalse(requireJoin(store, initialJobs.get(1)).matched());
        echoGateway.release(secondPrompt);
      }
      echoGateway.release(heldPrompt);
      awaitTrue(
          () ->
              requireJoin(store, jobId).matched()
                  && runtime.getThreadSnapshot(parentId).runtimeStatus()
                      == ThreadRuntimeStatus.IDLE,
          "child completion must wake the parent and converge");
      assertTrue(runtime.getThreadSnapshot(parentId).jobs().isEmpty());
      var after = runtime.getThreadHistory(parentId).path().entries();
      assertEquals(pair ? 2 : 1, resultCommands(parentId).size());
      assertEquals(
          mode.equals("FAILED")
              ? ThreadJoinOutcome.ERROR
              : mode.equals("CANCEL_ONE")
                  ? ThreadJoinOutcome.CANCELLED
                  : ThreadJoinOutcome.COMPLETED,
          requireJoinReceipt(store, jobId).outcome());
      if (appendedRequest != null) {
        var replayAfterCompletion = productionRunner.accept(appendedRequest);
        assertTrue(replayAfterCompletion.appended());
        assertEquals(job.childThreadId(), replayAfterCompletion.threadId());
        assertEquals(jobId, replayAfterCompletion.jobId());
        assertEquals(
            1,
            jdbc.queryForObject(
                "select count(*) from harness_thread_join where child_thread_id = ?",
                Integer.class,
                job.childThreadId()));
      }
      if (mode.startsWith("TASK_APPEND")) {
        assertTrue(requireJoinReceipt(store, jobId).report().contains("added direction"));
        assertEquals(1, resultCommands(parentId).size());
      }
      if (!mode.equals("NESTED_TASK_APPEND")
          && !mode.startsWith("TASK_APPEND")
          && !mode.equals("SIMULTANEOUS")
          && !mode.equals("NESTED_CANCEL")
          && !mode.equals("DEFAULT_DEPTH")) {
        assertTrue(
            assistantTexts(after)
                .getLast()
                .contains(
                    mode.equals("FAILED")
                        ? "controlled failure"
                        : "ACK:" + (pair ? secondPrompt : heldPrompt)),
            () -> assistantTexts(after).getLast());
      } else if (mode.equals("SIMULTANEOUS")) {
        assertEquals(callsBeforeCompletion + 1, echoGateway.calls());
        var notifications =
            after.stream().filter(entry -> entry.payload() instanceof NotificationPayload).toList();
        assertEquals(2, notifications.size());
        Map<Long, Entry> byId = after.stream().collect(Collectors.toMap(Entry::id, entry -> entry));
        List<Entry> starts = new ArrayList<>();
        for (Entry notification : notifications) {
          Entry current = notification;
          while (!(current.payload() instanceof TurnStartPayload)) {
            current = byId.get(current.parentEntryId());
          }
          assertEquals(TurnStartReason.INPUT, ((TurnStartPayload) current.payload()).reason());
          starts.add(current);
        }
        assertEquals(starts.getFirst().id(), starts.getLast().id());
      }
      assertEquals(identity, TurnControlCommands.identity(runtime, parentId));
      assertEquals(
          pair ? 2 : 1,
          jdbc.queryForObject(
              "select count(*) from harness_thread_join where parent_thread_id = ? and delivery = 'NOTIFY_PARENT'",
              Integer.class,
              parentId));
      if (!mode.equals("COMPACTION")) {
        long beforeSteps =
            before.stream().filter(entry -> entry.payload() instanceof TurnStartPayload).count();
        long afterSteps =
            after.stream().filter(entry -> entry.payload() instanceof TurnStartPayload).count();
        assertEquals(
            beforeSteps
                + (mode.equals("TASK_APPEND_TWO")
                    ? 5
                    : (mode.equals("TASK_APPEND") || mode.equals("NESTED_TASK_APPEND"))
                        ? 3
                        : mode.equals("SEQUENTIAL") || mode.equals("APPEND") ? 2 : 1),
            afterSteps);
      }
      if (mode.equals("NESTED")) {
        assertEquals(
            2,
            jdbc.queryForObject(
                "select count(*) from harness_thread_join where parent_thread_id in (?, ?)",
                Integer.class,
                parentId,
                job.childThreadId()));
        assertEquals(
            ThreadRuntimeStatus.IDLE,
            runtime.getThreadSnapshot(job.childThreadId()).runtimeStatus());
      }
      if (mode.equals("NESTED_CANCEL")) {
        // 用户取消叶子时，其直接上级是仍在等待结果的内部子 Agent：继续运行一步完成正常汇报（不直接打扰 root）。
        assertEquals(
            middleSteps + 1,
            runtime.getThreadHistory(job.childThreadId()).path().entries().stream()
                .filter(entry -> entry.payload() instanceof TurnStartPayload)
                .count());
        assertEquals(
            ThreadRuntimeStatus.IDLE,
            runtime.getThreadSnapshot(job.childThreadId()).runtimeStatus());
        assertEquals(ThreadJoinOutcome.COMPLETED, requireJoinReceipt(store, jobId).outcome());
        assertEquals(1, resultCommands(job.childThreadId()).size());
      }
      if (mode.equals("CANCEL_ONE")) {
        var statuses =
            after.stream()
                .filter(entry -> entry.payload() instanceof NotificationPayload)
                .map(entry -> ((NotificationPayload) entry.payload()).job().status())
                .toList();
        assertEquals(List.of(JobStatus.CANCELLED, JobStatus.COMPLETED), statuses);
      }
      if (mode.equals("RESUME")) {
        Long oldTerminal = requireJoin(store, jobId).terminalEntryId();
        runtime.submitTurn(
            new TurnCommand.Start(
                parentId,
                owner,
                UUID.randomUUID(),
                headEntryId(parentId),
                null,
                AgentMessage.user(
                    "ASYNC_RESUME|"
                        + worker.getName()
                        + "|"
                        + job.childThreadId()
                        + "|continued report"),
                identity.agent(),
                identity.placement(),
                identity.spaceId()),
            AcceptancePreflight.IDENTITY);
        awaitTrue(
            () -> {
              var status = runtime.getThreadSnapshot(parentId).runtimeStatus();
              if (status == ThreadRuntimeStatus.IDLE) {
                assertEquals(
                    2,
                    resultCommands(parentId).size(),
                    () ->
                        echoGateway.inputs().toString()
                            + runtime.getThreadHistory(parentId).path().entries().stream()
                                .filter(
                                    entry ->
                                        (entry.payload() instanceof AssistantErrorPayload
                                            || entry.payload() instanceof MessagePayload))
                                .map(entry -> entry.payload().toString())
                                .toList());
              }
              return resultCommands(parentId).size() == 2 && status == ThreadRuntimeStatus.IDLE;
            },
            "completed child history must be reused by a new Job");
        var jobs =
            jdbc.queryForList(
                "select invocation_id from harness_thread_join where parent_thread_id = ?",
                Long.class,
                parentId);
        assertEquals(2, jobs.size());
        Long second = jobs.stream().filter(id -> !id.equals(jobId)).findFirst().orElseThrow();
        assertEquals(job.childThreadId(), requireJoin(store, second).childThreadId());
        assertEquals(oldTerminal, requireJoin(store, jobId).terminalEntryId());
        assertTrue(requireJoinReceipt(store, second).report().contains("continued report"));
      }
    } finally {
      if (mode.equals("CANCEL_DURING_REPLY")) {
        echoGateway.release("reply:" + rootPrompt);
      }
      if (mode.equals("DEFAULT_DEPTH")) {
        echoGateway.release("reply:" + childPrompt);
      }
      releaseParent.countDown();
      if (pair) {
        echoGateway.release(secondPrompt);
      }
      echoGateway.release(heldPrompt);
    }
  }

  // ------------------------------------------------------------------ fixture

  private AgentCreateDTO builtinAgent(String name, List<Long> subagentIds) {
    AgentCreateDTO dto = new AgentCreateDTO();
    dto.setName(name + "-" + UUID.randomUUID());
    dto.setDriver("builtin");
    dto.setDefaultModelId(
        jdbc.queryForObject(
            "select id from model where name = 'acceptance-stub' and owner_user_id = ?",
            Long.class,
            frozenAgent.ownerId()));
    dto.setVariant("default");
    dto.setSubagentIds(subagentIds);
    return dto;
  }

  private AgentUpdateDTO builtinAgentUpdate(long version, List<Long> subagentIds) {
    AgentUpdateDTO dto = new AgentUpdateDTO();
    dto.setExpectedVersion(version);
    dto.setDriver("builtin");
    dto.setDefaultModelId(
        jdbc.queryForObject(
            "select id from model where name = 'acceptance-stub' and owner_user_id = ?",
            Long.class,
            frozenAgent.ownerId()));
    dto.setVariant("default");
    dto.setSubagentIds(subagentIds);
    return dto;
  }

  private TurnIdentity placedTurnIdentity(Long threadId, AgentRuntime agent) {
    return Objects.requireNonNull(
        new TransactionTemplate(transactionManager)
            .execute(
                status -> {
                  var grant =
                      turnAuthorization.lockStart(agent.ownerId(), threadId, agent.agentId());
                  return new TurnIdentity(
                      nextId(),
                      agent.ownerId(),
                      grant.spaceId(),
                      AgentRuntimeAdapter.ref(agent),
                      grant.placement(),
                      List.of(),
                      jdbc.queryForObject(
                          "select coalesce(pg_sequence_last_value('studio_authorization_epoch'), 0)",
                          Long.class));
                }));
  }

  private void lockDelegation(Long rootThreadId, TurnIdentity parent, Long childAgentId) {
    new TransactionTemplate(transactionManager)
        .executeWithoutResult(
            status -> turnAuthorization.lockDelegation(rootThreadId, parent, childAgentId));
  }

  private static List<Long> childDelegationPath(TurnIdentity parent) {
    var path = new ArrayList<>(parent.delegationPath());
    path.add(parent.agent().agentId());
    return path;
  }

  private AgentRuntime resolveAgent(Long agentId) {
    return new TransactionTemplate(transactionManager)
        .execute(status -> agentSnapshots.resolve(agentId, null));
  }

  private void acceptPlacedRootSession(
      Long sessionId,
      Long threadId,
      AgentRuntime agent,
      Long spaceId,
      Long environmentId,
      int position,
      String prompt) {
    runtime
        .createSession(
            sessionId,
            threadId,
            "Delegation revocation",
            new BranchSettings(agent.agentId(), agent.executionOverride()),
            new OpeningTurn(
                agent.ownerId(),
                UUID.randomUUID(),
                agent.executionOverride(),
                AgentMessage.user(prompt),
                AgentRuntimeAdapter.ref(agent),
                null,
                spaceId,
                null),
            ignored ->
                jdbc.update(
                    """
                    insert into chat_space_session (workspace_mode, group_id,
                        space_id, session_id, position, environment_id, cwd, created_by_user_id)
                    values ('EXISTING',(select id from chat_space_group where kind='ROOT' and space_id=?),?, ?, ?, ?, '/workspace', ?)
                    """,
                    spaceId,
                    spaceId,
                    sessionId,
                    position,
                    environmentId,
                    agent.ownerId()),
            AcceptancePreflight.IDENTITY)
        .orElseThrow();
  }

  private void assertRevokedBoundary(Long threadId) {
    var request = commandsOf(threadId).getFirst().stopRequestId();
    Long boundaryId =
        store.readSnapshot(
            tx -> tx.stops().findReceipt(threadId, request).orElseThrow().stopBoundaryEntryId());
    assertStoppedHead(threadId, boundaryId);
    var boundary = store.readSnapshot(tx -> tx.entries().find(boundaryId).orElseThrow().payload());
    TurnEndReason reason =
        boundary instanceof StopPayload stop
            ? stop.reason()
            : assertInstanceOf(TurnEndPayload.class, boundary).reason();
    assertEquals(TurnEndReason.ACCESS_REVOKED, reason);
  }

  /** 接受一个根 Session（无执行父关系）。 */
  private void acceptRootSession(Long sessionId, Long threadId, String prompt) {
    var accepted =
        runtime
            .createSession(
                sessionId,
                threadId,
                "Join test",
                new BranchSettings(frozenAgent.agentId(), frozenAgent.executionOverride()),
                new OpeningTurn(
                    frozenAgent.ownerId(),
                    UUID.randomUUID(),
                    frozenAgent.executionOverride(),
                    AgentMessage.user(prompt),
                    AgentRuntimeAdapter.ref(frozenAgent),
                    null,
                    unplacedSpaceId,
                    null),
                ignored -> {},
                AcceptancePreflight.IDENTITY)
            .orElseThrow();
    assertEquals(threadId, accepted.threadId());
  }

  /** 以真实 Join 接受一个新子任务：子命令与 Join 必须在同一事务内建立。 */
  private ThreadState acceptChildSession(
      Long parentThreadId, Long invocationId, Long expectedParentHeadEntryId, String prompt) {
    return acceptedChildSession(
        parentThreadId, invocationId, expectedParentHeadEntryId, prompt, MAX_DEPTH);
  }

  /** 指定深度配额的子执行接受。 */
  private ThreadState acceptedChildSession(
      Long parentThreadId,
      Long invocationId,
      Long expectedParentHeadEntryId,
      String prompt,
      int maxDepth) {
    SubagentTaskReceipt receipt =
        runtime.startSubagentTask(
            childTaskStart(
                parentThreadId, prompt, invocationId, expectedParentHeadEntryId, maxDepth));
    ThreadState accepted = runtime.findThreadState(receipt.threadId()).orElseThrow();
    assertEquals(2L, accepted.nextCommandSequence());
    return accepted;
  }

  /** 续用已收敛的子 Thread：开始新任务（或运行中追加）并返回任务 Join id。 */
  private Long acceptOnThread(Long threadId, String prompt) {
    Long parentId = threadState(threadId).parentThreadId();
    Long invocation = nextId();
    return runtime
        .startSubagentTask(
            resumeTaskStart(threadId, parentId, invocation, prompt, headEntryId(parentId)))
        .jobId();
  }

  private SubagentTaskStart childTaskStart(
      Long parentThreadId,
      String prompt,
      Long invocationId,
      Long expectedParentHeadEntryId,
      int maxDepth) {
    SubagentTaskRequest request =
        new SubagentTaskRequest(
            invocationId,
            parentThreadId,
            prompt,
            "agent",
            null,
            "Agent execution",
            null,
            childThreadId(invocationId));
    return new SubagentTaskStart(
        request,
        expectedParentHeadEntryId,
        frozenAgent.agentId(),
        maxDepth,
        MAX_CONCURRENT_CHILDREN,
        MAX_CONCURRENT_THREADS,
        (thread, epoch) -> childInput(thread, prompt, invocationId, epoch));
  }

  private SubagentTaskStart resumeTaskStart(
      Long threadId,
      Long parentThreadId,
      Long invocationId,
      String prompt,
      Long expectedParentHeadEntryId) {
    SubagentTaskRequest request =
        new SubagentTaskRequest(
            invocationId, parentThreadId, prompt, "agent", threadId, "Agent execution", null, null);
    return new SubagentTaskStart(
        request,
        expectedParentHeadEntryId,
        frozenAgent.agentId(),
        MAX_DEPTH,
        MAX_CONCURRENT_CHILDREN,
        MAX_CONCURRENT_THREADS,
        (thread, epoch) -> childInput(thread, prompt, invocationId, epoch));
  }

  private UserMessageCommandPayload childInput(
      ThreadState thread, String prompt, Long invocationId, long epoch) {
    var identity =
        new TurnIdentity(
            invocationId,
            frozenAgent.ownerId(),
            unplacedSpaceId,
            AgentRuntimeAdapter.ref(frozenAgent),
            null,
            List.of(),
            epoch);
    return new UserMessageCommandPayload(
        AgentMessage.user(prompt),
        identity,
        new BranchSettings(frozenAgent.agentId(), frozenAgent.executionOverride()),
        null);
  }

  private Long childThreadId(Long invocationId) {
    return childCandidates.computeIfAbsent(invocationId, ignored -> nextId());
  }

  /**
   * 为一个用例启动自持的真实 dispatcher：使用真实 Processor 与私有 executor，periodic poll 收紧到 20ms，因此只要 durable work
   * 存在就会收敛；用例结束由 {@link #stopTestDispatchers()} 停止，调度状态绝不跨用例共享。
   */
  private HarnessWorkDispatcher startTestDispatcher() {
    return startTestDispatcher(threadProcessor::process);
  }

  private HarnessWorkDispatcher startTestDispatcher(Consumer<ClaimedWork> threadHandler) {
    Duration lease = Duration.ofSeconds(30);
    HarnessWorkDispatcherConfig config =
        new HarnessWorkDispatcherConfig(lease, Duration.ofMillis(20), Duration.ofMillis(20), 64);
    ExecutorService drainExecutor =
        Executors.newSingleThreadExecutor(daemonThreads("thread-join-test-drain-"));
    ExecutorService workerExecutor =
        new ThreadPoolExecutor(
            4,
            4,
            60L,
            TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(64),
            daemonThreads("thread-join-test-worker-"),
            new ThreadPoolExecutor.AbortPolicy());
    ScheduledExecutorService pollScheduler =
        Executors.newSingleThreadScheduledExecutor(daemonThreads("thread-join-test-poll-"));
    testExecutors.add(drainExecutor);
    testExecutors.add(workerExecutor);
    testExecutors.add(pollScheduler);
    HarnessWorkDispatcher dispatcher =
        new HarnessWorkDispatcher(
            UUID.randomUUID(),
            store,
            config,
            drainExecutor,
            workerExecutor,
            pollScheduler,
            Map.of(
                WorkTargetType.THREAD,
                threadHandler,
                BuiltinWorkType.MODEL,
                modelProcessor::process,
                WorkTargetType.TOOL,
                toolProcessor::process));
    testDispatchers.add(dispatcher);
    dispatcher.start();
    return dispatcher;
  }

  private static ThreadFactory daemonThreads(String prefix) {
    AtomicInteger counter = new AtomicInteger();
    return runnable -> {
      Thread thread = new Thread(runnable, prefix + counter.incrementAndGet());
      thread.setDaemon(true);
      return thread;
    };
  }

  private ThreadState threadState(Long threadId) {
    return store.transaction(tx -> tx.threads().find(threadId).orElseThrow());
  }

  private Long headEntryId(Long threadId) {
    return threadState(threadId).headEntryId();
  }

  private List<ThreadCommand> commandsOf(Long threadId) {
    return store.transaction(tx -> loadCommandsByThread(tx, threadId));
  }

  /** 父 Thread 上已入队的 join 结果交付命令（NOTIFICATION/JOB_RESULT），按 sequence 升序。 */
  private List<ThreadCommand> resultCommands(Long parentThreadId) {
    return commandsOf(parentThreadId).stream().filter(this::isJobResultNotification).toList();
  }

  private boolean isJobResultNotification(ThreadCommand command) {
    if (command.type() != ThreadCommandType.NOTIFICATION) {
      return false;
    }
    return notificationOf(command).kind() == NotificationKind.JOB_RESULT;
  }

  /** 读取通知的结构化内容：未应用命令读 payload，已应用命令读其 NOTIFICATION 条目。 */
  private NotificationPayload notificationOf(ThreadCommand command) {
    if (command.appliedEntryId() != null) {
      return store.transaction(
          tx ->
              assertInstanceOf(
                  NotificationPayload.class,
                  tx.entries().find(command.appliedEntryId()).orElseThrow().payload()));
    }
    NotificationCommandPayload payload =
        assertInstanceOf(NotificationCommandPayload.class, command.payload());
    return payload.notification();
  }

  private boolean hasWork(WorkTargetType type, Long targetId) {
    return store.transaction(tx -> tx.work().find(new WorkTarget(type, targetId)).isPresent());
  }

  /**
   * 断言停止边界是 Stop 回执给出的 STOP 控制 Entry 或 {@code STOPPED} 非 continuation TURN_END，且位于当前 head 路径上。
   * 停止后历史可继续 append（例如 NOTIFICATION），因此边界只保证是 head 的祖先（含自身），不要求恰为当前 head。
   */
  private void assertStoppedHead(Long threadId, Long expectedBoundaryEntryId) {
    store.transaction(
        tx -> {
          ThreadState thread = tx.threads().find(threadId).orElseThrow();
          assertTrue(
              tx.entries().loadPath(thread.headEntryId()).entries().stream()
                  .anyMatch(entry -> entry.id().equals(expectedBoundaryEntryId)),
              "stop boundary must be on the current head path");
          var payload = tx.entries().find(expectedBoundaryEntryId).orElseThrow().payload();
          if (!(payload instanceof StopPayload)) {
            TurnEndPayload boundary = assertInstanceOf(TurnEndPayload.class, payload);
            assertEquals(TurnEndOutcome.STOPPED, boundary.outcome());
            assertFalse(boundary.continueModel());
          }
          return null;
        });
  }

  /** 从一次 Stop 的完整受影响集合中取出目标 Thread 自己的停止边界。 */
  private static Long stopBoundaryEntryId(StopResult stop, Long threadId) {
    return receipt(stop, threadId).stopBoundaryEntryId();
  }

  /** 取出某个节点的停止回执；缺失即断言失败。 */
  private static StoppedThreadReceipt receipt(StopResult stop, Long threadId) {
    for (StoppedThreadReceipt receipt : stop.stoppedThreads()) {
      if (receipt.threadId().equals(threadId)) {
        return receipt;
      }
    }
    throw new AssertionError("stop result carries no receipt for thread " + threadId);
  }

  /**
   * 与 Runtime 相同的确定派生：子节点的停止请求 id = {@code nameUUID(rootStopRequestId + ":" + childThreadId)}。 每个
   * Thread 持有独立回执身份，子节点不重用 root 的 id。
   */
  private static UUID derivedChildStopRequestId(UUID rootStopRequestId, Long childThreadId) {
    return UUID.nameUUIDFromBytes(
        (rootStopRequestId + ":" + childThreadId).getBytes(StandardCharsets.UTF_8));
  }

  private String resultMessageText(ThreadCommand command) {
    return NotificationText.render(notificationOf(command));
  }

  /**
   * 断言一条 join 结果交付命令的 typed 身份：target 是 {@code command.threadId()}，source 与 notificationId 在
   * payload，JOB_RESULT 命名空间的幂等键由 invocationId 派生，requestHash 与 payload 一致。
   */
  private void assertSubagentDelivery(
      ThreadCommand command, Long expectedTarget, Long expectedSource, Long expectedInvocationId) {
    assertEquals(expectedTarget, command.threadId(), "result command target");
    assertEquals(ThreadCommandType.NOTIFICATION, command.type());
    assertEquals(
        CommandKeyKind.JOB_RESULT.forInvocation(expectedInvocationId),
        command.idempotencyKey(),
        "idempotencyKey must be derived from the invocationId");
    NotificationPayload payload = notificationOf(command);
    assertEquals(NotificationKind.JOB_RESULT, payload.kind());
    assertEquals(expectedInvocationId.toString(), payload.job().jobId());
    assertEquals(JobSource.KK, payload.job().source());
    assertEquals(expectedSource, payload.sourceThreadId(), "result command source");
    assertEquals(
        ThreadJoinCompletion.notificationId(expectedInvocationId),
        payload.notificationId(),
        "notificationId must be derived from the invocationId");
    assertEquals(
        ThreadCommandPayloadJsonCodec.requestHash(new NotificationCommandPayload(payload)),
        command.requestHash(),
        "requestHash must match the typed payload");
  }

  /** 用标准命名空间非感知 DOM 解析器解析交付 XML，验证信封本身是合法 XML。 */
  private static Document parseXml(String xml) throws Exception {
    DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
    factory.setNamespaceAware(false);
    return factory.newDocumentBuilder().parse(new InputSource(new StringReader(xml)));
  }

  /** 返回 root 下同名直接子元素的文本内容；缺失返回 null。 */
  private static String directChildText(Element root, String tag) {
    NodeList children = root.getChildNodes();
    for (int index = 0; index < children.getLength(); index++) {
      Node node = children.item(index);
      if (node.getNodeType() == Node.ELEMENT_NODE && node.getNodeName().equals(tag)) {
        return node.getTextContent();
      }
    }
    return null;
  }

  private static String messageText(AgentMessage message) {
    StringBuilder text = new StringBuilder();
    for (AgentMessageContent content : message.contents()) {
      if (content instanceof TextMessageContent value) {
        text.append(value.text());
      }
    }
    return text.toString();
  }

  private static List<String> assistantTexts(List<Entry> entries) {
    List<String> texts = new ArrayList<>();
    for (Entry entry : entries) {
      if (!(entry.payload() instanceof MessagePayload message)
          || message.message().role() != AgentMessageRole.ASSISTANT) {
        continue;
      }
      texts.add(messageText(message.message()));
    }
    return texts;
  }

  private int count(String table, String column, Long value) {
    Integer count =
        jdbc.queryForObject(
            "select count(*) from " + table + " where " + column + " = ?", Integer.class, value);
    return count == null ? 0 : count;
  }

  private static void awaitTrue(BooleanSupplier condition, String message) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(AWAIT_SECONDS);
    while (System.nanoTime() < deadline) {
      if (condition.getAsBoolean()) {
        return;
      }
      try {
        Thread.sleep(20);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException("interrupted while waiting for: " + message, interrupted);
      }
    }
    throw new AssertionError("timed out waiting for: " + message);
  }

  @Test
  void userCancelOfChildUnderMainAgentWritesOnlyNonWakingEntryAndNeverCreatesTurn()
      throws Exception {
    Long rootSessionId = nextId();
    Long rootThreadId = nextId();
    acceptRootSession(rootSessionId, rootThreadId, "root initial");
    startTestDispatcher();
    awaitTrue(
        () -> runtime.getThreadSnapshot(rootThreadId).runtimeStatus() == ThreadRuntimeStatus.IDLE,
        "root initial turn completes before child is created");
    stopTestDispatchers();

    Long childInvocation = nextId();
    Long childThreadId = childThreadId(childInvocation);
    acceptChildSession(rootThreadId, childInvocation, headEntryId(rootThreadId), "child work");
    long rootTurnStartsBefore = countTurnStarts(rootThreadId);
    long rootMessagesBefore = countMessages(rootThreadId);

    var activeRoot = runtime.findActiveThreadTurn(rootThreadId).orElseThrow();
    runtime.cancelJob(
        rootThreadId,
        JobSource.KK,
        childInvocation.toString(),
        activeRoot.actorId(),
        activeRoot.controlId());

    assertEquals(ThreadExecutionControl.STOPPED, threadState(childThreadId).executionControl());
    assertEquals(ThreadExecutionControl.RUNNABLE, threadState(rootThreadId).executionControl());
    assertEquals(
        JobCancelReason.USER,
        stopReasonFor(childThreadId),
        "user cancel source persisted on receipt");
    List<ThreadCommand> results = resultCommands(rootThreadId);
    assertEquals(1, results.size());
    NotificationPayload queuedNotice = notificationOf(results.getFirst());
    assertEquals(JobStatus.CANCELLED, queuedNotice.job().status());
    assertEquals(JobCancelReason.USER, queuedNotice.job().cancelReason());
    assertFalse(ThreadKind.USER.wakesModelFor(queuedNotice));
    assertFalse(
        store.<Boolean>transaction(
            tx ->
                ThreadInputDemand.hasInputDemand(
                    tx, tx.threads().find(rootThreadId).orElseThrow())));

    // 竞态/重复取消：Join 已冻结后再次取消直接按已完成返回，绝不产生第二条结果。
    assertEquals(
        "Already finished.", runtime.cancelOwnJob(rootThreadId, childInvocation.toString()));
    assertEquals(1, resultCommands(rootThreadId).size());

    startTestDispatcher();
    awaitTrue(
        () ->
            resultCommands(rootThreadId).stream()
                .allMatch(c -> c.state() == ThreadCommandState.APPLIED),
        "passive cancellation receipt is written to history");
    EntryPath rootPath = runtime.getThreadHistory(rootThreadId).path();
    assertEquals(
        rootTurnStartsBefore, countTurnStarts(rootThreadId), "cancel must not open a Turn");
    assertTrue(
        rootPath.entries().stream()
            .anyMatch(
                e ->
                    e.payload() instanceof NotificationPayload n
                        && n.job() != null
                        && n.job().cancelReason() == JobCancelReason.USER));
    assertEquals(
        rootMessagesBefore, countMessages(rootThreadId), "cancel Entry is not an assistant reply");
  }

  @Test
  void userCancelOfGrandchildOnlyNotifiesDirectSubagentParentWhichContinuesToReport() {
    Long rootThreadId = nextId();
    acceptRootSession(nextId(), rootThreadId, "root work");
    Long midInvocation = nextId();
    Long midThreadId = childThreadId(midInvocation);
    acceptChildSession(rootThreadId, midInvocation, headEntryId(rootThreadId), "mid work");
    Long leafInvocation = nextId();
    Long leafThreadId = childThreadId(leafInvocation);
    acceptChildSession(midThreadId, leafInvocation, headEntryId(midThreadId), "leaf work");

    var midActive = runtime.findActiveThreadTurn(midThreadId).orElseThrow();
    runtime.cancelJob(
        midThreadId,
        JobSource.KK,
        leafInvocation.toString(),
        midActive.actorId(),
        midActive.controlId());

    assertEquals(ThreadExecutionControl.STOPPED, threadState(leafThreadId).executionControl());
    assertEquals(ThreadExecutionControl.RUNNABLE, threadState(midThreadId).executionControl());
    assertEquals(ThreadExecutionControl.RUNNABLE, threadState(rootThreadId).executionControl());
    assertEquals(JobCancelReason.USER, stopReasonFor(leafThreadId));

    List<ThreadCommand> midResults = resultCommands(midThreadId);
    assertEquals(1, midResults.size());
    NotificationPayload midNotice = notificationOf(midResults.getFirst());
    assertEquals(JobCancelReason.USER, midNotice.job().cancelReason());
    assertEquals(leafThreadId, midNotice.sourceThreadId());
    assertTrue(ThreadKind.SUBAGENT.wakesModelFor(midNotice));

    // 不越级通知：root 没有收到 leaf 的结果，mid 对 root 的 Join 也尚未结算。
    assertTrue(resultCommands(rootThreadId).isEmpty());
    assertFalse(requireJoin(store, midInvocation).matched());

    startTestDispatcher();
    awaitTrue(
        () -> resultCommands(rootThreadId).size() == 1,
        "mid continues after grandchild user-cancel and delivers its own normal report to root");
    ThreadCommand rootDelivery = resultCommands(rootThreadId).getFirst();
    NotificationPayload rootNotice = notificationOf(rootDelivery);
    assertEquals(midThreadId, rootNotice.sourceThreadId());
    assertEquals(JobStatus.COMPLETED, rootNotice.job().status());
    assertNull(rootNotice.job().cancelReason());
    assertTrue(requireJoin(store, leafInvocation).matched());
  }

  @Test
  void modelCancelOfSubagentDoesNotWakeSubagentParentAndCascadeReceiptsDoNotWake() {
    Long rootThreadId = nextId();
    acceptRootSession(nextId(), rootThreadId, "root work");
    Long midInvocation = nextId();
    Long midThreadId = childThreadId(midInvocation);
    acceptChildSession(rootThreadId, midInvocation, headEntryId(rootThreadId), "mid work");
    Long leafInvocation = nextId();
    Long leafThreadId = childThreadId(leafInvocation);
    acceptChildSession(midThreadId, leafInvocation, headEntryId(midThreadId), "leaf work");
    Long grandInvocation = nextId();
    Long grandThreadId = childThreadId(grandInvocation);
    acceptedChildSession(
        leafThreadId, grandInvocation, headEntryId(leafThreadId), "grandchild work", MAX_DEPTH + 1);

    assertEquals(
        "Cancellation requested.", runtime.cancelOwnJob(midThreadId, leafInvocation.toString()));

    assertEquals(ThreadExecutionControl.STOPPED, threadState(leafThreadId).executionControl());
    assertEquals(ThreadExecutionControl.STOPPED, threadState(grandThreadId).executionControl());
    assertEquals(ThreadExecutionControl.RUNNABLE, threadState(midThreadId).executionControl());
    assertEquals(JobCancelReason.MODEL, stopReasonFor(leafThreadId));
    assertEquals(JobCancelReason.OWNER_STOPPED, stopReasonFor(grandThreadId));

    // 模型取消给直接上级子 Agent：写通知事实但不唤醒；用户/模型语义一致由 JobReceipt.cancelReason 承载。
    List<ThreadCommand> midResults = resultCommands(midThreadId);
    assertEquals(1, midResults.size());
    NotificationPayload midNotice = notificationOf(midResults.getFirst());
    assertEquals(JobCancelReason.MODEL, midNotice.job().cancelReason());
    assertFalse(ThreadKind.SUBAGENT.wakesModelFor(midNotice));

    // 级联停止孙任务：其直接上级 leaf 已 STOPPED，结果直接物化为历史 Entry 而不唤醒。
    EntryPath leafPath = runtime.getThreadHistory(leafThreadId).path();
    assertTrue(
        leafPath.entries().stream()
            .anyMatch(
                e ->
                    e.payload() instanceof NotificationPayload n
                        && n.job() != null
                        && n.job().cancelReason() == JobCancelReason.OWNER_STOPPED));
    assertEquals(
        0, countTurnStarts(leafThreadId), "stopped leaf receives cascade result only as Entry");

    // 不越级通知 root。
    assertTrue(resultCommands(rootThreadId).isEmpty());
  }

  private long countTurnStarts(Long threadId) {
    return runtime.getThreadHistory(threadId).path().entries().stream()
        .filter(e -> e.payload() instanceof TurnStartPayload)
        .count();
  }

  private long countMessages(Long threadId) {
    return runtime.getThreadHistory(threadId).path().entries().stream()
        .filter(e -> e.payload() instanceof MessagePayload)
        .count();
  }

  private JobCancelReason stopReasonFor(Long threadId) {
    return store.transaction(tx -> tx.stops().loadByThread(threadId).getLast().cancelReason());
  }
}
