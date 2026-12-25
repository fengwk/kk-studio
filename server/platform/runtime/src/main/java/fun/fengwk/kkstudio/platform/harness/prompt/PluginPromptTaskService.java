package fun.fengwk.kkstudio.platform.harness.prompt;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoinOutcome;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoinReceipt;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageContent;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.SystemReminder;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinExecution;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.account.StudioUserLock;
import fun.fengwk.kkstudio.platform.catalog.definition.Agent;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRepository;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntime;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntimeReader;
import fun.fengwk.kkstudio.platform.harness.access.PluginPromptTaskOriginBinding;
import fun.fengwk.kkstudio.platform.notification.NotificationInvalidationSource;
import fun.fengwk.kkstudio.platform.plugin.prompt.PluginPromptContent;
import fun.fengwk.kkstudio.platform.plugin.prompt.PluginPromptTaskOrigin;
import fun.fengwk.kkstudio.platform.plugin.prompt.PluginPromptTasks;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginAgentDependencies;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/**
 * Prompt 任务窄端口的宿主实现：直接调用 {@link HarnessRuntime#startPluginTask} 创建或重放 root Session/Thread、源 Prompt
 * 与无父回执 Join，并观察固定 Join 的终态报告。
 *
 * <p>插件只提交受信 system 文本与有序内容片段。宿主把受信文本包裹成前导 {@code <system-reminder>} 段，与内容片段合成唯一一条 USER 命令；媒体片段在
 * Thread 写入后按捕获位置物化为 durable RESOURCE。
 *
 * <p>任务句柄就是可持久化的 root Thread id：插件持久化它即可在重启后恢复同一 Join 与同一固定回执。
 */
@Component
public final class PluginPromptTaskService implements PluginPromptTasks {

  /** timed signal wait 同时兼做 caller-active/deadline 检查的切片：无事件时不读 receipt，但取消/超时最迟在该切片内被察觉。 */
  private static final long CALLER_CHECK_NANOS = Duration.ofMillis(100).toNanos();

  private final ObjectProvider<HarnessRuntime> runtimes;
  private final AgentRepository agents;
  private final AgentRuntimeReader agentRuntimes;
  private final PluginPromptTaskOriginResolver origins;
  private final PluginAgentDependencies pluginAgentDependencies;
  private final StudioUserLock users;
  private final NotificationInvalidationSource threadSnapshots;
  private final PluginPromptResourceBridge resources;
  private final TransactionTemplate transactions;

  @Autowired
  public PluginPromptTaskService(
      ObjectProvider<HarnessRuntime> runtimes,
      AgentRepository agents,
      AgentRuntimeReader agentRuntimes,
      PluginPromptTaskOriginResolver origins,
      PluginAgentDependencies pluginAgentDependencies,
      StudioUserLock users,
      @Qualifier("threadSnapshotInvalidationSource") NotificationInvalidationSource threadSnapshots,
      PluginPromptResourceBridge resources,
      PlatformTransactionManager transactionManager) {
    this.runtimes = Objects.requireNonNull(runtimes, "runtimes");
    this.agents = Objects.requireNonNull(agents, "agents");
    this.agentRuntimes = Objects.requireNonNull(agentRuntimes, "agentRuntimes");
    this.origins = Objects.requireNonNull(origins, "origins");
    this.pluginAgentDependencies =
        Objects.requireNonNull(pluginAgentDependencies, "pluginAgentDependencies");
    this.users = Objects.requireNonNull(users, "users");
    this.threadSnapshots = Objects.requireNonNull(threadSnapshots, "threadSnapshots");
    this.resources = Objects.requireNonNull(resources, "resources");
    this.transactions = new TransactionTemplate(transactionManager);
  }

  /**
   * The public plugin port has no Actor argument, so it cannot authorize a private Agent lookup.
   */
  @Override
  public UUID submit(
      PluginPromptTaskOrigin origin,
      UUID agentId,
      String systemText,
      List<PluginPromptContent> contents) {
    Objects.requireNonNull(origin, "origin");
    Objects.requireNonNull(agentId, "agentId");
    Objects.requireNonNull(contents, "contents");
    if (contents.isEmpty()) {
      throw new IllegalArgumentException("prompt contents must not be empty");
    }
    List<PluginPromptContent> ordered = List.copyOf(contents);
    return transactions.execute(status -> submitAccepted(origin, agentId, systemText, ordered));
  }

