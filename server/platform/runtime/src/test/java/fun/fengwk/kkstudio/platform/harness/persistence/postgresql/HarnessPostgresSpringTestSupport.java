package fun.fengwk.kkstudio.platform.harness.persistence.postgresql;

import static fun.fengwk.kkstudio.platform.harness.HarnessTestIds.nextTestId;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

import fun.fengwk.kkstudio.common.id.IdGenerator;
import fun.fengwk.kkstudio.platform.persistence.test.PostgresSpringTestSupport;

/**
 * Harness integration tests use PostgreSQL with deterministic IDs in place of the web composition
 * root.
 */
@Import(HarnessPostgresSpringTestSupport.IdConfiguration.class)
public abstract class HarnessPostgresSpringTestSupport extends PostgresSpringTestSupport {

  @TestConfiguration(proxyBeanMethods = false)
  static class IdConfiguration {
    @Bean
    IdGenerator harnessTestIdGenerator() {
      return () -> nextTestId();
    }
  }
}
