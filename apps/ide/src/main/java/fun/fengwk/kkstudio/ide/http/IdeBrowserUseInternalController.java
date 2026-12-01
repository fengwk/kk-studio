package fun.fengwk.kkstudio.ide.http;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.id.Uuids;
import fun.fengwk.kkstudio.ide.browser.ConnectionIdentity;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUse;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUseIntentQuery;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUseIntentReply;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUsePaths;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUseRegistry;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUseSnapshot;
import fun.fengwk.kkstudio.ide.browser.IdeOpenAdmission;
import fun.fengwk.kkstudio.platform.cluster.ClusterInternalAuthentication;
import fun.fengwk.kkstudio.platform.cluster.ClusterInternalRequests;

import java.io.IOException;
import java.io.InputStream;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * 事件节点本地浏览器 IDE 使用登记的内部 REST 入口。
 *
 * <p>先认证，再读取查询参数或请求体。开窗许可只裁决本节点登记，不发送 Daemon 命令；旧精确意图查询与绑定证明查询仍为只读。
 */
@RestController
@RequestMapping(IdeBrowserUsePaths.INTERNAL_PATH)
public class IdeBrowserUseInternalController {

  private static final Set<String> ACTIVE_PROOF_PARAMETERS =
      Set.of("eventNodeId", "connectionId", "browserSessionId");

  private final ClusterInternalAuthentication authentication;
  private final IdeBrowserUseRegistry registry;
  private final ObjectMapper strictMapper =
      JsonMapper.builder()
          .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
          .build();

  public IdeBrowserUseInternalController(
      ClusterInternalAuthentication authentication, IdeBrowserUseRegistry registry) {
    this.authentication = Objects.requireNonNull(authentication, "authentication");
    this.registry = Objects.requireNonNull(registry, "registry");
  }

  @PostMapping
  public IdeBrowserUseIntentReply findExactIntent(HttpServletRequest request) {
    authenticate(request);
    if (request.getQueryString() != null) {
      throw DomainException.validation("browserUse", "browser-use query is invalid");
    }
    IdeBrowserUseIntentQuery query = readBody(request, IdeBrowserUseIntentQuery.class);
    try {
      UUID userId = query.user();
      boolean matched =
          registry
                  .findExactIntent(
                      query.identity(),
                      query.browserSession(),
                      query.environment(),
                      query.view(),
                      query.claim())
                  .isPresent()
              && registry.userId(query.identity()).filter(userId::equals).isPresent();
      return new IdeBrowserUseIntentReply(matched);
    } catch (RuntimeException error) {
      throw DomainException.validation("browserUse", "browser-use query is invalid");
    }
  }

  @PostMapping(IdeBrowserUsePaths.OPEN_ADMISSION_SEGMENT)
  public IdeOpenAdmission.Result claimOpenIntent(HttpServletRequest request) {
    authenticate(request);
    if (request.getQueryString() != null) {
      throw DomainException.validation("browserUse", "browser-use query is invalid");
    }
    byte[] payload = readBoundedBody(request, IdeBrowserUsePaths.MAX_OPEN_ADMISSION_BODY_BYTES);
    IdeOpenAdmission.Request admission;
    try {
      admission =
          IdeOpenAdmission.Request.fromJson(strictMapper.readValue(payload, JsonNode.class));
    } catch (JacksonException | IllegalArgumentException | DomainException error) {
      throw DomainException.validation("browserUse", "browser-use request body is invalid");
    }
    return registry.claimOpenIntent(admission);
  }

  @GetMapping
  public ResponseEntity<IdeBrowserUseSnapshot> activeBoundProofs(HttpServletRequest request) {
    authenticate(request);
    ConnectionIdentity identity;
    UUID browserSessionId;
    try {
      Map<String, String[]> parameters = request.getParameterMap();
      if (!parameters.keySet().equals(ACTIVE_PROOF_PARAMETERS)) {
        throw new IllegalArgumentException("browser-use query parameters are invalid");
      }
      identity =
          ConnectionIdentity.parse(
              requireSingleParameter(parameters, "eventNodeId"),
              requireSingleParameter(parameters, "connectionId"));
      browserSessionId =
          Uuids.parseCanonical(
              requireSingleParameter(parameters, "browserSessionId"), "browserSessionId");
    } catch (RuntimeException error) {
      throw DomainException.validation("browserUse", "browser-use query is invalid");
    }
    Optional<IdeBrowserUse> proofs = registry.activeBoundProofs(identity, browserSessionId);
    UUID userId =
        registry.userId(identity).orElseThrow(() -> DomainException.notFound("browserUse"));
    return ResponseEntity.ok(
        IdeBrowserUseSnapshot.from(
            identity, userId, proofs.orElseThrow(() -> DomainException.notFound("browserUse"))));
  }

  private void authenticate(HttpServletRequest request) {
    authentication.verify(
        request.getMethod(),
        ClusterInternalRequests.canonicalPath(request),
        ClusterInternalRequests.authHeaders(request));
  }

  /** 只接受每个固定参数恰好一次；重复或缺失都按非法请求拒绝。 */
  private static String requireSingleParameter(Map<String, String[]> parameters, String name) {
    String[] values = parameters.get(name);
    if (values == null || values.length != 1) {
      throw new IllegalArgumentException(name + " must be present exactly once");
    }
    return values[0];
  }

  private <T> T readBody(HttpServletRequest request, Class<T> type) {
    byte[] payload = readBoundedBody(request, IdeBrowserUsePaths.MAX_BODY_BYTES);
    try {
      return strictMapper.readValue(payload, type);
    } catch (JacksonException error) {
      throw DomainException.validation("browserUse", "browser-use request body is invalid");
    }
  }

  private static byte[] readBoundedBody(HttpServletRequest request, int maxBytes) {
    try (InputStream stream = request.getInputStream()) {
      byte[] data = stream.readNBytes(maxBytes + 1);
      if (data.length > maxBytes) {
        throw new ResponseStatusException(
            HttpStatus.PAYLOAD_TOO_LARGE, "browser-use request body is too large");
      }
      return data;
    } catch (IOException error) {
      throw DomainException.validation("browserUse", "browser-use request body is unreadable");
    }
  }
}
