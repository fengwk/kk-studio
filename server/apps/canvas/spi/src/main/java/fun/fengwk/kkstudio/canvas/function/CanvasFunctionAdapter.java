package fun.fengwk.kkstudio.canvas.function;

import java.util.List;
import java.util.Optional;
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
 *       最多一次；返回的任务身份与 {@code SUBMITTED} 一起落库。只在本地计算的函数没有这一步，Run 保持 {@code PENDING}。
 *   <li>{@link #execute}：保存结果。已提交的 Run 只查询原任务，绝不重新提交；停机移交后由其他节点继续。刚提交或人工恢复后首次进入时 {@code stage} 为
 *       {@code SUBMITTED}。
 * </ol>
 *
 * <p>确认任务没有创建或已经失败时，抛 {@link CanvasFunctionFailedException}。已提交的 Run 在 {@code execute}
 * 中抛出其它异常，只说明没取回结果，记为 {@code UNKNOWN}，恢复后继续取回；{@link CanvasFunctionUnknownException}
 * 可以给出更具体的公开原因。没有提交过外部任务的 Run 执行异常时记为 {@code FAILED}。
 *
 * <p>取消是 best effort：外部取消失败不能回滚已经写入的 CANCELLED 终态。实现不得直接修改节点、Run、pin 或自建任务表，只能通过 {@link
 * CanvasFunctionExecutionContext} 的能力表达进展。
 */
public interface CanvasFunctionAdapter {

  List<CanvasFunctionDefinition> functions();

  boolean enabled();

  String unavailableReason();

  void preflight(CanvasFunctionFrozenRun run);

  /** 准备并返回外部提交；只在本地计算的函数没有外部提交，使用默认实现。 */
  default Optional<CanvasFunctionSubmission> prepare(
      CanvasFunctionExecutionContext context, CanvasFunctionFrozenRun run) {
    return Optional.empty();
  }

  List<UUID> execute(CanvasFunctionExecutionContext context, CanvasFunctionFrozenRun run);

  default void cancel(CanvasFunctionFrozenRun run) {}
}
