package fun.fengwk.kkstudio.platform.orchestration.relay;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

import fun.fengwk.kkstudio.platform.daemon.relay.RelayConnections;

import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;

/** Imported by the server host to install Daemon relay and Temp transfer services. */
@Import({
  RelayRouter.class,
  RelayTarget.class,
  RelayNodeClient.class,
  NodeRelayIngress.class,
  RelayP2pSignalService.class,
  FileGrants.class,
  ManagedTempPublisher.class,
  TempArchiveTransfer.class
})
public class DaemonRelayConfiguration {
  @Bean
  public RelayConnections relayConnections() {
    return new RelayConnections();
  }

  @Bean(destroyMethod = "shutdownNow")
  public ScheduledExecutorService relayTimers() {
    var scheduler =
        new ScheduledThreadPoolExecutor(
            1, Thread.ofPlatform().name("relay-timer").daemon(true).factory());
    scheduler.setRemoveOnCancelPolicy(true);
    return scheduler;
  }
}
