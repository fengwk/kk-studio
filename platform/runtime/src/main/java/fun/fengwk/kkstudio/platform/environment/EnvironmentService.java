package fun.fengwk.kkstudio.platform.environment;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityRegistry;
import fun.fengwk.kkstudio.platform.daemon.DaemonCapabilityConfigurationStatus;
import fun.fengwk.kkstudio.platform.daemon.DaemonHostInfo;
import fun.fengwk.kkstudio.platform.daemon.DaemonReadyMetadata;
import fun.fengwk.kkstudio.platform.environment.dto.DaemonConfigCodec;
import fun.fengwk.kkstudio.platform.environment.dto.DaemonConfigDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentBindCodeDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentBindResponseDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentCapabilityDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentConfigurationProblemDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentCreateDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentEventDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentStatus;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentSummaryStatus;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentUpdateDTO;
import fun.fengwk.kkstudio.platform.environment.dto.McpSecretUpdateDTO;
import fun.fengwk.kkstudio.platform.environment.gateway.EnvironmentDaemonGateway;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentConnection;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentEvent;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentRegistry;
import fun.fengwk.kkstudio.platform.environment.registry.LiveEnvironmentStatus;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceRelations.AssetKind;
import fun.fengwk.kkstudio.platform.orchestration.ProductAccessRevocation;
import fun.fengwk.kkstudio.platform.persistence.PostgresqlIntegrityViolationClassifier;
import fun.fengwk.kkstudio.platform.settings.StudioNoiseKeys;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsSnapshot;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Owner-scoped Environment management and one-time Daemon binding. */
@Service
public class EnvironmentService {
  private static final String RESOURCE = "environment";

  private final EnvironmentRepository repository;
  private final EnvironmentRegistry registry;
  private final EnvironmentDaemonGateway daemonGateway;
  private final SystemSettingsSnapshot snapshot;
  private final Clock clock;
  private final StudioNoiseKeys noiseKeys;
  private final ProductAccessRevocation revocation;

  public EnvironmentService(
      EnvironmentRepository repository,
      EnvironmentRegistry registry,
      SystemSettingsSnapshot snapshot,
      Clock clock,
      StudioNoiseKeys noiseKeys,
      ProductAccessRevocation revocation,
      EnvironmentDaemonGateway daemonGateway) {
    this.repository = repository;
    this.registry = registry;
    this.daemonGateway = daemonGateway;
    this.snapshot = snapshot;
    this.clock = clock;
    this.noiseKeys = noiseKeys;
    this.revocation = revocation;
  }

  @Transactional
  public EnvironmentDTO create(UUID owner, EnvironmentCreateDTO request) {
    if (request == null) {
      throw DomainException.validation(RESOURCE, "request body must not be null");
    }
    Environment env = new Environment();
    env.setId(UUID.randomUUID());
    env.setOwnerUserId(owner);
    env.setName(validateName(request.getName()));
    env.setNote(validateNote(request.getNote()));
    env.setDaemonConfig(applyConfig(request.getDaemonConfig(), null, request.getMcpSecretPatch()));
    try {
      repository.create(env);
    } catch (DuplicateKeyException error) {
      throw DomainException.duplicate(RESOURCE, "environment name already exists", error);
    }
    return get(owner, EnvironmentId.of(env.getId()));
  }

  public EnvironmentDTO get(UUID owner, EnvironmentId id) {
    return toDto(requireOwned(owner, id, false));
  }

  public List<EnvironmentDTO> list(UUID owner) {
    return repository.listNewestFirst(owner).stream().map(this::toDto).toList();
  }

  public Optional<Instant> findReadyLeaseUntil(EnvironmentId id) {
    return registry.findReadyLeaseUntil(id);
  }

  /** Resolve the current, unexpired READY Daemon route for an Environment. */
  public Optional<EnvironmentReadyRoute> findReadyRoute(EnvironmentId id) {
    return registry.findReadyRoute(id);
  }

