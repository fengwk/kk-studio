package fun.fengwk.kkstudio.web;

import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.DependsOn;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.platform.account.StudioAccountService;

/** Runs after Flyway and before the production web server starts accepting requests. */
@Component
@Profile("prod")
@DependsOnDatabaseInitialization
@DependsOn("snowflakeIdGenerator")
class ProductionAdminBootstrap implements InitializingBean {
  private final StudioAccountService accounts;

  ProductionAdminBootstrap(StudioAccountService accounts) {
    this.accounts = accounts;
  }

  @Bean
  static BeanFactoryPostProcessor rejectDisposableProfiles(Environment environment) {
    return factory -> {
      if (environment.matchesProfiles("dev", "e2e")) {
        throw new IllegalStateException("The prod profile cannot be combined with dev or e2e");
      }
    };
  }

  @Override
  public void afterPropertiesSet() {
    accounts.bootstrapAdmin(
        System.getenv("KK_STUDIO_BOOTSTRAP_ADMIN_USERNAME"),
        System.getenv("KK_STUDIO_BOOTSTRAP_ADMIN_PASSWORD"));
  }
}
