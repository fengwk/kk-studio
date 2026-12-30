package fun.fengwk.kkstudio.platform.environment;

import org.springframework.stereotype.Service;

import fun.fengwk.kkstudio.platform.events.PlatformAccessRevokedEvent.AssetType;
import fun.fengwk.kkstudio.platform.sharing.DirectShareRepository;
import fun.fengwk.kkstudio.platform.sharing.DirectShareService;

@Service
public class EnvironmentShareService extends DirectShareService {

  public EnvironmentShareService(DirectShareRepository repository) {
    super(repository, AssetType.ENVIRONMENT);
  }
}
