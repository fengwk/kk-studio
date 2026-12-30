package fun.fengwk.kkstudio.platform.harness.tool.gateway;

import static fun.fengwk.kkstudio.platform.harness.HarnessTestIds.nextTestId;
import static fun.fengwk.kkstudio.platform.testing.TestDirectTools.noPlugins;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.mockito.Mockito.mock;

import fun.fengwk.kkstudio.common.resource.ResourceRef;
import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.tool.ToolApproval;
import fun.fengwk.kkstudio.harness.api.tool.ToolBinding;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityBusyException;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionHandle;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionListener;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionRequest;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityResult;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilitySendUncertainException;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityTerminationCause;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityTransport;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityUnavailableException;
import fun.fengwk.kkstudio.harness.model.ImageInputTier;
import fun.fengwk.kkstudio.harness.spi.ResourceReadGateway;
import fun.fengwk.kkstudio.harness.spi.ToolExecutionAuthorization;
import fun.fengwk.kkstudio.harness.spi.ToolGateway;
import fun.fengwk.kkstudio.harness.spi.ToolInvocationRequest;
import fun.fengwk.kkstudio.harness.tool.AgentToolDefinition;
import fun.fengwk.kkstudio.harness.tool.EnvironmentSupport;
import fun.fengwk.kkstudio.harness.tool.HarnessCatalog;
import fun.fengwk.kkstudio.harness.tool.Tool;
import fun.fengwk.kkstudio.harness.tool.ToolCall;
import fun.fengwk.kkstudio.harness.tool.ToolContribution;
import fun.fengwk.kkstudio.harness.tool.ToolDescriptor;
import fun.fengwk.kkstudio.harness.tool.ToolExecutionRequest;
import fun.fengwk.kkstudio.harness.tool.ToolOutcome;
import fun.fengwk.kkstudio.harness.tool.ToolResult;
import fun.fengwk.kkstudio.harness.tool.ToolSideEffect;
import fun.fengwk.kkstudio.harness.tool.ToolVisibility;
import fun.fengwk.kkstudio.harness.tool.TurnMediaCapabilities;
import fun.fengwk.kkstudio.harness.tool.builtin.BuiltinToolCatalog;
import fun.fengwk.kkstudio.platform.harness.admission.ConcurrencyAdmission;
import fun.fengwk.kkstudio.platform.harness.tool.permission.BashSurfaceAnalyzer;
import fun.fengwk.kkstudio.platform.harness.tool.permission.PermissionEvaluator;
import fun.fengwk.kkstudio.platform.harness.tool.permission.ToolSettings;
import fun.fengwk.kkstudio.platform.harness.tool.permission.ToolSettingsProvider;
import fun.fengwk.kkstudio.platform.pluginhost.resource.PluginExecutionStorage;
import fun.fengwk.kkstudio.platform.settings.permission.PermissionAction;
import fun.fengwk.kkstudio.platform.settings.permission.PermissionRule;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * {@link ToolExecutionGateway} 测试共享基座：可编程 Tool / Transport / ResourceStager / Listener 与请求 fixture。
 */
final class ToolGatewayTestSupport {

  static final EnvironmentId ENV_A = EnvironmentId.of(101L);
  static final EnvironmentId ENV_B = EnvironmentId.of(102L);
  static final Long INVOCATION_ID = 42L;
  static final Long THREAD_ID = 7L;
  static final Long SESSION_ID = 9L;
  static final Long ROOT_SESSION_ID = 12L;
  static final Long ASSISTANT_ENTRY_ID = 13L;
  static final Long TURN_ID = 14L;
  static final Long TURN_START_ENTRY_ID = 15L;

  /** 测试默认的工具资源单对象上限（与生产默认一致）。 */
  static final int RESOURCE_MAX_BYTES = 16 * 1024 * 1024;

  /** 测试默认的冻结上下文事实：Harness 会在 admission 前把这些事实随执行描述传入。 */
  static ToolGateway.ExecutionScope scope() {
    return new ToolGateway.ExecutionScope(
        THREAD_ID,
        ROOT_SESSION_ID,
        TurnMediaCapabilities.NONE,
        new TurnIdentity(
            TURN_ID,
            201L,
            202L,
            new TurnIdentity.AgentRef(203L, 201L, "builtin"),
            null,
            List.of(),
            0),
        TURN_START_ENTRY_ID,
        ImageInputTier.P1080);
  }

