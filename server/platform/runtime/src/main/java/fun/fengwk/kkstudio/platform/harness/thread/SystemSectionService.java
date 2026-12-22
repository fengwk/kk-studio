package fun.fengwk.kkstudio.platform.harness.thread;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.SystemPayload;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessSystemSectionDTO;
import fun.fengwk.kkstudio.platform.harness.store.HarnessSystemSectionQuery;
import fun.fengwk.kkstudio.platform.harness.task.SystemSection;
import fun.fengwk.kkstudio.platform.orchestration.HarnessVisibility;

import java.util.UUID;

/** 会话可见性不等于提示词来源的正文读取权。 */
@Service
public class SystemSectionService {
  private final HarnessRuntime runtime;
  private final HarnessVisibility visibility;
  private final HarnessSystemSectionQuery query;

  public SystemSectionService(
      HarnessRuntime runtime, HarnessVisibility visibility, HarnessSystemSectionQuery query) {
    this.runtime = runtime;
    this.visibility = visibility;
    this.query = query;
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public HarnessSystemSectionDTO read(
      StudioPrincipal viewer, UUID session, UUID entry, String name) {
    visibility.requireSession(viewer, session);
    var head = runtime.getSessionEntryPath(session, entry).head();
    if (!(head.payload() instanceof SystemPayload system) || !system.sections().containsKey(name)) {
      throw HarnessVisibility.notFound();
    }
    var identity = query.identity(session, entry);
    var section = SystemSection.find(name);
    UUID owner = owner(section, identity);
    if (owner == null || !owner.equals(viewer.userId())) {
      throw DomainException.forbidden(
          "SYSTEM_SECTION_PRIVATE", "Only the system section source owner may read its text");
    }
    return new HarnessSystemSectionDTO(system.sections().get(name));
  }

  static UUID owner(SystemSection section, TurnIdentity identity) {
    if (section == null || identity == null) {
      return null;
    }
    return switch (section.owner()) {
      case AGENT -> identity.agent().ownerId();
      case ACTOR -> identity.actorId();
      case ENVIRONMENT -> {
        var source = HarnessJson.STRICT.readTree(identity.authorizationSource());
        if (source.has("delegations")) {
          source = HarnessJson.STRICT.readTree(source.path("rootAuthorization").asText());
        }
        var value = source.path("environment").path("ownerId");
        yield value.isString() ? UUID.fromString(value.asText()) : null;
      }
    };
  }
}
