package fun.fengwk.kkstudio.platform.environment.http;

import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.daemon.DaemonOperatingSystem;
import fun.fengwk.kkstudio.platform.environment.EnvironmentInstallScripts;
import fun.fengwk.kkstudio.platform.environment.EnvironmentService;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentBindCodeDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentBindCodeRequestDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentBindResponseDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentCreateDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentEventDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentUpdateDTO;
import fun.fengwk.kkstudio.platform.settings.StudioNoiseKeys;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/** Owner-scoped Environment management and one-time Daemon binding HTTP API. */
@RestController
@Slf4j
public class EnvironmentController {

  private static final String NO_STORE = "no-store";
  private static final String RESOURCE = "environment";
  private static final MediaType PLAIN_TEXT =
      new MediaType(MediaType.TEXT_PLAIN, StandardCharsets.UTF_8);
  private static final String BIND_INVALID = "BIND_CODE_INVALID";
  private static final int MAX_BIND_BODY_BYTES = 4096;

  private final EnvironmentService environmentService;
  private final JsonMapper jsonMapper;
  private final String daemonReleaseVersion;
  private final StudioNoiseKeys identity;

  public EnvironmentController(
      EnvironmentService environmentService,
      JsonMapper jsonMapper,
      @Qualifier("daemonReleaseVersion") String daemonReleaseVersion,
      StudioNoiseKeys identity) {
    this.environmentService = environmentService;
    this.jsonMapper =
        jsonMapper
            .rebuild()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();
    this.daemonReleaseVersion = daemonReleaseVersion;
    this.identity = identity;
  }

  @GetMapping("/api/platform/environments")
  public List<EnvironmentDTO> listEnvironments(StudioPrincipal principal) {
    return environmentService.list(principal.userId());
  }

  private static EnvironmentId parseEnvironmentId(String value) {
    try {
      return EnvironmentId.parse(value);
    } catch (IllegalArgumentException invalid) {
      throw DomainException.validation("environmentId", "A positive decimal ID is required");
    }
  }

  @GetMapping("/api/platform/environments/{environmentId}")
  public EnvironmentDTO getEnvironment(
      @PathVariable String environmentId, StudioPrincipal principal) {
    return environmentService.get(principal.userId(), parseEnvironmentId(environmentId));
  }

  @PostMapping("/api/platform/environments")
  public ResponseEntity<EnvironmentDTO> createEnvironment(
      @RequestBody EnvironmentCreateDTO request, StudioPrincipal principal) {
    return noStore(HttpStatus.CREATED, environmentService.create(principal.userId(), request));
  }

  @PutMapping("/api/platform/environments/{environmentId}")
  public EnvironmentDTO updateEnvironment(
      @PathVariable String environmentId,
      @RequestBody EnvironmentUpdateDTO request,
      StudioPrincipal principal) {
    return environmentService.update(
        principal.userId(), parseEnvironmentId(environmentId), request);
  }

  @GetMapping("/api/platform/environments/{environmentId}/events")
  public List<EnvironmentEventDTO> listEnvironmentEvents(
      @PathVariable String environmentId, StudioPrincipal principal) {
    return environmentService.listEvents(principal.userId(), parseEnvironmentId(environmentId));
  }

  @PostMapping("/api/platform/environments/{environmentId}/bind-codes")
  public ResponseEntity<EnvironmentBindCodeDTO> issueBindCode(
      @PathVariable String environmentId,
      @RequestBody EnvironmentBindCodeRequestDTO request,
      StudioPrincipal principal) {
    return noStore(
        HttpStatus.OK,
        environmentService.issueBindCode(
            principal.userId(),
            parseEnvironmentId(environmentId),
            requireExpectedVersion(request.getExpectedVersion())));
  }

