package fun.fengwk.kkstudio.web.runtime;

import fun.fengwk.kkstudio.harness.builtin.port.ModelGateway;
import fun.fengwk.kkstudio.harness.builtin.store.testing.SingleModelGateway;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.model.provider.ModelInvocationError;
import fun.fengwk.kkstudio.harness.model.provider.ProviderCompletion;
import fun.fengwk.kkstudio.harness.model.provider.ProviderContentBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderErrorKind;
import fun.fengwk.kkstudio.harness.model.provider.ProviderMessage;
import fun.fengwk.kkstudio.harness.model.provider.ProviderMessageRole;
import fun.fengwk.kkstudio.harness.model.provider.ProviderRequest;
import fun.fengwk.kkstudio.harness.model.provider.ProviderResponse;
import fun.fengwk.kkstudio.harness.model.provider.ProviderTextBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolCall;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolResultBlock;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Thread join 集成测试使用的受控 {@link ModelGateway}：把请求中最后一条 USER 消息的文本原样回显为助手报告。
 *
 * <p>测试意图：join 的端到端行为必须由真实 Runtime 产生（真实 dispatcher、Model/Tool Processor、durable 历史、首次 idle
 * 匹配与父消息交付），但真实模型是非确定性外部付费依赖。回显规则让测试既能固定每个 turn 的产出，又能证明"结果沿执行树传递"—— 子执行收到父级交付的 receipt
 * 后，它的报告里必然再次出现下一级的报告与 Thread 身份。
 */
public final class EchoModelGateway extends SingleModelGateway {

  private static final String ECHO_PREFIX = "ACK:";

  private static final String NO_INPUT = "(no user input)";

  private final Map<String, CountDownLatch> gates = new ConcurrentHashMap<>();

  private final List<String> inputs = new CopyOnWriteArrayList<>();
  private final Set<String> started = ConcurrentHashMap.newKeySet();

  public int calls() {
    return inputs.size();
  }

  public List<String> inputs() {
    return List.copyOf(inputs);
  }

  public boolean started(String prompt) {
    return started.contains(prompt);
  }

  private final List<String> systemInstructions = new CopyOnWriteArrayList<>();

  public List<String> systemInstructions() {
    return List.copyOf(systemInstructions);
  }

  private final List<String> contexts = new CopyOnWriteArrayList<>();
  private final Set<String> contextLimits = ConcurrentHashMap.newKeySet();

  public List<String> contexts() {
    return List.copyOf(contexts);
  }

  public void contextLimitOnce(String prompt) {
    contextLimits.add(prompt);
  }

  private final Set<String> failures = ConcurrentHashMap.newKeySet();

  public void fail(String prompt) {
    failures.add(prompt);
  }

  public void hold(String prompt) {
    gates.put(prompt, new CountDownLatch(1));
  }

  public void release(String prompt) {
    gates.get(prompt).countDown();
  }

  @Override
  public Admission admit(Execution execution) {
    Objects.requireNonNull(execution, "execution");
    ProviderRequest request = execution.request();
    contexts.add(request.messages().toString());
    systemInstructions.add(request.systemInstruction());
    inputs.add(
        lastUserText(request)
            + " [lastRole="
            + request.messages().getLast().role()
            + ", lastBlocks="
            + request.messages().getLast().contents().stream()
                .map(block -> block.getClass().getSimpleName())
                .toList()
            + "]");
    return new Admitted() {
      @Override
      public Outcome run(Sink sink) {
        String key = (returnedTool(request) ? "reply:" : "") + lastUserText(request);
        awaitGate(key);
        if (contextLimits.remove(lastUserText(request))) {
          return new Failed(
              new ModelInvocationError(
                  ProviderErrorKind.CONTEXT_LIMIT, "controlled context overflow"));
        }
        if (failures.contains(lastUserText(request))) {
          return new Failed(
              new ModelInvocationError(
                  ProviderErrorKind.INVALID_REQUEST, "controlled failure", 400));
        }
        return new Succeeded(new ProviderCompletion(respond(request)));
      }

      @Override
      public void close() {
        if (returnedTool(request)) {
          awaitGate("close:reply:" + lastUserText(request));
        }
      }
    };
  }

  private void awaitGate(String key) {
    started.add(key);
    CountDownLatch gate = gates.get(key);
    if (gate != null) {
      try {
        if (!gate.await(45, TimeUnit.SECONDS)) {
          throw new IllegalStateException("timed out awaiting controlled child release");
        }
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException("controlled child interrupted", interrupted);
      }
    }
  }

