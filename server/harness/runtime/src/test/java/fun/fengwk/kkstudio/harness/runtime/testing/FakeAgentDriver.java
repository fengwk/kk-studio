package fun.fengwk.kkstudio.harness.runtime.testing;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.id;

import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;

import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.generation.GenerationAttempt;
import fun.fengwk.kkstudio.harness.api.generation.GenerationProjection;
import fun.fengwk.kkstudio.harness.api.history.AssistantError;
import fun.fengwk.kkstudio.harness.api.history.AssistantErrorPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryCurrentState;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.model.ImageInputTier;
import fun.fengwk.kkstudio.harness.spi.driver.AgentDriver;
import fun.fengwk.kkstudio.harness.spi.driver.DriverActivity;
import fun.fengwk.kkstudio.harness.spi.driver.DriverApplied;
import fun.fengwk.kkstudio.harness.spi.driver.DriverCommit;
import fun.fengwk.kkstudio.harness.spi.driver.DriverExecution;
import fun.fengwk.kkstudio.harness.spi.driver.DriverStopResult;
import fun.fengwk.kkstudio.harness.spi.driver.DriverStorage;
import fun.fengwk.kkstudio.harness.spi.driver.LockedDriverState;
import fun.fengwk.kkstudio.harness.spi.driver.ManualCompaction;
import fun.fengwk.kkstudio.harness.spi.driver.TurnResolution;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.tool.TurnMediaCapabilities;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Runtime 内核测试用的最小确定性 Driver。
 *
 * <p>默认行为是“没有 Driver 私有状态”：turn resolution 返回 {@code null}、自动压缩返回 {@code null}、read/lock 返回 {@link
 * DriverActivity#NONE}。stop 未配置 barrier 时，只为位于 request basis 的活跃 generation 追加 CANCELLED
 * barrier，与真实 Driver 撤销执行资格的契约一致。需要 Driver 参与的用例可配置 turn resolution、活动投影、响应物化结果与停止结果。
 *
 * <p>私有状态只存在内存，不参与 Store 事务提交/回滚；这正是 runtime 内核测试需要的边界：Runtime 只能观察 {@link LockedDriverState}
 * 中立投影，不能读取 Driver 私有实现类型。需要验证 Driver 私有行与核心事务同快照/回滚的测试应放到 builtin 的 typed store 测试中。
 */
public final class FakeAgentDriver implements AgentDriver {

  private static final LockedDriverState NONE_STATE =
      new FakeLockedDriverState(
          DriverActivity.NONE,
          null,
          null,
          null,
          null,
          TurnMediaCapabilities.NONE,
          ImageInputTier.P1080);

  private final Supplier<TurnResolution> turnResolution;
  private String id = "fake";
  private ManualCompaction manualCompaction = ManualCompaction.IDLE_SUMMARY;
  private LockedDriverState state = NONE_STATE;
  private DriverApplied applied;
  private FinalAnswerFunction finalAnswerFunction;
  private DriverStopResult stopResult = new DriverStopResult(null, List.of());
  private Integer contextWindow;
  private Set<String> publicSettingFields = Set.of();

  public FakeAgentDriver() {
    this(() -> null);
  }

  public FakeAgentDriver(String id) {
    this(() -> null);
    this.id = Objects.requireNonNull(id, "id");
  }

  public FakeAgentDriver(Supplier<TurnResolution> turnResolution) {
    this.turnResolution = Objects.requireNonNull(turnResolution, "turnResolution");
  }

  /** 固定返回同一个 turn resolution 的便捷构造。 */
  public static FakeAgentDriver resolving(TurnResolution resolution) {
    Objects.requireNonNull(resolution, "resolution");
    return new FakeAgentDriver(() -> resolution);
  }

  /** 配置 read/lock 返回的活动投影。 */
  public FakeAgentDriver withState(LockedDriverState state) {
    this.state = Objects.requireNonNull(state, "state");
    return this;
  }

  /** 配置下一次 {@link #applyResponse} 返回的公共物化事实。 */
  public FakeAgentDriver withApplied(DriverApplied applied) {
    this.applied = Objects.requireNonNull(applied, "applied");
    return this;
  }

  /** 配置 stop 返回的 barrier 与本地执行身份。 */
  public FakeAgentDriver withStopResult(DriverStopResult stopResult) {
    this.stopResult = Objects.requireNonNull(stopResult, "stopResult");
    return this;
  }

  public FakeAgentDriver withId(String id) {
    this.id = Objects.requireNonNull(id, "id");
    return this;
  }

  public FakeAgentDriver withManualCompaction(ManualCompaction manualCompaction) {
    this.manualCompaction = Objects.requireNonNull(manualCompaction, "manualCompaction");
    return this;
  }

  public FakeAgentDriver withContextWindow(Integer contextWindow) {
    this.contextWindow = contextWindow;
    return this;
  }

  @Override
  public OptionalInt contextWindow(
      TurnIdentity.AgentRef agent, ExecutionSelection executionOverride) {
    return contextWindow == null ? OptionalInt.empty() : OptionalInt.of(contextWindow);
  }

  public FakeAgentDriver withPublicSettingFields(Set<String> publicSettingFields) {
    this.publicSettingFields = Set.copyOf(publicSettingFields);
    return this;
  }

  @Override
  public Set<String> publicSettingFields() {
    return publicSettingFields;
  }

  @Override
  public String id() {
    return id;
  }

  @Override
  public ManualCompaction manualCompaction() {
    return manualCompaction;
  }

  @Override
  public void validateSettings(String settingsJson) {}

  @Override
  public TurnResolution resolveTurn(
      Long rootSessionId, ThreadState thread, EntryPath candidatePath, String preparationJson) {
    return turnResolution.get();
  }

  @Override
  public TurnResolution resolveCompaction(
      Long rootSessionId,
      ThreadState thread,
      EntryPath candidatePath,
      String preparationJson,
      DriverStorage storage) {
    return turnResolution.get();
  }

  @Override
  public Optional<GenerationAttempt> generationAttempt(
      DriverStorage storage, ThreadState thread, Long turnStartEntryId) {
    return Optional.empty();
  }

  @Override
  public LockedDriverState readState(
      DriverStorage storage, ThreadState thread, EntryCurrentState current) {
    return state;
  }

  @Override
  public LockedDriverState lockState(
      DriverStorage storage, ThreadState thread, EntryCurrentState current) {
    return state;
  }

  @Override
  public DriverApplied applyResponse(
      ThreadState thread, EntryPath path, LockedDriverState state, DriverCommit commit) {
    if (applied == null) {
      throw new UnsupportedOperationException("FakeAgentDriver has no response to apply");
    }
    return applied;
  }

  /** 配置 {@link #finalAnswerEntry} 的选择函数；未配置时使用 AgentDriver 默认规则。 */
  public FakeAgentDriver withFinalAnswerFunction(FinalAnswerFunction function) {
    this.finalAnswerFunction = function;
    return this;
  }

  @Override
  public Long finalAnswerEntry(
      TurnEndOutcome outcome, boolean continueModel, List<Entry> turnEntries) {
    return finalAnswerFunction == null
        ? AgentDriver.super.finalAnswerEntry(outcome, continueModel, turnEntries)
        : finalAnswerFunction.select(outcome, continueModel, turnEntries);
  }

  @FunctionalInterface
  public interface FinalAnswerFunction {
    Long select(TurnEndOutcome outcome, boolean continueModel, List<Entry> turnEntries);
  }

  @Override
  public void completeToolBatch(
      ThreadState thread,
      EntryPath path,
      LockedDriverState state,
      List<ToolInvocation> siblings,
      DriverCommit commit) {}

  @Override
  public DriverStopResult stop(
      ThreadState thread,
      EntryPath path,
      LockedDriverState state,
      DriverCommit commit,
      UUID stopRequestId,
      TurnEndReason reason) {
    if (stopResult.barrierEntryId() != null) {
      return stopResult;
    }
    if (state != null
        && state.activity() == DriverActivity.ACTIVE
        && commit != null
        && path != null
        && state.atBasis(path.head().id())) {
      Long barrierId = commit.nextId();
      commit.insertEntry(
          new Entry(
              barrierId,
              path.root().sessionId(),
              path.head().id(),
              new AssistantErrorPayload(
                  new AssistantError(AssistantError.CANCELLED_CODE, "cancelled"), null),
              commit.now()));
      return new DriverStopResult(barrierId, stopResult.executionIds());
    }
    return stopResult;
  }

  private boolean liveExecution;

  public FakeAgentDriver withLiveExecution(boolean live) {
    this.liveExecution = live;
    return this;
  }

  @Override
  public Optional<DriverExecution> liveExecution(DriverStorage storage, ThreadState thread) {
    return liveExecution
        ? Optional.of(new DriverExecution(TestIds.id(1), TestIds.id(2), false, List.of()))
        : Optional.empty();
  }

  /** 可直接构造生成结果、工具调用、失败与本地执行身份的中立投影。 */
  public record FakeLockedDriverState(
      DriverActivity activity,
      Long requestHeadEntryId,
      Long resultEntryId,
      GenerationProjection projection,
      WorkTarget workTarget,
      TurnMediaCapabilities mediaCapabilities,
      ImageInputTier imageInputTier)
      implements LockedDriverState {

    public FakeLockedDriverState {
      activity = Objects.requireNonNull(activity, "activity");
      mediaCapabilities =
          mediaCapabilities == null ? TurnMediaCapabilities.NONE : mediaCapabilities;
    }

    public FakeLockedDriverState(
        DriverActivity activity,
        Long requestHeadEntryId,
        Long resultEntryId,
        GenerationProjection projection,
        WorkTarget workTarget) {
      this(
          activity,
          requestHeadEntryId,
          resultEntryId,
          projection,
          workTarget,
          TurnMediaCapabilities.NONE,
          ImageInputTier.P1080);
    }

    @Override
    public UUID generationId() {
      return projection == null ? null : projection.generationId();
    }
  }
}
