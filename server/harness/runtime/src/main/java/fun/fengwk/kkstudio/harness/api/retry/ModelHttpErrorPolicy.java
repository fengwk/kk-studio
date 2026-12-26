package fun.fengwk.kkstudio.harness.api.retry;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * 模型 HTTP 失败的自动重试白名单策略。
 *
 * <p>只承载 400–599 的 HTTP error 状态：状态命中 retry 集合时允许进入既有重试预算，未列出即直接失败。该策略只决定 retry
 * eligibility，不是第二个重试预算；实际延迟与次数仍由 {@link InvocationRetryPolicy} 唯一决策。
 *
 * <p>带 HTTP 状态的失败仅由名单决定，前提是未被 {@code retryable:false}、CONTEXT_LIMIT 或 CANCELLED 否决；无 HTTP
 * 状态的候选走共享预算，不经过本策略。默认白名单由初始化 SQL 的 {@code system_setting} 种子行唯一给出。
 */
public record ModelHttpErrorPolicy(List<Integer> retryStatusCodes) {

  public ModelHttpErrorPolicy {
    retryStatusCodes = requireStatusCodes(retryStatusCodes, "retryStatusCodes");
  }

  /** 状态命中白名单即允许重试；未列出直接失败。 */
  public boolean allowsRetry(int statusCode) {
    return retryStatusCodes.contains(statusCode);
  }

  /** 仅接受 400–599 的整型状态；拒绝 null 元素、重复与越界，空列表合法（表示不自动重试任何 HTTP 错误）。 */
  private static List<Integer> requireStatusCodes(List<Integer> source, String name) {
    Objects.requireNonNull(source, name);
    List<Integer> copy = new ArrayList<>(source.size());
    for (Integer status : source) {
      if (status == null || status < 400 || status > 599) {
        throw new IllegalArgumentException(name + " must contain only HTTP error statuses 400-599");
      }
      if (copy.contains(status)) {
        throw new IllegalArgumentException(name + " must not contain duplicate statuses");
      }
      copy.add(status);
    }
    return List.copyOf(copy);
  }
}
