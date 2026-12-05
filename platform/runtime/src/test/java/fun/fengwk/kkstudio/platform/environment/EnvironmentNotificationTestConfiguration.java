package fun.fengwk.kkstudio.platform.environment;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

import fun.fengwk.kkstudio.platform.notification.PostgresNotificationBus;

import javax.sql.DataSource;

import java.time.Duration;

/**
 * Environment-local PostgreSQL notification wiring for tests that verify committed NOTIFY delivery.
 */
@TestConfiguration(proxyBeanMethods = false)
public class EnvironmentNotificationTestConfiguration {

  @Bean
  PostgresNotificationBus environmentTestNotificationBus(DataSource dataSource) {
    return new PostgresNotificationBus(
        dataSource, () -> Duration.ofMillis(100), () -> Duration.ofMillis(100));
  }
}
