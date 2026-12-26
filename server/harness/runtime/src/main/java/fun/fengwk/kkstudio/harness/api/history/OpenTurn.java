package fun.fengwk.kkstudio.harness.api.history;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.harness.api.session.ToolCallMessageContent;

import java.util.List;
import java.util.Objects;

/**
 * 未关闭 Turn 的只读事实，由 {@link TurnPathValidator} 沿路径归约得出。
 *
 * <p>{@code assistantResult} 是该 Turn 唯一的结果 Entry（含原生压缩的 {@link NativeCompactionPayload}），尚未产生时为
 * {@code null}；{@code toolCalls} 与 {@code toolResultCount} 分别是结果声明的工具调用和已按序匹配的工具结果；{@code hasInput}
 * 表示该 Turn 的输入段已满足（USER/CUSTOM 输入或被 INPUT Turn 接纳的通知）。
 */
public record OpenTurn(
    Entry start,
    @Nullable Entry assistantResult,
    List<ToolCallMessageContent> toolCalls,
    int toolResultCount,
    boolean hasInput) {

  public OpenTurn {
    start = Objects.requireNonNull(start, "start");
    toolCalls = List.copyOf(toolCalls);
  }
}
