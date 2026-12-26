package fun.fengwk.kkstudio.harness.api.retry;

import java.util.List;

/** 测试共享的默认 HTTP 重试策略；与数据库初始值的一致性由 {@code PostgresqlSchemaSeedTest} 校验。 */
public final class ModelHttpErrorPolicyTestFixture {

  public static final List<Integer> DEFAULT_RETRY_STATUS_CODES =
      List.of(408, 429, 500, 502, 503, 504);
  public static final ModelHttpErrorPolicy DEFAULT =
      new ModelHttpErrorPolicy(DEFAULT_RETRY_STATUS_CODES);

  private ModelHttpErrorPolicyTestFixture() {}
}