  /** Shared status projection for environment summaries and other narrow environment views. */
  public EnvironmentSummaryStatus summaryStatus(EnvironmentId id) {
    return registry.find(id).map(this::summaryStatus).orElseGet(EnvironmentSummaryStatus::offline);
  }

  /**
   * Public connection facts for callers that have already authorized access to this Environment.
   */
  public record ConnectionSummary(
      EnvironmentSummaryStatus status, List<EnvironmentCapabilityDTO> capabilities) {}

  public ConnectionSummary connectionSummary(EnvironmentId id) {
    return registry
        .find(id)
        .map(this::connectionSummary)
        .orElseGet(() -> new ConnectionSummary(EnvironmentSummaryStatus.offline(), List.of()));
  }

  private ConnectionSummary connectionSummary(EnvironmentConnection conn) {
    EnvironmentSummaryStatus status = summaryStatus(conn);
    return new ConnectionSummary(status, status.ready() ? capabilities(conn) : List.of());
  }

  private EnvironmentSummaryStatus summaryStatus(EnvironmentConnection conn) {
    Instant now = clock.instant();
    Duration heartbeatTimeout =
        Duration.ofMillis(snapshot.get().environment().heartbeatTimeoutMillis());
    Instant heartbeatDeadline = conn.lastSeenAt().plus(heartbeatTimeout);
    Instant deadline =
        conn.leaseUntil().isBefore(heartbeatDeadline) ? conn.leaseUntil() : heartbeatDeadline;
    boolean statusValid = deadline.isAfter(now);
    return new EnvironmentSummaryStatus(
        statusValid
            ? (conn.status() == LiveEnvironmentStatus.READY
                ? EnvironmentStatus.READY
                : EnvironmentStatus.CONNECTING)
            : EnvironmentStatus.OFFLINE,
        conn.isReady(now, heartbeatTimeout),
        statusValid ? deadline : null);
  }

  /** Display name for an already frozen internal Environment identity. */
  public String requireName(EnvironmentId id) {
    Environment env = repository.getById(id.value());
    if (env == null) {
      throw new IllegalStateException("waiting environment registry entry does not exist: " + id);
    }
    return env.getName();
  }

  @Transactional
  public EnvironmentDTO update(UUID owner, EnvironmentId id, EnvironmentUpdateDTO request) {
    if (request == null || request.getExpectedVersion() == null) {
      throw DomainException.validation(RESOURCE, "expectedVersion is required");
    }
    long version = request.getExpectedVersion();
    Environment env = lockVersion(owner, id, version);
    requireActive(env);
    env.setNote(validateNote(request.getNote()));
    env.setRelayOnly(request.isRelayOnly());
    env.setDaemonConfig(
        applyConfig(request.getDaemonConfig(), env.getDaemonConfig(), request.getMcpSecretPatch()));
    repository.updateById(env, version);
    return get(owner, id);
  }

  public List<EnvironmentEventDTO> listEvents(UUID owner, EnvironmentId id) {
    requireOwned(owner, id, false);
    return registry
        .find(id)
        .map(conn -> conn.recentEvents().stream().map(EnvironmentService::toEventDto).toList())
        .orElseGet(List::of);
  }

  @Transactional
  public EnvironmentBindCodeDTO issueBindCode(UUID owner, EnvironmentId id, long expectedVersion) {
    requireActive(lockVersion(owner, id, expectedVersion));
    String code = RegistrationTokens.generate();
    EnvironmentBindCodeDTO result = new EnvironmentBindCodeDTO();
    result.setExpiresAt(repository.saveBindCode(owner, id.value(), RegistrationTokens.hash(code)));
    result.setCode(code);
    return result;
  }

