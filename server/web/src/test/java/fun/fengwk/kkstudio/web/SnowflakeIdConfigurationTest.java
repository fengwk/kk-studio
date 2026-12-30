package fun.fengwk.kkstudio.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;
import org.flywaydb.core.api.migration.JavaMigration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.DependsOn;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import fun.fengwk.kkstudio.common.id.IdGenerator;

import javax.sql.DataSource;

import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

@Testcontainers
class SnowflakeIdConfigurationTest {
  @Container
  private static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");

  @Test
  void flywayThenWorkerThenAdminDependencyAndNoFallbackWhenWorkerUnavailable() {
    var source =
        new DriverManagerDataSource(
            postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    var jdbc = new JdbcTemplate(source);
    var generator = new AtomicReference<IdGenerator>();
    var bootstrapCalls = new AtomicInteger();
    // Use the production bootstrap dependency without invoking its credential-reading callback.
    var runner =
        new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(FlywayAutoConfiguration.class))
            .withUserConfiguration(SnowflakeIdConfiguration.class)
            .withPropertyValues("spring.flyway.locations=classpath:snowflake-wiring-test")
            .withBean(DataSource.class, () -> source)
            .withBean(JavaMigration.class, V1__TestWorkerTable::new)
            .withBean(
                "adminProbe",
                InitializingBean.class,
                () ->
                    () -> {
                      assertThat(
                              jdbc.queryForObject(
                                  """
              SELECT count(*) FROM snowflake_id_worker WHERE owner_token IS NOT NULL AND until_ms > 0
              """,
                                  Integer.class))
                          .isEqualTo(1);
                      bootstrapCalls.incrementAndGet();
                    },
                definition ->
                    definition.setDependsOn(
                        ProductionAdminBootstrap.class.getAnnotation(DependsOn.class).value()));
    runner.run(
        context -> {
          assertThat(context).hasSingleBean(IdGenerator.class);
          generator.set(context.getBean(IdGenerator.class));
          assertThat(generator.get().nextId()).isPositive();
        });
    assertThrows(IllegalStateException.class, () -> generator.get().nextId());

    assertThat(bootstrapCalls.get()).isEqualTo(1);
    jdbc.update("DELETE FROM snowflake_id_worker");
    runner.run(
        context -> {
          assertThat(context).hasFailed();
          assertThat(context.getStartupFailure())
              .hasRootCauseMessage("No usable Snowflake worker window at startup");
          assertThat(bootstrapCalls.get()).isEqualTo(1);
        });
  }

  static final class V1__TestWorkerTable extends BaseJavaMigration {
    @Override
    public void migrate(Context context) throws SQLException {
      try (var statement = context.getConnection().createStatement()) {
        statement.execute(
            """
            CREATE TABLE snowflake_id_worker (
                worker_id smallint PRIMARY KEY CHECK (worker_id BETWEEN 0 AND 255),
                owner_token uuid,
                until_ms bigint NOT NULL DEFAULT 0 CHECK (until_ms >= 0),
                created_at timestamptz(3) NOT NULL DEFAULT current_timestamp,
                updated_at timestamptz(3) NOT NULL DEFAULT current_timestamp
            )
            """);
        statement.execute("INSERT INTO snowflake_id_worker(worker_id) VALUES (0)");
      }
    }
  }
}
