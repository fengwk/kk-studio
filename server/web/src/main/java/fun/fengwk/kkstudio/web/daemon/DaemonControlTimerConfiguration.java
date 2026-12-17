package fun.fengwk.kkstudio.web.daemon;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

/** Scheduler used for bounded daemon control exchanges. */
@Configuration(proxyBeanMethods = false)
public class DaemonControlTimerConfiguration {

  @Bean(name = "daemonControlTimers", destroyMethod = "shutdown")
  public ScheduledExecutorService daemonControlTimers() {
    return Executors.newSingleThreadScheduledExecutor(
        Thread.ofPlatform().name("daemon-control-deadline").daemon(true).factory());
  }
}