  private UUID submitAccepted(
      PluginPromptTaskOrigin origin,
      UUID agentId,
      String systemText,
      List<PluginPromptContent> contents) {
    PluginPromptTaskOriginBinding candidateBinding = origins.activeBinding(origin);
    UUID actorUserId = candidateBinding.actorUserId();
    origins.lockMembership(candidateBinding);
    Agent selectedAgent = requireBuiltinAgentForUpdate(actorUserId, agentId);
    if (!pluginAgentDependencies.matchesPromptAgent(
        actorUserId,
        candidateBinding.pluginId(),
        candidateBinding.configurationRevision(),
        candidateBinding.configurationFingerprint(),
        agentId)) {
      throw new IllegalStateException("Agent is not declared by the bound plugin configuration");
    }
    if (!candidateBinding.equals(origins.lockActiveBinding(origin))) {
      throw new IllegalStateException("plugin prompt task origin changed");
    }
    UUID taskId = taskId(origin);
    requireRuntime()
        .startPluginTask(
            taskId,
            agentId,
            "Run plugin prompt",
            thread -> {
              Agent lockedAgent = agents.getByIdForUpdate(actorUserId, agentId);
              if (lockedAgent == null
                  || lockedAgent.deleted()
                  || lockedAgent.version() != selectedAgent.version()
                  || !BuiltinExecution.DRIVER.equals(lockedAgent.driver())
                  || !lockedAgent.tools().isEmpty()) {
                throw new IllegalStateException(
                    "configured plugin prompt Agent changed or is unavailable");
              }
              AgentRuntime runtime =
                  agentRuntimes.resolve(agentId, actorUserId, lockedAgent.version(), null);
              TurnIdentity identity =
                  new TurnIdentity(
                      derivedId(taskId, "turn"),
                      actorUserId,
                      candidateBinding.spaceId(),
                      runtime.ref(),
                      null,
                      List.of(),
                      thread.headEntryId(),
                      users.currentAuthorizationEpoch());
              AgentMessage message = durableMessage(thread.sessionId(), systemText, contents);
              return new UserMessageCommandPayload(message, identity, null, null, null);
            });
    return taskId;
  }

  @Override
  public String await(
      PluginPromptTaskOrigin origin,
      UUID taskId,
      Duration timeout,
      BooleanSupplier continueWaiting) {
    Objects.requireNonNull(origin, "origin");
    Objects.requireNonNull(taskId, "taskId");
    requireActiveTaskScope(origin, taskId);
    Duration boundedTimeout = requirePositive(timeout, "timeout");
    Objects.requireNonNull(continueWaiting, "continueWaiting");
    long timeoutNanos = boundedTimeout.toNanos();
    long startedAt = System.nanoTime();
    ChangeGate gate = new ChangeGate();
    // 先注册再读权威结果；变化与全量回读信号都只唤醒回读，不携带结果。
    Runnable release = threadSnapshots.subscribe(taskId, ignored -> gate.version());
    try {
      ChangeGate.State since = gate.snapshot();
      boolean first = true;
      while (true) {
        if (!continueWaiting.getAsBoolean()) {
          throw new IllegalStateException("prompt task caller is no longer active");
        }
        ChangeGate.State current = gate.snapshot();
        boolean wake = first || current.version() != since.version();
        since = current;
        first = false;
        if (wake) {
          // 终态优先：订阅后的首次权威读取与变化/resync 唤醒后都先检查 terminal，再判 timeout。
          String result = resultIfFinished(taskId);
          if (result != null) {
            return result;
          }
        }
        // 相对 elapsed 计时：remaining 非负、无绝对 deadline，避免 nanoTime + timeout 溢出。
        long remaining = timeoutNanos - (System.nanoTime() - startedAt);
        if (remaining <= 0L) {
          // deadline 前的最终权威读：唤醒信号只是提示，漏通知/竞态不能把已匹配的结果误报为 timeout。
          String result = resultIfFinished(taskId);
          if (result != null) {
            return result;
          }
          stop(origin);
          throw new IllegalStateException("prompt task timed out after " + timeout);
        }
        long sliceNanos = Math.min(remaining, CALLER_CHECK_NANOS);
        try {
          gate.awaitChange(since, sliceNanos);
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          throw new IllegalStateException(
              "prompt task observation thread was interrupted", interrupted);
        }
      }
    } finally {
      // 订阅必须在 success/error/timeout/cancel/interruption 全路径释放。
      release.run();
    }
  }

  @Override
  public void stop(PluginPromptTaskOrigin origin) {
    UUID taskId = taskId(Objects.requireNonNull(origin, "origin"));
    transactions.execute(
        status -> {
          origins.lockAcceptedActor(origin);
          requireRuntime().stopRoot(taskId);
          return null;
        });
  }

