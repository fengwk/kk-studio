package fun.fengwk.kkstudio.ide;

import io.micrometer.context.ContextExecutorService;
import io.micrometer.context.ContextSnapshotFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUseAccess;
import fun.fengwk.kkstudio.ide.daemon.IdeCommandTransport;
import fun.fengwk.kkstudio.ide.gateway.IdeBrowserSessionRegistry;
import fun.fengwk.kkstudio.ide.view.IdeBootstrapTicketService;
import fun.fengwk.kkstudio.ide.view.IdeDataGrantService;
import fun.fengwk.kkstudio.ide.view.IdeLeaseCoordinator;
import fun.fengwk.kkstudio.ide.view.IdeViewService;
import fun.fengwk.kkstudio.ide.view.IdeViewSnapshotStore;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.orchestration.SessionBlobAccess;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobContentService;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** IDE 视图控制的 Platform 装配：控制服务、唯一权威快照、租约协调与一次性 bootstrap 票据存储。 */
@Configuration(proxyBeanMethods = false)
public class EnvironmentIdeConfiguration {

  @Bean
  public IdeCommandTransport ideCommandTransport(EnvironmentDaemonServer server) {
    return new IdeCommandTransport(server);
  }

  @Bean
  @ConditionalOnMissingBean
  public IdeBootstrapTicketService ideBootstrapTicketService() {
    return new IdeBootstrapTicketService();
  }

  @Bean
  @ConditionalOnMissingBean
  public IdeViewSnapshotStore ideViewSnapshotStore(IdeCommandTransport transport) {
    return new IdeViewSnapshotStore(transport);
  }

  @Bean
  @ConditionalOnMissingBean
  public IdeBrowserSessionRegistry ideBrowserSessionRegistry(StudioAccountService accounts) {
    return new IdeBrowserSessionRegistry(accounts);
  }

  @Bean
  public IdeViewService ideViewService(
      IdeCommandTransport ideCommandTransport,
      IdeBootstrapTicketService bootstrapTickets,
      IdeBrowserUseAccess browserUse,
      IdeViewSnapshotStore snapshots,
      SpaceAccess chatSpaceAccess,
      SessionBlobAccess sessionBlobAccess,
      StorageBlobContentService blobContentService,
      IdeDataGrantService ideDataGrants) {
    return new IdeViewService(
        ideCommandTransport,
        bootstrapTickets,
        browserUse,
        snapshots,
        IdeViewService.DEFAULT_COMMAND_TIMEOUT,
        chatSpaceAccess,
        sessionBlobAccess,
        blobContentService,
        ideDataGrants);
  }

  @Bean(destroyMethod = "shutdownNow")
  @ConditionalOnMissingBean(name = "ideLeaseExecutor")
  public ExecutorService ideLeaseExecutor(ContextSnapshotFactory contextSnapshotFactory) {
    return ContextExecutorService.wrap(
        Executors.newVirtualThreadPerTaskExecutor(), contextSnapshotFactory);
  }

  @Bean
  @ConditionalOnMissingBean
  public IdeLeaseCoordinator ideLeaseCoordinator(
      IdeViewService ideViewService,
      IdeCommandTransport ideCommandTransport,
      IdeBrowserUseAccess browserUse,
      SpaceAccess chatSpaceAccess,
      NotificationBus notifications,
      IdeDataGrantService ideDataGrants,
      @Qualifier("ideLeaseExecutor") ExecutorService ideLeaseExecutor) {
    return new IdeLeaseCoordinator(
        ideViewService,
        ideCommandTransport,
        browserUse,
        chatSpaceAccess,
        notifications,
        ideLeaseExecutor,
        ideDataGrants);
  }
}
