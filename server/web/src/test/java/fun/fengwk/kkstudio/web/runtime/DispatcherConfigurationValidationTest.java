package fun.fengwk.kkstudio.web.runtime;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import fun.fengwk.kkstudio.platform.harness.configuration.HarnessDispatcherProperties;
import fun.fengwk.kkstudio.platform.harness.dispatch.HarnessWorkDispatcherConfig;

import java.util.concurrent.ExecutorService;

class DispatcherConfigurationValidationTest {

  /** 默认部署值能够完成同一组装路径的 Spring 启动。 */
  @Test
  void defaultsStartSuccessfully() {
    new ApplicationContextRunner()
        .withUserConfiguration(HarnessBeans.class)
        .run(context -> assertNull(context.getStartupFailure()));
  }

  /** 通过 Spring 绑定部署属性，确认调度器在启动时拒绝非法配置并给出前缀。 */
  @Test
  void invalidDeploymentValuesFailAtStartup() {
    check(
        "kk-studio.harness.dispatcher.",
        "lease-duration=0ms",
        "lease-duration=PT0.0015S",
        "poll-interval=0ms",
        "rejection-delay=-1ms",
        "max-dispatch-tasks=0",
        "worker.concurrency=0",
        "worker.queue-capacity=0");
  }

  private static void check(String prefix, String... invalidValues) {
    for (String value : invalidValues) {
      new ApplicationContextRunner()
          .withUserConfiguration(HarnessBeans.class)
          .withPropertyValues(prefix + value)
          .run(
              context -> {
                Throwable failure = context.getStartupFailure();
                assertNotNull(failure, prefix + value);
                boolean includesPrefix = false;
                for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
                  includesPrefix |=
                      cause.getMessage() != null
                          && cause.getMessage().contains(prefix.substring(0, prefix.length() - 1));
                }
                assertTrue(includesPrefix, prefix + value);
              });
    }
  }

  @Configuration(proxyBeanMethods = false)
  @EnableConfigurationProperties(HarnessDispatcherProperties.class)
  static class HarnessBeans {
    @Bean
    HarnessWorkDispatcherConfig config(HarnessDispatcherProperties properties) {
      return new HarnessRuntimeConfiguration().harnessWorkDispatcherConfig(properties);
    }

    @Bean(destroyMethod = "shutdown")
    ExecutorService worker(HarnessDispatcherProperties properties) {
      return new HarnessRuntimeConfiguration().harnessDispatcherWorkerExecutor(properties);
    }
  }
}
