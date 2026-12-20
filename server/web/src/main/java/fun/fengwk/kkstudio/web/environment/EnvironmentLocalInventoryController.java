package fun.fengwk.kkstudio.web.environment;

import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.daemon.DaemonOperatingSystem;
import fun.fengwk.kkstudio.platform.daemon.DaemonWorkdirSyntax;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalInventoryItem;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalInventoryResult;
import fun.fengwk.kkstudio.platform.environment.EnvironmentAccessQuery;
import fun.fengwk.kkstudio.platform.environment.dto.LocalRuntimeInventoryDTO;
import fun.fengwk.kkstudio.platform.environment.dto.LocalRuntimeInventoryRequestDTO;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;

import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Owner-scoped, on-demand read-only native runtime inventory query. */
@RestController
public class EnvironmentLocalInventoryController {

  private static final Set<String> KINDS =
      Set.of("skills", "commands", "tools", "mcpServers", "models");
  private static final int MAX_RUNTIME_CHARS = 128;

  private final EnvironmentAccessQuery access;
  private final EnvironmentHostQueries hostQueries;

  public EnvironmentLocalInventoryController(
      EnvironmentAccessQuery access, EnvironmentHostQueries hostQueries) {
    this.access = access;
    this.hostQueries = hostQueries;
  }

  @PostMapping("/api/platform/environments/{environmentId}/local-runtimes/{runtime}/inventory")
  public LocalRuntimeInventoryDTO inventory(
      @PathVariable UUID environmentId,
      @PathVariable String runtime,
      @RequestBody LocalRuntimeInventoryRequestDTO request,
      StudioPrincipal principal) {
    requireActiveOwner(environmentId, principal);
    validateRuntime(runtime);
    if (request == null) {
      throw DomainException.validation("request", "request body must not be null");
    }
    String cwd = validateCwd(request.cwd());
    String kind = validateKind(request.kind());
    HostStamp stamp =
        hostQueries
            .ready(EnvironmentId.of(environmentId))
            .orElseThrow(() -> EnvironmentHostQueries.unavailable("Environment is not ready"));
    return toDto(hostQueries.inventory(stamp, runtime, cwd, kind));
  }

  private static LocalRuntimeInventoryDTO toDto(LocalInventoryResult result) {
    LocalRuntimeInventoryDTO.Status status =
        switch (result.getKind()) {
          case OK -> LocalRuntimeInventoryDTO.Status.OK;
          case UNSUPPORTED -> LocalRuntimeInventoryDTO.Status.UNSUPPORTED;
          case UNAVAILABLE -> LocalRuntimeInventoryDTO.Status.UNAVAILABLE;
          default -> throw EnvironmentHostQueries.unavailable(
              "Local inventory query returned an invalid result");
        };
    List<LocalRuntimeInventoryDTO.Item> items =
        result.getItemsList().stream().map(EnvironmentLocalInventoryController::toItem).toList();
    return new LocalRuntimeInventoryDTO(status, result.getPartial(), items);
  }

  private static LocalRuntimeInventoryDTO.Item toItem(LocalInventoryItem item) {
    String description = item.getDescription().isEmpty() ? null : item.getDescription();
    return new LocalRuntimeInventoryDTO.Item(item.getName(), description);
  }

  private void requireActiveOwner(UUID environmentId, StudioPrincipal principal) {
    access
        .find(environmentId)
        .filter(
            state ->
                state.ownerUserId().equals(principal.userId())
                    && !state.deleted()
                    && state.ownerEnabled())
        .orElseThrow(() -> DomainException.notFound("environment"));
  }

  private static void validateRuntime(String runtime) {
    if (runtime == null
        || runtime.isBlank()
        || runtime.length() > MAX_RUNTIME_CHARS
        || !runtime.equals(runtime.strip())
        || runtime.codePoints().anyMatch(Character::isISOControl)) {
      throw DomainException.validation("runtime", "runtime must be a bounded single-line name");
    }
  }

  private static String validateCwd(String raw) {
    if (raw == null
        || raw.isBlank()
        || raw.length() > DaemonWorkdirSyntax.MAX_LENGTH
        || !raw.equals(raw.strip())
        || raw.codePoints().anyMatch(Character::isISOControl)
        || !(raw.startsWith("/")
            || DaemonWorkdirSyntax.isAbsolutePath(raw, DaemonOperatingSystem.WINDOWS))) {
      throw DomainException.validation("cwd", "cwd must be an absolute path on the target daemon");
    }
    return raw;
  }

  private static String validateKind(String kind) {
    if (kind == null || !KINDS.contains(kind)) {
      throw DomainException.validation(
          "kind", "kind must be skills, commands, tools, mcpServers or models");
    }
    return kind;
  }
}