  static final Supplier<Duration> OVERLOAD_RETRY_DELAY = () -> Duration.ofSeconds(7);

  static final Clock TEST_CLOCK = Clock.systemUTC();

  private ToolGatewayTestSupport() {}

  static Tool dummyTaskTool() {
    return new FakeTool(hostDescriptor("task"));
  }

  static HarnessCatalog builtinCatalog() {
    return BuiltinToolCatalog.create(
        mock(ResourceReadGateway.class),
        dummyTaskTool(),
        () -> {
          throw new UnsupportedOperationException("job execution not used in this fixture");
        });
  }

  static HarnessCatalog defaultCatalog(Tool... extraTools) {
    List<ToolContribution> list = new ArrayList<>(builtinCatalog().tools());
    for (Tool tool : extraTools) {
      list.add(ToolContribution.of(tool, ToolVisibility.SELECTABLE));
    }
    return new HarnessCatalog(list);
  }

  static ToolDescriptor hostDescriptor(String name) {
    return new ToolDescriptor(
        name,
        "description of " + name,
        name,
        new InputSchema("arguments", Map.of(), Set.of(), false),
        ToolSideEffect.READ_ONLY,
        Duration.ofMinutes(1));
  }

  static ToolInvocationRequest hostRequest(String callId, ToolDescriptor descriptor) {
    return new ToolInvocationRequest(
        new ToolCall(callId, descriptor.name(), "{}"),
        new ToolBinding(
            new AgentToolDefinition(descriptor, ToolVisibility.SELECTABLE),
            EnvironmentSupport.NONE,
            null,
            null,
            null));
  }

  /** 真实 daemon capability 的 ENVIRONMENT 请求：绑定 {@code shell} 并路由到指定 canonical 环境。 */
  static ToolInvocationRequest environmentRequest(String callId, EnvironmentId environmentId) {
    return environmentRequest(
        callId, environmentId, "{\"command\":\"ls\",\"workdir\":\"/home/dev\"}");
  }

  /** 真实 daemon capability 的 ENVIRONMENT 请求，使用显式 arguments 验证 arguments 级超时解析。 */
  static ToolInvocationRequest environmentRequest(
      String callId, EnvironmentId environmentId, String argumentsJson) {
    HarnessCatalog catalog = defaultCatalog();
    ToolContribution shellContribution = catalog.findTool("shell").orElseThrow();
    return new ToolInvocationRequest(
        new ToolCall(callId, "shell", argumentsJson),
        new ToolBinding(
            shellContribution.definition(),
            EnvironmentSupport.REQUIRED,
            environmentId,
            "test-env",
            (environmentId) == null ? null : "/workspace"));
  }

  static ToolGateway.Execution execution(ToolInvocationRequest request) {
    return execution(request, new RecordingRemoteExecutions());
  }

  static ToolGateway.Execution execution(
      ToolInvocationRequest request, ToolGateway.RemoteExecutionObserver remoteExecutions) {
    return new ToolGateway.Execution(
        INVOCATION_ID, scope(), request, ToolApproval.notRequired(), remoteExecutions, null);
  }

  static ToolExecutionGateway gateway(
      HarnessCatalog catalog, FakeTransport transport, FakeResourceStager store) {
    return gateway(catalog, transport, store, RESOURCE_MAX_BYTES, settings(PermissionAction.ALLOW));
  }

  static ToolExecutionGateway gateway(
      HarnessCatalog catalog,
      FakeTransport transport,
      FakeResourceStager store,
      int outputLimitBytes) {
    return gateway(catalog, transport, store, outputLimitBytes, settings(PermissionAction.ALLOW));
  }

  static ToolExecutionGateway gateway(
      HarnessCatalog catalog,
      FakeTransport transport,
      FakeResourceStager store,
      ToolSettings settings) {
    return gateway(catalog, transport, store, RESOURCE_MAX_BYTES, settings);
  }

  static ToolExecutionGateway gateway(
      HarnessCatalog catalog,
      FakeTransport transport,
      FakeResourceStager store,
      int outputLimitBytes,
      ToolSettings settings) {
    return gateway(
        catalog,
        transport,
        store,
        outputLimitBytes,
        settings,
        new ConcurrencyAdmission(Integer.MAX_VALUE));
  }

