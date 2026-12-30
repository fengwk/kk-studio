package fun.fengwk.kkstudio.platform.catalog.definition;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.events.PlatformAccessRevokedEvent.AssetType;
import fun.fengwk.kkstudio.platform.sharing.DirectShareRepository;
import fun.fengwk.kkstudio.platform.sharing.DirectShareService;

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

  public AgentShareService(DirectShareRepository repository) {
    super(repository, AssetType.AGENT);
  }

  @Transactional
  public void setCliPermissions(Long userId, Long id, List<String> cliPermissions) {
    if (cliPermissions == null
        || cliPermissions.stream().anyMatch(p -> p == null || !PERMISSIONS.contains(p))
        || new HashSet<>(cliPermissions).size() != cliPermissions.size()) {
      throw DomainException.validation("cliPermissions", "Expected distinct CLI permissions");
    }
    repository.updateCli(userId, positive(id), cliPermissions);
  }

  public List<String> effectiveCliPermissions(Long userId, Long id) {
    return repository.effectiveCli(userId, positive(id));
  }
}
