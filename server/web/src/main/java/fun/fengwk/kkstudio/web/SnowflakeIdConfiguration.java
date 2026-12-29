package fun.fengwk.kkstudio.web;

import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;

import fun.fengwk.kkstudio.platform.persistence.id.SnowflakeIdGenerator;

import javax.sql.DataSource;

import java.sql.SQLException;

@Configuration(proxyBeanMethods = false)
class SnowflakeIdConfiguration {
  @Bean(destroyMethod = "close")
  @Lazy(false)
  @DependsOnDatabaseInitialization
  SnowflakeIdGenerator snowflakeIdGenerator(DataSource dataSource) throws SQLException {
    return SnowflakeIdGenerator.start(dataSource);
  }
}
