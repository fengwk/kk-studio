package fun.fengwk.kkstudio.platform.catalog.definition;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.platform.account.DirectShareService;
import fun.fengwk.kkstudio.platform.account.StudioUserLock;
import fun.fengwk.kkstudio.platform.events.PlatformAccessRevokedEvent.AssetType;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

@Service
public class AgentShareService extends DirectShareService {
  private static final Set<String> PERMISSIONS =
      Set.of(
          "READ",
          "COLLABORATE",
          "ORGANIZE",
          "MANAGE_AGENT",
          "MANAGE_SCHEDULE",
          "MANAGE_RESOURCE",
          "SHARE",
          "DELETE");

  private final AgentShareRepository agents;

  public AgentShareService(
      AgentShareRepository repository,
      StudioUserLock users,
      ApplicationEventPublisher events,
      NotificationBus notifications) {
    super(repository, AssetType.AGENT, users, events, notifications);
    this.agents = repository;
  }

  @Transactional
  public void setCliPermissions(Long userId, Long id, List<String> cliPermissions) {
    if (cliPermissions == null
        || cliPermissions.stream().anyMatch(p -> p == null || !PERMISSIONS.contains(p))
        || new HashSet<>(cliPermissions).size() != cliPermissions.size()) {
      throw DomainException.validation("cliPermissions", "Expected distinct CLI permissions");
    }
    Long owner = agents.shareOwner(userId, positive(id));
    lockEnabled(Set.of(owner, userId));
    requireOwner(owner, id);
    agents.updateCli(userId, id, cliPermissions);
    changed(id, owner, userId);
  }

  public List<String> effectiveCliPermissions(Long userId, Long id) {
    return effectiveCliPermissions(userId, id, false);
  }

  public List<String> effectiveCliPermissions(Long userId, Long id, boolean requireShell) {
    return agents.effectiveCli(userId, positive(id), requireShell);
  }
}
