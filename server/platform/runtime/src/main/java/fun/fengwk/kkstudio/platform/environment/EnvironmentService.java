package fun.fengwk.kkstudio.platform.environment;

import org.springframework.beans.BeanUtils;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.id.IdGenerator;
import fun.fengwk.kkstudio.common.number.DecimalLongs;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityRegistry;
import fun.fengwk.kkstudio.platform.daemon.DaemonHostInfo;
import fun.fengwk.kkstudio.platform.daemon.DaemonReadyMetadata;
import fun.fengwk.kkstudio.platform.environment.EnvironmentRepository.Asset;
import fun.fengwk.kkstudio.platform.environment.config.DaemonConfigCodec;
import fun.fengwk.kkstudio.platform.environment.dto.DaemonConfigDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentBindCodeDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentBindResponseDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentCapabilityDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentConfigurationProblemDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentCreateDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentDefinitionDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentEventDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentStatus;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentSummaryStatus;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentUpdateDTO;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentConfigurationProblem;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentConnection;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentEvent;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentReadyRoute;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentRegistry;
import fun.fengwk.kkstudio.platform.environment.registry.LiveEnvironmentStatus;
import fun.fengwk.kkstudio.platform.environment.registry.RegistrationTokens;
import fun.fengwk.kkstudio.platform.events.PlatformAccessRevokedEvent;
import fun.fengwk.kkstudio.platform.events.PlatformAccessRevokedEvent.AssetType;
import fun.fengwk.kkstudio.platform.secret.SecretUpdate;
import fun.fengwk.kkstudio.platform.settings.StudioNoiseKeys;

import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/** Owner-scoped Environment management and one-time Daemon binding. */
@Service
public class EnvironmentService {
  private static final String RESOURCE = "environment";

  private final EnvironmentRepository repository;
  private final EnvironmentRegistry registry;
  private final Clock clock;
  private final StudioNoiseKeys noiseKeys;
  private final ApplicationEventPublisher events;

  private final EnvironmentShareService shares;
  private final IdGenerator idGenerator;

  public EnvironmentService(
      EnvironmentRepository repository,
      EnvironmentRegistry registry,
      Clock clock,
      StudioNoiseKeys noiseKeys,
      ApplicationEventPublisher events,
      EnvironmentShareService shares,
      IdGenerator idGenerator) {
    this.shares = shares;
    this.idGenerator = Objects.requireNonNull(idGenerator, "idGenerator");
    this.repository = repository;
    this.registry = registry;
    this.clock = clock;
    this.noiseKeys = noiseKeys;
    this.events = events;
  }

  @Transactional
  public EnvironmentDTO create(Long owner, EnvironmentCreateDTO request) {
    if (request == null) {
      throw DomainException.validation(RESOURCE, "request body must not be null");
    }
    var mcp = repository.lockSelection(owner, Asset.MCP, request.getMcpServerIds());
    var skills = repository.lockSelection(owner, Asset.SKILL, request.getSkillPackageIds());
    Environment env = new Environment();
    env.setId(idGenerator.nextId());
    env.setOwnerUserId(owner);
    env.setName(validateName(request.getName()));
    env.setNote(validateNote(request.getNote()));
    env.setConfigJson(applyConfigJson(request.getDaemonConfig(), null, request.getVariables()));
    try {
      repository.create(env);
    } catch (DuplicateKeyException error) {
      throw DomainException.duplicate(RESOURCE, "environment name already exists", error);
    }
    saveSelections(env, mcp, skills);
    shares.assetChanged(owner, env.getId());
    return get(owner, EnvironmentId.of(env.getId()));
  }

