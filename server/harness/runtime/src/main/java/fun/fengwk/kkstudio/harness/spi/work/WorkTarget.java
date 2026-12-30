package fun.fengwk.kkstudio.harness.spi.work;

import java.util.Objects;

/** Work mailbox target 的多态身份。 */
public record WorkTarget(WorkTargetType type, Long id) {

  public WorkTarget {
    type = Objects.requireNonNull(type, "type");
    Objects.requireNonNull(id, "id");
  }
}