  /** 接受事务内的 durable 形态：按捕获的内容位置把媒体物化为 RESOURCE，不解析任何插件文本。 */
  private AgentMessage durableMessage(
      UUID sessionId, String systemText, List<PluginPromptContent> contents) {
    List<AgentMessageContent> durable = new ArrayList<>(contents.size() + 1);
    String reminder = reminderText(systemText);
    if (reminder != null) {
      durable.add(new TextMessageContent(reminder));
    }
    resources.lockStaged(
        contents.stream()
            .filter(PluginPromptContent.Media.class::isInstance)
            .map(PluginPromptContent.Media.class::cast)
            .map(PluginPromptContent.Media::resource)
            .toList());
    for (PluginPromptContent content : contents) {
      switch (content) {
        case PluginPromptContent.Text text -> durable.add(new TextMessageContent(text.text()));
        case PluginPromptContent.Media media -> durable.add(
            resources.accept(sessionId, media.resource()));
      }
    }
    return new AgentMessage(AgentMessageRole.USER, durable);
  }

  /** 可信 system 文本用 {@code <system-reminder>} 包裹，与运行时注入的上下文提醒同形；空白表示不注入。 */
  private static String reminderText(String systemText) {
    if (systemText == null || systemText.isBlank()) {
      return null;
    }
    return SystemReminder.wrap(systemText) + "\n\n";
  }

  private UUID requireActor(PluginPromptTaskOrigin origin) {
    return origins.actor(origin);
  }

  private Agent requireBuiltinAgentForUpdate(UUID actorUserId, UUID agentId) {
    Agent agent = agents.getByIdForUpdate(actorUserId, agentId);
    if (agent == null
        || agent.deleted()
        || !BuiltinExecution.DRIVER.equals(agent.driver())
        || !agent.tools().isEmpty()) {
      throw new IllegalArgumentException("configured plugin prompt Agent is unavailable");
    }
    return agent;
  }

  /** Stable root handle for the same accepted operation and its replay. */
  public static UUID taskId(PluginPromptTaskOrigin origin) {
    return derivedId(
        derivedId(origin.nodeId(), origin.requestId().toString()), "plugin-prompt-task");
  }

  private static UUID derivedId(UUID namespace, String name) {
    return UUID.nameUUIDFromBytes(
        ("kk-studio/plugin-prompt/" + namespace + "/" + name).getBytes(StandardCharsets.UTF_8));
  }

  private void requireActiveTaskScope(PluginPromptTaskOrigin origin, UUID taskId) {
    requireTaskId(origin, taskId);
    requireActor(origin);
  }

  private static void requireTaskId(PluginPromptTaskOrigin origin, UUID taskId) {
    if (!taskId(origin).equals(taskId)) {
      throw new IllegalArgumentException("prompt task does not belong to the supplied origin");
    }
  }

  private HarnessRuntime requireRuntime() {
    HarnessRuntime runtime = runtimes.getIfAvailable();
    if (runtime == null) {
      throw new IllegalStateException("harness runtime is not available in this deployment");
    }
    return runtime;
  }

  /** 读取固定 Join 的终态；未匹配返回 null，已匹配则返回报告或抛出具名受控失败。 */
  private String resultIfFinished(UUID taskId) {
    return requireRuntime()
        .projectJoinReceipt(taskId)
        .map(PluginPromptTaskService::terminalText)
        .orElse(null);
  }

  /** 非 COMPLETED 只声明受控 outcome，绝不拼 receipt.error、远端 URI 或凭据；空白报告明确失败，成功仍 trim。 */
  private static String terminalText(ThreadJoinReceipt receipt) {
    if (receipt.outcome() != ThreadJoinOutcome.COMPLETED) {
      throw new IllegalStateException("prompt task ended with " + receipt.outcome());
    }
    String text = receipt.report();
    if (text == null || text.isBlank()) {
      throw new IllegalStateException("prompt task returned no Assistant text");
    }
    return text.trim();
  }

  private static Duration requirePositive(Duration value, String field) {
    Objects.requireNonNull(value, field);
    if (value.isZero() || value.isNegative()) {
      throw new IllegalArgumentException(field + " must be positive");
    }
    try {
      value.toNanos();
    } catch (ArithmeticException overflow) {
      throw new IllegalArgumentException(
          field + " is too large to express in nanoseconds", overflow);
    }
    return value;
  }
}