  @Transactional
  public Optional<EnvironmentBindResponseDTO> redeemBindCode(
      String environmentId, String bindCode) {
    if (environmentId == null
        || environmentId.length() != 36
        || !RegistrationTokens.isCredential(bindCode)) {
      return Optional.empty();
    }
    UUID id;
    try {
      id = UUID.fromString(environmentId);
    } catch (IllegalArgumentException invalidId) {
      return Optional.empty();
    }
    String token = RegistrationTokens.generate();
    return repository
        .redeemBindCode(id, RegistrationTokens.hash(bindCode), RegistrationTokens.hash(token))
        .map(
            name -> {
              EnvironmentBindResponseDTO result = new EnvironmentBindResponseDTO();
              result.setEnvironmentId(id.toString());
              result.setEnvironmentName(name);
              result.setDaemonToken(token);
              result.setStudioPublicKey(Base64.getEncoder().encodeToString(noiseKeys.publicKey()));
              return result;
            });
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public EnvironmentDTO archive(UUID owner, EnvironmentId id, long expectedVersion) {
    Runnable archiveWrite =
        () -> {
          requireActive(lockVersion(owner, id, expectedVersion));
          repository.archive(owner, id.value());
        };
    revocation.archiveAsset(owner, AssetKind.ENVIRONMENT, id.value(), archiveWrite);
    return get(owner, id);
  }

  @Transactional
  public void delete(UUID owner, EnvironmentId id, long expectedVersion) {
    Environment env = lockVersion(owner, id, expectedVersion);
    if (env.getArchivedAt() == null) {
      throw DomainException.conflict("ENVIRONMENT_NOT_ARCHIVED", "Environment is not archived");
    }
    try {
      repository.deleteById(owner, id.value(), expectedVersion);
    } catch (DataIntegrityViolationException error) {
      if (PostgresqlIntegrityViolationClassifier.isForeignKeyViolation(error)) {
        throw DomainException.inUse(
            RESOURCE, "cannot delete environment due to existing references", error);
      }
      throw error;
    }
  }

  private Environment requireOwned(UUID owner, EnvironmentId id, boolean lock) {
    Environment env = repository.findOwned(owner, id.value(), lock);
    if (env == null) {
      throw DomainException.notFound(RESOURCE);
    }
    return env;
  }

  private Environment lockVersion(UUID owner, EnvironmentId id, long version) {
    Environment env = requireOwned(owner, id, true);
    if (env.getVersion() != version) {
      throw DomainException.versionConflict(RESOURCE, version, env.getVersion());
    }
    return env;
  }

  private static void requireActive(Environment env) {
    if (env.getArchivedAt() != null) {
      throw DomainException.inUse(RESOURCE, "environment is archived");
    }
  }

  private static EnvironmentEventDTO toEventDto(EnvironmentEvent event) {
    EnvironmentEventDTO dto = new EnvironmentEventDTO();
    dto.setOccurredAt(event.time());
    dto.setLevel(event.level());
    dto.setType(event.type());
    dto.setMessage(event.message());
    return dto;
  }

  public static String validateName(String raw) {
    if (raw == null || raw.isBlank()) {
      throw DomainException.validation(RESOURCE, "environment name must not be blank");
    }
    if (!raw.equals(raw.strip())) {
      throw DomainException.validation(
          RESOURCE, "environment name must not contain surrounding whitespace");
    }
    if (raw.indexOf('/') >= 0 || raw.codePoints().anyMatch(Character::isISOControl)) {
      throw DomainException.validation(
          RESOURCE, "environment name must not contain '/' or control characters");
    }
    if (raw.length() > 64) {
      throw DomainException.validation(RESOURCE, "environment name must be <= 64 characters");
    }
    return raw;
  }

  public static String validateNote(String raw) {
    if (raw == null) {
      return null;
    }
    if (raw.codePoints().anyMatch(Character::isISOControl)
        || raw.indexOf('\u2028') >= 0
        || raw.indexOf('\u2029') >= 0) {
      throw DomainException.validation(
          RESOURCE, "environment note must not contain control characters");
    }
    String note = raw.strip();
    if (note.length() > 512) {
      throw DomainException.validation(RESOURCE, "environment note must be <= 512 characters");
    }
    return note.isEmpty() ? null : note;
  }

  public static DaemonConfigDTO validateDaemonConfig(DaemonConfigDTO config) {
    try {
      return DaemonConfigCodec.validate(config);
    } catch (IllegalArgumentException error) {
      throw DomainException.validation(RESOURCE, error.getMessage());
    }
  }

  private static DaemonConfigDTO applyConfig(
      DaemonConfigDTO config, DaemonConfigDTO current, Map<String, McpSecretUpdateDTO> patch) {
    try {
      return validateDaemonConfig(DaemonConfigCodec.applySecretUpdates(config, current, patch));
    } catch (IllegalArgumentException error) {
      throw DomainException.validation(RESOURCE, error.getMessage());
    }
  }

  private List<EnvironmentConfigurationProblemDTO> configurationProblems(
      EnvironmentId id, boolean ready) {
    if (!ready) {
      return List.of();
    }
    return daemonGateway
        .server()
        .runtimeStatus(id)
        .map(
            runtime ->
                runtime.status().capabilityConfigurations().stream()
                    .filter(status -> status.error() != null)
                    .map(EnvironmentService::toConfigurationProblem)
                    .toList())
        .orElseGet(List::of);
  }

  private static EnvironmentConfigurationProblemDTO toConfigurationProblem(
      DaemonCapabilityConfigurationStatus status) {
    EnvironmentConfigurationProblemDTO dto = new EnvironmentConfigurationProblemDTO();
    dto.setCapability(status.capability());
    dto.setVersion(status.error().version());
    dto.setCode(status.error().code());
    dto.setField(status.error().field());
    return dto;
  }

  private EnvironmentDTO toDto(Environment env) {
    EnvironmentDTO dto = new EnvironmentDTO();
    dto.setId(env.getId().toString());
    dto.setName(env.getName());
    dto.setNote(env.getNote());
    dto.setRelayOnly(env.isRelayOnly());
    dto.setDaemonConfig(DaemonConfigCodec.redactForOwner(env.getDaemonConfig()));
    dto.setArchivedAt(env.getArchivedAt());
    dto.setVersion(env.getVersion());
    dto.setCreatedAt(env.getCreatedAt());
    dto.setUpdatedAt(env.getUpdatedAt());

    EnvironmentId id = EnvironmentId.of(env.getId());
    EnvironmentConnection conn =
        env.getArchivedAt() == null ? registry.find(id).orElse(null) : null;
    if (conn == null) {
      dto.setStatus(EnvironmentStatus.OFFLINE);
      dto.setReady(false);
      dto.setCapabilities(List.of());
      dto.setConfigurationProblems(List.of());
      return dto;
    }
    ConnectionSummary summary = connectionSummary(conn);
    EnvironmentSummaryStatus status = summary.status();
    dto.setStatus(status.status());
    dto.setStatusExpiresAt(status.statusExpiresAt());
    dto.setReady(status.ready());
    dto.setLastSeenAt(conn.lastSeenAt());
    DaemonReadyMetadata ready = conn.readyMetadata();
    DaemonHostInfo host = ready == null ? null : ready.hostInfo();
    dto.setOperatingSystem(host == null ? null : host.operatingSystem());
    dto.setTimeZone(host == null ? null : host.timeZone());
    dto.setUserName(host == null ? null : host.userName());
    dto.setHomeDirectory(host == null ? null : host.homeDirectory());
    dto.setDaemonVersion(ready == null ? null : ready.daemonVersion());
    dto.setConfigurationProblems(configurationProblems(id, status.ready()));
    dto.setCapabilities(summary.capabilities());
    return dto;
  }

  private static List<EnvironmentCapabilityDTO> capabilities(EnvironmentConnection conn) {
    return EnvironmentCapabilityRegistry.names().stream()
        .map(
            name -> {
              EnvironmentCapabilityDTO capability = new EnvironmentCapabilityDTO();
              capability.setName(name);
              capability.setEnabled(conn.enabledCapabilities().contains(name));
              return capability;
            })
        .toList();
  }
}