  private void saveSelections(Environment env, List<Long> mcp, List<Long> skills) {
    repository.replaceSelection(env.getId(), Asset.MCP, mcp);
    repository.replaceSelection(env.getId(), Asset.SKILL, skills);
    repository.runtimeConfig(env);
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public EnvironmentDTO get(Long owner, EnvironmentId id) {
    return toDto(requireOwned(owner, id, false));
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public List<EnvironmentDTO> list(Long owner) {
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

  /** Batch equivalent of summaryStatus(id) == READY for already visible IDs. */
  public Set<Long> onlineIds(List<Long> ids) {
    return registry
        .findReadyEnvironmentIds(ids.stream().map(EnvironmentId::of).collect(Collectors.toSet()))
        .stream()
        .map(EnvironmentId::value)
        .collect(Collectors.toUnmodifiableSet());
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
    return new ConnectionSummary(
        status,
        status.status() == EnvironmentStatus.READY && conn.enabledCapabilities() != null
            ? capabilities(conn)
            : List.of());
  }

  private EnvironmentSummaryStatus summaryStatus(EnvironmentConnection conn) {
    Instant now = clock.instant();
    boolean statusValid =
        conn.status() != LiveEnvironmentStatus.OFFLINE && conn.leaseUntil().isAfter(now);
    return new EnvironmentSummaryStatus(
        statusValid
            ? (conn.status() == LiveEnvironmentStatus.READY
                ? EnvironmentStatus.READY
                : EnvironmentStatus.CONNECTING)
            : EnvironmentStatus.OFFLINE,
        statusValid ? conn.leaseUntil() : null);
  }

  /** Display name for an already frozen internal Environment identity. */
  public String requireName(EnvironmentId id) {
    Environment env = repository.getById(id.value());
    if (env == null) {
      throw new IllegalStateException("waiting environment registry entry does not exist: " + id);
    }
    return env.getName();
  }

  public record SkillPackagesChanged(Long environmentId) {}

  /** Called by the synchronous package update listener while the package row is locked. */
  public void refreshSkillPackage(Long owner, Long packageId) {
    for (Long id : repository.refreshSelected(owner, Asset.SKILL, packageId)) {
      events.publishEvent(new SkillPackagesChanged(id));
    }
  }

  @Transactional
  public EnvironmentDTO update(Long owner, EnvironmentId id, EnvironmentUpdateDTO request) {
    if (request == null || request.getExpectedVersion() == null) {
      throw DomainException.validation(RESOURCE, "expectedVersion is required");
    }
    var mcp = repository.lockSelection(owner, Asset.MCP, request.getMcpServerIds());
    var skills = repository.lockSelection(owner, Asset.SKILL, request.getSkillPackageIds());
    long version = request.getExpectedVersion();
    Environment env = lockVersion(owner, id, version);
    env.setNote(validateNote(request.getNote()));
    env.setRelayOnly(request.isRelayOnly());
    env.setConfigJson(
        applyConfigJson(
            request.getDaemonConfig(),
            DaemonConfigCodec.read(env.getConfigJson()),
            request.getVariables()));
    boolean packagesChanged =
        !repository.selectedIds(env.getId(), Asset.SKILL).equals(request.getSkillPackageIds());
    if (!repository.updateById(env, version)) {
      throw new IllegalStateException("Locked environment could not be updated");
    }
    saveSelections(env, mcp, skills);
    shares.assetChanged(owner, env.getId());
    if (packagesChanged) {
      events.publishEvent(new SkillPackagesChanged(env.getId()));
    }
    return get(owner, id);
  }

  public List<EnvironmentEventDTO> listEvents(Long owner, EnvironmentId id) {
    requireOwned(owner, id, false);
    return registry
        .find(id)
        .map(conn -> conn.recentEvents().stream().map(EnvironmentService::toEventDto).toList())
        .orElseGet(List::of);
  }

  @Transactional
  public EnvironmentBindCodeDTO issueBindCode(Long owner, EnvironmentId id, long expectedVersion) {
    lockVersion(owner, id, expectedVersion);
    String code = RegistrationTokens.generate();
    EnvironmentBindCodeDTO result = new EnvironmentBindCodeDTO();
    result.setExpiresAt(repository.saveBindCode(owner, id.value(), RegistrationTokens.hash(code)));
    result.setCode(code);
    return result;
  }

  @Transactional
  public Optional<EnvironmentBindResponseDTO> redeemBindCode(
      String environmentId, String bindCode) {
    Long id;
    try {
      id = DecimalLongs.parsePositive(environmentId, "environmentId");
    } catch (IllegalArgumentException ignored) {
      return Optional.empty();
    }
    if (!RegistrationTokens.isCredential(bindCode)) {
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
              result.setDeploymentId(noiseKeys.deploymentId().toString());
              result.setStudioPublicKey(Base64.getEncoder().encodeToString(noiseKeys.publicKey()));
              return result;
            });
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public void delete(Long owner, EnvironmentId id, long expectedVersion) {
    lockVersion(owner, id, expectedVersion);
    if (summaryStatus(id).status() != EnvironmentStatus.OFFLINE) {
      throw DomainException.conflict(
          "ENVIRONMENT_ONLINE",
          "Environment is currently online; uninstall or disconnect it before deleting");
    }
    repository.replaceSelection(id.value(), Asset.MCP, List.of());
    repository.replaceSelection(id.value(), Asset.SKILL, List.of());
    shares.beforeDelete(owner, id.value());
    if (!repository.deleteOrSoftDelete(owner, id.value(), expectedVersion)) {
      throw new IllegalStateException("Locked environment could not be deleted");
    }
    events.publishEvent(
        new PlatformAccessRevokedEvent.AssetUnavailable(AssetType.ENVIRONMENT, id.value(), owner));
  }

  private Environment requireOwned(Long owner, EnvironmentId id, boolean lock) {
    Environment env = repository.findOwned(owner, id.value(), lock);
    if (env == null) {
      throw DomainException.notFound(RESOURCE);
    }
    return env;
  }

  private Environment lockVersion(Long owner, EnvironmentId id, long version) {
    Environment env = requireOwned(owner, id, true);
    if (env.getVersion() != version) {
      throw DomainException.versionConflict(RESOURCE, version, env.getVersion());
    }
    return env;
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

  public static EnvironmentDefinitionDTO validateDefinition(EnvironmentDefinitionDTO definition) {
    return definitionOf(DaemonConfigCodec.read(applyConfigJson(definition, null, null)));
  }

  public static EnvironmentDefinitionDTO definitionOf(DaemonConfigDTO config) {
    var result = new EnvironmentDefinitionDTO();
    BeanUtils.copyProperties(config, result);
    return result;
  }

  private static String applyConfigJson(
      EnvironmentDefinitionDTO definition,
      DaemonConfigDTO current,
      Map<String, SecretUpdate> variables) {
    if (definition == null) {
      throw DomainException.validation(RESOURCE, "daemonConfig: must be an object");
    }
    if (definition instanceof DaemonConfigDTO projection
        && (projection.getMcpServers() != null
            || !projection.getEnvironmentVariables().isEmpty()
            || !projection.getSkillVariables().isEmpty())) {
      throw DomainException.validation(RESOURCE, "Runtime configuration cannot be submitted");
    }
    var config = new DaemonConfigDTO();
    BeanUtils.copyProperties(definition, config, EnvironmentDefinitionDTO.class);
    try {
      config.setEnvironmentVariables(
          DaemonConfigCodec.patchVariables(
              current == null ? null : current.getEnvironmentVariables(), variables));
      return DaemonConfigCodec.write(config);
    } catch (IllegalArgumentException invalid) {
      throw DomainException.validation(RESOURCE, invalid.getMessage());
    }
  }

  private static EnvironmentConfigurationProblemDTO toProblemDto(
      EnvironmentConfigurationProblem problem) {
    EnvironmentConfigurationProblemDTO dto = new EnvironmentConfigurationProblemDTO();
    dto.setCapability(problem.capability());
    dto.setVersion(problem.version());
    dto.setCode(problem.code());
    dto.setField(problem.field());
    return dto;
  }

  private EnvironmentDTO toDto(Environment env) {
    EnvironmentDTO dto = new EnvironmentDTO();
    dto.setId(env.getId().toString());
    dto.setName(env.getName());
    dto.setNote(env.getNote());
    dto.setRelayOnly(env.isRelayOnly());
    var config = DaemonConfigCodec.read(env.getConfigJson());
    dto.setDaemonConfig(definitionOf(config));
    dto.setVariables(
        config.getEnvironmentVariables().keySet().stream()
            .collect(Collectors.toMap(key -> key, key -> true)));
    dto.setMcpServerIds(repository.selectedIds(env.getId(), Asset.MCP));
    dto.setSkillPackageIds(repository.selectedIds(env.getId(), Asset.SKILL));
    dto.setVersion(env.getVersion());
    dto.setCreatedAt(env.getCreatedAt());
    dto.setUpdatedAt(env.getUpdatedAt());

    EnvironmentId id = EnvironmentId.of(env.getId());
    EnvironmentConnection conn = registry.find(id).orElse(null);
    if (conn == null) {
      dto.setStatus(EnvironmentStatus.OFFLINE);
      dto.setCapabilities(List.of());
      dto.setConfigurationProblems(List.of());
      return dto;
    }
    ConnectionSummary summary = connectionSummary(conn);
    EnvironmentSummaryStatus status = summary.status();
    dto.setStatus(status.status());
    dto.setStatusExpiresAt(status.statusExpiresAt());
    dto.setLastSeenAt(conn.lastSeenAt());
    DaemonReadyMetadata ready = conn.readyMetadata();
    DaemonHostInfo host = ready == null ? null : ready.hostInfo();
    dto.setOperatingSystem(host == null ? null : host.operatingSystem());
    dto.setTimeZone(host == null ? null : host.timeZone());
    dto.setUserName(host == null ? null : host.userName());
    dto.setHomeDirectory(host == null ? null : host.homeDirectory());
    dto.setDaemonVersion(ready == null ? null : ready.daemonVersion());
    dto.setConfigurationProblems(
        status.status() == EnvironmentStatus.READY
            ? conn.configurationProblems().stream().map(EnvironmentService::toProblemDto).toList()
            : List.of());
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
