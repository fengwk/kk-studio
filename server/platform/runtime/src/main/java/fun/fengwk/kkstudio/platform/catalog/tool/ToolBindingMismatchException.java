package fun.fengwk.kkstudio.platform.catalog.tool;

import fun.fengwk.kkstudio.harness.api.tool.ToolBinding;

import java.util.Objects;

/**
 * 冻结 {@link ToolBinding} 与当前目录不一致时的确定性拒绝。
 *
 * <p>{@link Reason} 明确区分「当前目录中不存在」与「存在但定义或环境需求已变化」：两者都不出网，也都不按当前同名工具重放。
 */
public final class ToolBindingMismatchException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  /** 不一致类别：当前目录不存在，或存在但冻结绑定事实不一致。 */
  public enum Reason {
    /** 当前目录中不存在该模型可见工具名（例如插件已关闭或移除）。 */
    NOT_FOUND,
    /** 工具定义、贡献身份或环境需求不一致。 */
    MISMATCH
  }

  private final Reason reason;

  public ToolBindingMismatchException(Reason reason, String message) {
    super(Objects.requireNonNull(message, "message"));
    this.reason = Objects.requireNonNull(reason, "reason");
  }

  public Reason reason() {
    return reason;
  }
}
