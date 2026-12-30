package fun.fengwk.kkstudio.harness.environment;

import fun.fengwk.kkstudio.common.number.DecimalLongs;

/** Environment 的持久化路由身份；文本形态为规范正十进制。 */
public record EnvironmentId(Long value) {

  public EnvironmentId {
    DecimalLongs.requirePositive(value, "environmentId");
  }

  public static EnvironmentId parse(String value) {
    return of(DecimalLongs.parsePositive(value, "environmentId"));
  }

  public static EnvironmentId of(Long value) {
    return new EnvironmentId(value);
  }

  @Override
  public String toString() {
    return value.toString();
  }
}
