package fun.fengwk.kkstudio.common.id;

import java.util.Comparator;
import java.util.UUID;

/**
 * 与 PostgreSQL {@code uuid} 列一致的确定性 UUID 排序。
 *
 * <p>按 16 字节大端序（mostSignificantBits 再 leastSignificantBits，均按无符号比较）。用于跨存储一致的锁顺序与确定性候选排序。
 */
public final class UuidOrder {

  public static final Comparator<UUID> COMPARATOR = UuidOrder::compare;

  private UuidOrder() {}

  public static int compare(UUID left, UUID right) {
    int mostSignificant =
        Long.compareUnsigned(left.getMostSignificantBits(), right.getMostSignificantBits());
    if (mostSignificant != 0) {
      return mostSignificant;
    }
    return Long.compareUnsigned(left.getLeastSignificantBits(), right.getLeastSignificantBits());
  }
}