  private static ProviderResponse respond(ProviderRequest request) {
    String input = lastUserText(request);
    boolean toolReturned = returnedTool(request);
    if ((input.startsWith("ASYNC_TASK|")
            || input.startsWith("ASYNC_RESUME|")
            || input.startsWith("ASYNC_PAIR|"))
        && !toolReturned) {
      String[] parts = input.split("\\|", input.startsWith("ASYNC_TASK|") ? 3 : 4);
      List<ProviderToolCall> calls = new ArrayList<>();
      int count = input.startsWith("ASYNC_PAIR|") ? 2 : 1;
      for (int index = 0; index < count; index++) {
        var arguments = HarnessJson.STRICT.createObjectNode();
        arguments.put("title", " Review\n task ");
        arguments.put("subagent_type", parts[1]);
        arguments.put("prompt", parts[input.startsWith("ASYNC_RESUME|") ? 3 : 2 + index]);
        if (input.startsWith("ASYNC_RESUME|")) {
          arguments.remove("title");
          arguments.remove("subagent_type");
          arguments.put("thread_id", parts[2]);
        }
        calls.add(
            new ProviderToolCall(
                count == 1 ? "async-task-call" : "async-task-" + index,
                "task",
                arguments.toString()));
      }
      return new ProviderResponse(
          null, null, calls, GenerationStopReason.COMPLETE, usage(), null, null);
    }
    if (input.startsWith("FG_SHELL|") && !toolReturned) {
      return new ProviderResponse(
          null,
          null,
          List.of(
              new ProviderToolCall(
                  "fg-shell",
                  "shell",
                  HarnessJson.STRICT
                      .createObjectNode()
                      .put("command", input.substring("FG_SHELL|".length()))
                      .toString())),
          GenerationStopReason.COMPLETE,
          usage(),
          null,
          null,
          null);
    }
    if (input.startsWith("FG_ERROR|") && !toolReturned) {
      return new ProviderResponse(
          null,
          null,
          List.of(
              new ProviderToolCall(
                  "fg-error",
                  "shell",
                  HarnessJson.STRICT
                      .createObjectNode()
                      .put("command", input.substring("FG_ERROR|".length()))
                      .toString())),
          GenerationStopReason.COMPLETE,
          usage(),
          null,
          null,
          null);
    }
    if (input.startsWith("BG_SHELL|") && !toolReturned) {
      List<ProviderToolCall> calls = new ArrayList<>();
      for (String command : input.substring("BG_SHELL|".length()).split("\\|")) {
        if (command.startsWith("task:")) {
          String[] task = command.split(":", 3);
          calls.add(
              new ProviderToolCall(
                  "mixed-task",
                  "task",
                  HarnessJson.STRICT
                      .createObjectNode()
                      .put("title", "Mixed task")
                      .put("subagent_type", task[1])
                      .put("prompt", task[2])
                      .toString()));
          continue;
        }
        calls.add(
            new ProviderToolCall(
                "bg-" + calls.size(),
                "shell",
                HarnessJson.STRICT
                    .createObjectNode()
                    .put("command", command)
                    .put("background", true)
                    .toString()));
      }
      return new ProviderResponse(
          null, null, calls, GenerationStopReason.COMPLETE, usage(), null, null);
    }
    return new ProviderResponse(
        ECHO_PREFIX + lastUserText(request),
        null,
        List.of(),
        GenerationStopReason.COMPLETE,
        usage(),
        null,
        null);
  }

  private static boolean returnedTool(ProviderRequest request) {
    return request.messages().getLast().contents().stream()
        .anyMatch(block -> block instanceof ProviderToolResultBlock);
  }

  private static String lastUserText(ProviderRequest request) {
    List<ProviderMessage> messages = request.messages();
    for (int index = messages.size() - 1; index >= 0; index--) {
      ProviderMessage message = messages.get(index);
      if (message.role() != ProviderMessageRole.USER) {
        continue;
      }
      StringBuilder text = new StringBuilder();
      for (ProviderContentBlock block : message.contents()) {
        if (block instanceof ProviderTextBlock value) {
          text.append(value.text());
        }
      }
      if (!text.isEmpty()) {
        return text.toString();
      }
    }
    return NO_INPUT;
  }

  private static ModelUsage usage() {
    return new ModelUsage(1L, 2L, 0L, 0L, Map.of(), 0L, 3L);
  }
}