  static ToolExecutionGateway gateway(
      HarnessCatalog catalog,
      FakeTransport transport,
      FakeResourceStager store,
      int outputLimitBytes,
      ToolSettings settings,
      ConcurrencyAdmission admission) {
    return new ToolExecutionGateway(
        catalog,
        transport,
        new PermissionEvaluator(new BashSurfaceAnalyzer()),
        new FixedToolSettingsProvider(settings),
        store,
        () -> outputLimitBytes,
        OVERLOAD_RETRY_DELAY,
        TEST_CLOCK,
        admission,
        () -> nextTestId(),
        noPlugins(catalog),
        mock(PluginExecutionStorage.class),
        mock(ToolExecutionAuthorization.class));
  }

  static ToolExecutionGateway gateway(
      HarnessCatalog catalog,
      FakeTransport transport,
      FakeResourceStager store,
      ConcurrencyAdmission admission) {
    return gateway(
        catalog, transport, store, RESOURCE_MAX_BYTES, settings(PermissionAction.ALLOW), admission);
  }

  /** admit 并断言 Admitted，返回可执行的 run。 */
  static ToolGateway.Run admitted(ToolExecutionGateway gateway, ToolInvocationRequest request) {
    return admitted(gateway, request, new RecordingRemoteExecutions());
  }

  static ToolGateway.Run admitted(
      ToolExecutionGateway gateway,
      ToolInvocationRequest request,
      ToolGateway.RemoteExecutionObserver remoteExecutions) {
    return assertInstanceOf(
            ToolGateway.Admitted.class, gateway.admit(execution(request, remoteExecutions)))
        .run();
  }

  static ToolSettings settings(PermissionAction action) {
    return new ToolSettings(Map.of("*", List.of(new PermissionRule("*", action))));
  }

  static ToolResult result(String callId, String text) {
    return new ToolResult(callId, List.of(new TextResultContent(text)), false, "{}");
  }

  static EnvironmentCapabilityResult capabilityResult(String callId, String text) {
    return new EnvironmentCapabilityResult(
        callId, List.of(new TextResultContent(text)), false, "{}");
  }

  static final class FixedToolSettingsProvider implements ToolSettingsProvider {
    private final ToolSettings settings;

    FixedToolSettingsProvider(ToolSettings settings) {
      this.settings = settings;
    }

    @Override
    public ToolSettings get() {
      return settings;
    }
  }

  /** 记录读取次数的 ToolSettingsProvider：用于证明 preflight 短路时没有读取权限策略。 */
  static final class CountingToolSettingsProvider implements ToolSettingsProvider {
    private final ToolSettings settings;
    private final AtomicInteger reads = new AtomicInteger();

    CountingToolSettingsProvider(ToolSettings settings) {
      this.settings = settings;
    }

    @Override
    public ToolSettings get() {
      reads.incrementAndGet();
      return settings;
    }
  }

  /** 显式记录每次远端执行登记与确认的观察者，不作为生产登记实现的替身。 */
  static final class RecordingRemoteExecutions implements ToolGateway.RemoteExecutionObserver {
    final List<Long> startAttempts = new CopyOnWriteArrayList<>();
    final List<Long> started = new CopyOnWriteArrayList<>();
    final List<EnvironmentId> startedEnvironments = new CopyOnWriteArrayList<>();
    final List<Long> exitConfirmed = new CopyOnWriteArrayList<>();
    final List<Long> notStartedConfirmed = new CopyOnWriteArrayList<>();
    volatile boolean allowStart = true;
    volatile RuntimeException confirmExitFailure;
    volatile RuntimeException confirmNotStartedFailure;
    volatile Consumer<Long> tryStartHook = remoteExecutionId -> {};

    @Override
    public boolean tryStart(
        Long remoteExecutionId, EnvironmentId environmentId, String capability) {
      startAttempts.add(remoteExecutionId);
      tryStartHook.accept(remoteExecutionId);
      if (!allowStart) {
        return false;
      }
      started.add(remoteExecutionId);
      if (environmentId != null) {
        startedEnvironments.add(environmentId);
      }
      return true;
    }

    @Override
    public void confirmExit(Long remoteExecutionId) {
      exitConfirmed.add(remoteExecutionId);
      throwIfPresent(confirmExitFailure);
    }

    @Override
    public void confirmNotStarted(Long remoteExecutionId) {
      notStartedConfirmed.add(remoteExecutionId);
      throwIfPresent(confirmNotStartedFailure);
    }

