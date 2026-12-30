package fun.fengwk.kkstudio.platform.environment;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;

import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.platform.account.DirectShareService;
import fun.fengwk.kkstudio.platform.account.StudioUserLock;
import fun.fengwk.kkstudio.platform.events.PlatformAccessRevokedEvent.AssetType;

@Service
public class EnvironmentShareService extends DirectShareService {

  public EnvironmentShareService(
      EnvironmentShareRepository repository,
      StudioUserLock users,
      ApplicationEventPublisher events,
      NotificationBus notifications) {
    super(repository, AssetType.ENVIRONMENT, users, events, notifications);
  }
}
