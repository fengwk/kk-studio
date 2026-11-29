package fun.fengwk.kkstudio.canvas.function;

/**
 * Adapter 已明确确认本次外部任务未创建。可在提交或恢复查询时抛出；Runtime 将 Run 置为 {@code FAILED}。 普通异常、超时或无法确认的响应不能作为未提交的证据。
 */
public final class CanvasFunctionNotSubmittedException extends RuntimeException {}