    private static void throwIfPresent(RuntimeException failure) {
      if (failure != null) {
        throw failure;
      }
    }
  }

  /** 可编程 Tool：记录 execution request，按 body 阻塞执行。 */
  static class FakeTool implements Tool {
    private final ToolDescriptor descriptor;
    final List<ToolExecutionRequest> requests = new CopyOnWriteArrayList<>();

    /** resolveTimeout 的调用次数：用于证明超时只在执行前解析一次。 */
    final AtomicInteger resolveTimeoutCalls = new AtomicInteger();

    /** 非 null 时作为 resolveTimeout 的结果，用于验证显式解析值与解析失败路径。 */
    volatile Duration resolvedTimeout;

    volatile ToolBody body = (request, progress) -> null;

    FakeTool(ToolDescriptor descriptor) {
      this.descriptor = descriptor;
    }

    @Override
    public ToolDescriptor descriptor() {
      return descriptor;
    }

    @Override
    public Duration resolveTimeout(ToolCall call) {
      resolveTimeoutCalls.incrementAndGet();
      Duration explicit = resolvedTimeout;
      return explicit == null ? Tool.super.resolveTimeout(call) : explicit;
    }

    @Override
    public ToolOutcome execute(ToolExecutionRequest request, Consumer<ToolResult> progress)
        throws InterruptedException {
      requests.add(request);
      try {
        return body.execute(request, progress);
      } catch (InterruptedException | RuntimeException | Error failure) {
        throw failure;
      } catch (Exception failure) {
        throw new IllegalStateException(failure);
      }
    }
  }

  @FunctionalInterface
  interface ToolBody {
    ToolOutcome execute(ToolExecutionRequest request, Consumer<ToolResult> progress)
        throws Exception;
  }

  /** Environment capability transport 的可观察句柄。 */
  static final class FakeToolHandle implements EnvironmentCapabilityExecutionHandle {
    private final AtomicInteger cancels = new AtomicInteger();
    private final AtomicInteger terminateAttempts = new AtomicInteger();
    private final List<EnvironmentCapabilityTerminationCause> terminations =
        new CopyOnWriteArrayList<>();
    volatile Duration terminalDeliveryGrace = Duration.ZERO;
    volatile RuntimeException terminalDeliveryGraceFailure;
    volatile RuntimeException terminateFailure;
    volatile boolean draining;

    @Override
    public void cancel() {
      cancels.incrementAndGet();
    }

    @Override
    public boolean isCancelled() {
      return cancels.get() > 0;
    }

    @Override
    public void terminate(EnvironmentCapabilityTerminationCause cause) {
      Objects.requireNonNull(cause, "cause");
      terminateAttempts.incrementAndGet();
      RuntimeException failure = terminateFailure;
      if (failure != null) {
        throw failure;
      }
      terminations.add(cause);
      if (!draining) {
        cancel();
      }
    }

    @Override
    public Duration terminalDeliveryGrace() {
      RuntimeException failure = terminalDeliveryGraceFailure;
      if (failure != null) {
        throw failure;
      }
      return terminalDeliveryGrace;
    }

    int cancelCount() {
      return cancels.get();
    }

    int terminateAttempts() {
      return terminateAttempts.get();
    }

    List<EnvironmentCapabilityTerminationCause> terminations() {
      return terminations;
    }
  }

  /** 可编程 EnvironmentCapabilityTransport：记录路由目标，按 action 决定返回 / 同步回调 / 抛异常。 */
  static final class FakeTransport implements EnvironmentCapabilityTransport {
    final List<InvokeRecord> invocations = new CopyOnWriteArrayList<>();
    final List<AttachRecord> attaches = new CopyOnWriteArrayList<>();
    final List<FakeToolHandle> returnedHandles = new CopyOnWriteArrayList<>();
    volatile Duration defaultTerminalDeliveryGrace = Duration.ZERO;
    volatile RuntimeException defaultTerminalDeliveryGraceFailure;
    volatile RuntimeException defaultTerminateFailure;
    volatile RuntimeException invokeFailure;
    volatile InvokeAction action = InvokeAction.RETURN_HANDLE;
    volatile ToolResult syncResult;
    volatile String callbackCallId;
    volatile boolean returnNullHandle;
    volatile int syncPartialCount;