  @GetMapping(
      value = "/api/platform/environments/{environmentId}/install-script",
      produces = MediaType.TEXT_PLAIN_VALUE)
  public ResponseEntity<String> installationScript(
      @PathVariable String environmentId,
      @RequestParam("os") DaemonOperatingSystem operatingSystem,
      HttpServletRequest request) {
    // The shell has no browser session. The template uses deployment identity but reads no card.
    String origin = URI.create(request.getRequestURL().toString()).resolve("/").toString();
    return script(
        EnvironmentInstallScripts.install(
            identity.deploymentId(),
            parseEnvironmentId(environmentId),
            origin,
            operatingSystem,
            daemonReleaseVersion));
  }

  @GetMapping(
      value = "/api/platform/environments/{environmentId}/uninstall-script",
      produces = MediaType.TEXT_PLAIN_VALUE)
  public ResponseEntity<String> uninstallationScript(
      @PathVariable String environmentId,
      @RequestParam("os") DaemonOperatingSystem operatingSystem,
      @RequestParam(name = "deleteCardData", defaultValue = "false") boolean deleteCardData) {
    return script(
        EnvironmentInstallScripts.uninstall(
            identity.deploymentId(),
            parseEnvironmentId(environmentId),
            operatingSystem,
            daemonReleaseVersion,
            deleteCardData));
  }

  @DeleteMapping("/api/platform/environments/{environmentId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void deleteEnvironment(
      @PathVariable String environmentId,
      @RequestParam long expectedVersion,
      StudioPrincipal principal) {
    environmentService.delete(
        principal.userId(), parseEnvironmentId(environmentId), expectedVersion);
  }

  /**
   * This public CLI endpoint deliberately ignores browser sessions and normalizes every bad input.
   */
  @PostMapping("/api/daemon/bind")
  public ResponseEntity<EnvironmentBindResponseDTO> redeemBindCode(HttpServletRequest request) {
    String environmentId;
    String bindCode;
    try {
      byte[] bytes = request.getInputStream().readNBytes(MAX_BIND_BODY_BYTES + 1);
      if (bytes.length > MAX_BIND_BODY_BYTES) {
        throw new InvalidBind();
      }
      JsonNode body = jsonMapper.readTree(bytes);
      if (body == null
          || !body.isObject()
          || body.size() != 2
          || !body.has("environmentId")
          || !body.get("environmentId").isString()
          || !body.has("bindCode")
          || !body.get("bindCode").isString()) {
        throw new InvalidBind();
      }
      environmentId = body.get("environmentId").stringValue();
      bindCode = body.get("bindCode").stringValue();
    } catch (JacksonException | IOException error) {
      throw new InvalidBind();
    }
    EnvironmentBindResponseDTO bound;
    try {
      bound = environmentService.redeemBindCode(environmentId, bindCode).orElse(null);
    } catch (RuntimeException error) {
      // Do not include request/SQL data in logs even for operational failures.
      log.warn("Daemon binding transaction failed: {}", error.getClass().getSimpleName());
      throw new InvalidBind();
    }
    if (bound == null) {
      throw new InvalidBind();
    }
    return noStore(HttpStatus.OK, bound);
  }

  private static ResponseEntity<String> script(String body) {
    return ResponseEntity.ok()
        .contentType(PLAIN_TEXT)
        .header(HttpHeaders.CACHE_CONTROL, NO_STORE)
        .header("X-Content-Type-Options", "nosniff")
        .body(body);
  }

  private static long requireExpectedVersion(Long expectedVersion) {
    if (expectedVersion == null) {
      throw DomainException.validation(RESOURCE, "expectedVersion is required");
    }
    return expectedVersion;
  }

  private static <T> ResponseEntity<T> noStore(HttpStatus status, T body) {
    return ResponseEntity.status(status).header(HttpHeaders.CACHE_CONTROL, NO_STORE).body(body);
  }

  @ExceptionHandler(InvalidBind.class)
  public ResponseEntity<Map<String, String>> invalidBind() {
    return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
        .contentType(MediaType.APPLICATION_JSON)
        .header(HttpHeaders.CACHE_CONTROL, NO_STORE)
        .body(Map.of("code", BIND_INVALID));
  }

  private static final class InvalidBind extends RuntimeException {}
}
