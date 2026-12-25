package fun.fengwk.kkstudio.canvas.function;

import java.util.List;
import java.util.UUID;

/**
 * 一个构建期插件对外声明并执行的 Canvas Function 集合。
 *
 * <p>一次执行分三步，Runtime 在步骤之间持久化提交事实：
 *
 * <ol>
 *   <li>{@link #prepare}：Run 仍为 {@code PENDING}。上传输入、运行提示词任务并组装请求，不得创建外部任务。普通异常使 Run 记为 {@code
 *       FAILED}；停机移交或节点崩溃后会在其他节点重新调用，需要续做的进展用 {@link CanvasFunctionExecutionContext#checkpoint} 记录。
 *   <li>{@link CanvasFunctionSubmission#submit}：Runtime 写入 {@code SUBMITTING} 后调用，每个 Run
 *       最多一次；返回的任务身份与 {@code SUBMITTED} 一起落库。
 *   <li>{@link #execute}：只查询并物化原任务，绝不重新提交；停机移交后由其他节点继续。刚提交或人工恢复后首次进入时 {@code stage} 为 {@code
 *       SUBMITTED}。
 * </ol>
 *
 * <p>查询时才能确认任务未创建的，抛 {@link CanvasFunctionNotSubmittedException}；无法确认外部结果的，抛 {@link
 * CanvasFunctionUnknownException}。
 *
 * <p>取消是 best effort：外部取消失败不能回滚已经写入的 CANCELLED 终态。实现不得直接修改节点、Run、pin 或自建任务表，只能通过 {@link
 * CanvasFunctionExecutionContext} 的能力表达进展。
 */
public interface CanvasFunctionAdapter {

  List<CanvasFunctionDefinition> functions();

  boolean enabled();

  String unavailableReason();

  void preflight(CanvasFunctionFrozenRun run);

  /** 准备并返回外部提交；默认实现供本地函数使用，不做准备，也不创建外部任务。 */
  default CanvasFunctionSubmission prepare(
      CanvasFunctionExecutionContext context, CanvasFunctionFrozenRun run) {
    return run::adapterState;
  }

  List<UUID> execute(CanvasFunctionExecutionContext context, CanvasFunctionFrozenRun run);

  default void cancel(CanvasFunctionFrozenRun run) {}
}