    enum InvokeAction {
      RETURN_HANDLE,
      SYNC_COMPLETE,
      SYNC_PARTIALS,
      THROW_BUSY,
      THROW_UNAVAILABLE,
      THROW_UNCERTAIN,
      THROW_INVALID,
      THROW_GENERIC
    }

    record InvokeRecord(
        EnvironmentId environmentId,
        EnvironmentCapabilityExecutionRequest request,
        EnvironmentCapabilityExecutionListener listener) {}

    record AttachRecord(
        EnvironmentId environmentId,
        Long remoteExecutionId,
        String capability,
        EnvironmentCapabilityExecutionListener listener) {}

    @Override
    public EnvironmentCapabilityExecutionHandle invoke(
        EnvironmentId environmentId,
        EnvironmentCapabilityExecutionRequest request,
        EnvironmentCapabilityExecutionListener listener) {
      invocations.add(new InvokeRecord(environmentId, request, listener));
      if (invokeFailure != null) {
        throw invokeFailure;
      }
      switch (action) {
        case SYNC_COMPLETE:
          listener.onComplete(
              toCapabilityResult(
                  callbackCallId == null ? request.call().id() : callbackCallId, syncResult));
          break;
        case SYNC_PARTIALS:
          for (int i = 0; i < syncPartialCount; i++) {
            listener.onPartial(
                new EnvironmentCapabilityResult(
                    callbackCallId == null ? request.call().id() : callbackCallId,
                    List.of(new TextResultContent("progress-" + i)),
                    false,
                    "{}"));
          }
          break;
        case THROW_BUSY:
          throw new EnvironmentCapabilityBusyException("environment already active");
        case THROW_UNAVAILABLE:
          throw new EnvironmentCapabilityUnavailableException("environment offline");
        case THROW_UNCERTAIN:
          throw new EnvironmentCapabilitySendUncertainException("send uncertain");
        case THROW_INVALID:
          throw new IllegalArgumentException("invalid request");
        case THROW_GENERIC:
          throw new IllegalStateException("transport broken");
        case RETURN_HANDLE:
        default:
          break;
      }
      return returnNullHandle ? null : newReturnedHandle();
    }

    @Override
    public EnvironmentCapabilityExecutionHandle attach(
        EnvironmentId environmentId,
        Long invocationId,
        String capability,
        EnvironmentCapabilityExecutionListener listener) {
      attaches.add(new AttachRecord(environmentId, invocationId, capability, listener));
      switch (action) {
        case THROW_UNAVAILABLE:
          throw new EnvironmentCapabilityUnavailableException("environment offline");
        case THROW_INVALID:
          throw new IllegalArgumentException("invalid request");
        case THROW_GENERIC:
          throw new IllegalStateException("transport broken");
        case RETURN_HANDLE:
        default:
          break;
      }
      return returnNullHandle ? null : newReturnedHandle();
    }

    private static EnvironmentCapabilityResult toCapabilityResult(
        String callId, ToolResult result) {
      if (result == null) {
        return null;
      }
      return new EnvironmentCapabilityResult(
          callId, result.contents(), result.error(), result.detailsJson());
    }

    private FakeToolHandle newReturnedHandle() {
      FakeToolHandle handle = new FakeToolHandle();
      handle.terminalDeliveryGrace = defaultTerminalDeliveryGrace;
      handle.terminalDeliveryGraceFailure = defaultTerminalDeliveryGraceFailure;
      handle.terminateFailure = defaultTerminateFailure;
      returnedHandles.add(handle);
      return handle;
    }
  }

  /** 记录全部 staging 内容的 {@link ToolResourceStager} 假件；可注入失败。 */
  static final class FakeResourceStager implements ToolResourceStager {
    final List<PutRecord> puts = new CopyOnWriteArrayList<>();
    volatile RuntimeException putFailure;

    record PutRecord(String mediaType, String name, byte[] content) {}

    @Override
    public ResourceRef stage(String mediaType, String name, byte[] content) {
      RuntimeException failure = putFailure;
      if (failure != null) {
        throw failure;
      }
      byte[] payload = content.clone();
      puts.add(new PutRecord(mediaType, name, payload));
      return new ResourceRef(
          ResourceRef.blobUploadUri(nextTestId()),
          mediaType,
          name,
          (long) payload.length,
          sha256(payload));
    }
  }

  static String sha256(byte[] content) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
    } catch (NoSuchAlgorithmException error) {
      throw new IllegalStateException(error);
    }
  }
}
