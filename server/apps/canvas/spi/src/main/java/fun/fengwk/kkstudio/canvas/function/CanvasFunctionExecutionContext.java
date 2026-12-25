package fun.fengwk.kkstudio.canvas.function;

import java.io.InputStream;
import java.util.Map;
import java.util.UUID;

/** Foundation 向 provider adapter 暴露的最小强一致执行能力。 */
public interface CanvasFunctionExecutionContext {

  /**
   * 持久化 adapter 自己的恢复事实，{@code stage} 会作为运行进度在前端展示。
   *
   * <p>用于记录准备和查询阶段可续做的进展；外部任务身份由 {@link CanvasFunctionSubmission#submit} 返回，不经过本方法。本地确定性计算不得写
   * checkpoint，因为每次写入都会推进 Canvas revision。
   */
  void checkpoint(String stage, Map<String, Object> adapterState);

  boolean isRunning();

  CanvasFunctionResourceStream openOriginal(CanvasFunctionFrozenReference reference);

  /** 把冻结计划中的媒体槽位物化为不可变 Blob Resource；相同槽位重复调用返回同一 Resource。 */
  UUID materializeOutput(CanvasFunctionFrozenOutput output, InputStream content);

  /** 把冻结计划中的 {@code TEXT} 槽位物化为内联文本 Resource；相同槽位重复调用返回同一 Resource。 */
  UUID materializeTextOutput(CanvasFunctionFrozenOutput output, String text);
}
