package fun.fengwk.kkstudio.plugin.minimaxmavis;

import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.common.resource.ResourceRef;
import fun.fengwk.kkstudio.common.result.JsonResultContent;
import fun.fengwk.kkstudio.common.result.ResourceResultContent;
import fun.fengwk.kkstudio.common.result.ResultContent;
import fun.fengwk.kkstudio.common.schema.InputNormalizer;
import fun.fengwk.kkstudio.common.schema.InputValidator;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialAccess;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialSnapshot;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialUnavailableException;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialUnavailableReason;
import fun.fengwk.kkstudio.platform.plugin.PluginResourceUnavailableException;
import fun.fengwk.kkstudio.platform.plugin.PluginTool;
import fun.fengwk.kkstudio.platform.plugin.support.PluginHttpSupport;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Semaphore;

/**
 * 单个 MiniMax Mavis 能力对应的 PluginTool。
 *
 * <p>名称、描述与 schema 在启动期从静态资源冻结，启动不访问 Mavis；每次调用在目录查询与能力请求各自发起前解析凭据，对齐 capability catalog 并发起一次 JSON
 * 请求。所有失败都收敛为确定性错误结果：
 *
 * <ul>
 *   <li>凭据不可用 → {@code MAVIS_CREDENTIAL_<REASON>}（不发送本次未获授权的请求）；
 *   <li>catalog 缺少该 endpoint → {@code MAVIS_CAPABILITY_UNAVAILABLE}（不发送能力请求，也不动态改动 PluginTool 集合）；
 *   <li>需要资源/媒体但没有绑定资源网关 → {@code MAVIS_RESOURCE_UNAVAILABLE}（非幂等生成在发送前失败，不消费额度）；
 *   <li>传输或业务失败 → 去敏后的有界错误文本，断连与超时一律报告为 uncertain failure，绝不重放。
 * </ul>
 *
 * <p>成功结果只保存稳定内容：不承载媒体输出的能力返回有界网关 JSON，包括图片搜索与以图搜图；带媒体输出的能力把响应约定字段中的第三方临时地址暂存为 Blob
 * 上传引用后再返回，批量工具将失败项追加在资源之后。
 */
@Slf4j
public final class MiniMaxMavisTool implements PluginTool {

  /** 无凭据行。 */
  private static final String CODE_NOT_CONNECTED = "MAVIS_CREDENTIAL_NOT_CONNECTED";

  /** 刷新在途，稍后可重试。 */
  private static final String CODE_AUTH_REFRESHING = "MAVIS_CREDENTIAL_AUTH_REFRESHING";

  /** 需要重新登录。 */
  private static final String CODE_REAUTH_REQUIRED = "MAVIS_CREDENTIAL_REAUTH_REQUIRED";

  /** 刷新结果未知，不使用该凭据。 */
  private static final String CODE_REFRESH_UNCERTAIN = "MAVIS_CREDENTIAL_REFRESH_UNCERTAIN";

  /** 凭据本地时限已过。 */
  private static final String CODE_EXPIRED = "MAVIS_CREDENTIAL_EXPIRED";

  /** Provider 目录不提供该能力。 */
  private static final String CODE_CAPABILITY_UNAVAILABLE = "MAVIS_CAPABILITY_UNAVAILABLE";

  /** 本部署没有绑定 Plugin 资源网关，或资源/媒体无法在契约内取得。 */
  private static final String CODE_RESOURCE_UNAVAILABLE = "MAVIS_RESOURCE_UNAVAILABLE";

  /** 调用本身失败（HTTP、网络、协议或业务错误）；断连与超时属于不确定失败。 */
  private static final String CODE_CALL_FAILED = "MAVIS_CALL_FAILED";

  /** 响应过大，无法作为结果投影。 */
  private static final String CODE_RESPONSE_TOO_LARGE = "MAVIS_RESPONSE_TOO_LARGE";

  /** 结果是 JSON 内容时的 UTF-8 字节上限；超出即确定性失败，不做静默截断。 */
  private static final int MAX_JSON_RESULT_BYTES = 512 * 1024;

  private final MavisCapability capability;
  private final Definition definition;
  private final PluginCredentialAccess credentialAccess;
  private final MavisClient client;
  private final MiniMaxMavisCapabilityCache capabilityCache;
  private final MiniMaxMavisResourceAccess resourceAccess;
  private final Semaphore callPermits;

  public MiniMaxMavisTool(
      MavisCapability capability,
      MavisToolDefinition definition,
      PluginCredentialAccess credentialAccess,
      MavisClient client,
      MiniMaxMavisCapabilityCache capabilityCache,
      MiniMaxMavisResourceAccess resourceAccess,
      Semaphore callPermits) {
    this.capability = Objects.requireNonNull(capability, "capability");
    Objects.requireNonNull(definition, "definition");
    this.definition =
        new Definition(definition.name(), definition.description(), definition.inputSchema());
    this.credentialAccess = Objects.requireNonNull(credentialAccess, "credentialAccess");
    this.client = Objects.requireNonNull(client, "client");
    this.capabilityCache = Objects.requireNonNull(capabilityCache, "capabilityCache");
    this.resourceAccess = Objects.requireNonNull(resourceAccess, "resourceAccess");
    this.callPermits = Objects.requireNonNull(callPermits, "callPermits");
  }

  @Override
  public Definition definition() {
    return definition;
  }

  /**
   * 在调用线程上阻塞执行一次 Mavis 请求；本地资源只存在于调用栈内，线程返回即静止。线程被中断（取消）时抛出 {@link
   * InterruptedException}，调用线程不等待上游响应。
   */
  @Override
  public Result execute(Request request) throws InterruptedException {
    Objects.requireNonNull(request, "request");
    String operationId = request.operationId();

    JsonNode arguments;
    try {
      String normalized =
          InputNormalizer.normalize(request.argumentsJson(), definition.inputSchema());
      InputValidator.validate(normalized, definition.inputSchema());
      arguments = JsonValues.readTree(normalized);
      // 带媒体输出的生成能力在发送前就要求资源网关存在：发出后可能消费额度，因此宁可确定性失败也不在拿到结果后才失败。
      if (capability.outputMediaFamily() != null
          && capability != MavisCapability.QUERY_VIDEO
          && !resourceAccess.gatewayBound()) {
        return errorResult(
            CODE_RESOURCE_UNAVAILABLE, "this deployment cannot stage MiniMax Mavis media output");
      }
      // 资源鉴权身份只来自本次 invocation context：没有它就绝不发送引用会话资源的请求。
      arguments = resourceAccess.resolveInputs(request.sessionId(), arguments);
    } catch (PluginResourceUnavailableException error) {
      return errorResult(CODE_RESOURCE_UNAVAILABLE, error.getMessage());
    } catch (IllegalArgumentException error) {
      return errorResult(CODE_CALL_FAILED, "invalid tool arguments");
    }

    if (!callPermits.tryAcquire()) {
      // 并发上限已满时既没有发出请求也没有产生副作用，因此是确定性的、可安全重试的失败。
      return errorResult(CODE_CALL_FAILED, "MiniMax Mavis call could not be scheduled");
    }
    try {
      return invoke(arguments, operationId);
    } catch (PluginCredentialUnavailableException error) {
      interruptIfRequested();
      return errorResult(codeFor(error.reason()), credentialDetail(error.reason()));
    } catch (PluginResourceUnavailableException error) {
      interruptIfRequested();
      return errorResult(CODE_RESOURCE_UNAVAILABLE, error.getMessage());
    } catch (MavisException error) {
      interruptIfRequested();
      return errorResult(CODE_CALL_FAILED, error.getMessage());
    } catch (RuntimeException error) {
      interruptIfRequested();
      log.debug("MiniMax Mavis tool call failed unexpectedly", error);
      return errorResult(CODE_CALL_FAILED, "MiniMax Mavis call failed");
    } finally {
      callPermits.release();
    }
  }

  /** 传输层把线程中断恢复为中断标志并以失败异常结束；把它还原为取消。 */
  private static void interruptIfRequested() throws InterruptedException {
    if (Thread.interrupted()) {
      throw new InterruptedException();
    }
  }

  private Result invoke(JsonNode arguments, String operationId) {
    // 等待缓存锁期间凭据可能被撤销；取得同一锁后才解析，避免目录请求沿用等待前的许可。
    MavisCapabilityCatalog catalog;
    capabilityCache.lock.lock();
    try {
      PluginCredentialSnapshot catalogSnapshot = credentialAccess.resolve();
      try {
        catalog = capabilityCache.catalog(toCredential(catalogSnapshot));
      } catch (MavisAuthException rejected) {
        rejectUsed(catalogSnapshot);
        throw rejected;
      }
    } finally {
      capabilityCache.lock.unlock();
    }
    if (!catalog.supports(capability)) {
      return errorResult(
          CODE_CAPABILITY_UNAVAILABLE,
          "the MiniMax Mavis gateway no longer offers " + capability.endpoint());
    }

    // POST 前重新解析：即使上面命中缓存没有出网，也必须用当前权威快照获得本次请求的许可。
    PluginCredentialSnapshot postSnapshot = credentialAccess.resolve();
    JsonNode payload;
    try {
      payload = client.invoke(toCredential(postSnapshot), capability, arguments);
    } catch (MavisAuthException rejected) {
      rejectUsed(postSnapshot);
      throw rejected;
    }
    if (capability.outputMediaFamily() != null) {
      // 媒体暂存的每次 GET/PUT 都重新检查同一认证作用域。
      MiniMaxMavisResourceAccess.StagedOutputs stagedOutputs =
          resourceAccess.stageOutputs(payload, capability, operationId, credentialAccess::resolve);
      if (!stagedOutputs.resources().isEmpty()) {
        return stagedResult(stagedOutputs);
      }
    }
    return jsonResult(payload);
  }

  /**
   * 确定性认证拒绝只作废本次已用凭据。
   *
   * <p>作废失败（并发重新登录已经换了 token）不影响本次调用的错误结果，且不得把秘密写进日志。
   */
  private void rejectUsed(PluginCredentialSnapshot snapshot) {
    PluginHttpSupport.rejectUsed(credentialAccess, snapshot, MavisAuthException.REJECTED_MESSAGE);
  }

  private MavisCredential toCredential(PluginCredentialSnapshot snapshot) {
    MiniMaxMavisCredentialPayload payload =
        MiniMaxMavisCredentialPayload.parse(snapshot.payloadJson());
    return new MavisCredential(
        payload.accessToken(),
        MavisRegion.parse(snapshot.region()),
        snapshot.expiresAt(),
        payload.clientUuid());
  }

  private static Result stagedResult(MiniMaxMavisResourceAccess.StagedOutputs staged) {
    List<ResourceRef> resources = staged.resources();
    List<ResultContent> contents =
        new ArrayList<>(resources.size() + (staged.failedItems() == null ? 0 : 1));
    for (ResourceRef ref : resources) {
      contents.add(new ResourceResultContent(ref));
    }
    if (staged.failedItems() != null) {
      ObjectNode failure = JsonNodeFactory.instance.objectNode();
      failure.set("failed_items", staged.failedItems());
      contents.add(new JsonResultContent(failure.toString()));
    }
    return new Result(contents, false, "{\"mediaCount\":" + resources.size() + "}");
  }

  private static Result jsonResult(JsonNode payload) {
    String json = payload.toString();
    if (json.getBytes(StandardCharsets.UTF_8).length > MAX_JSON_RESULT_BYTES) {
      return errorResult(
          CODE_RESPONSE_TOO_LARGE, "MiniMax Mavis response exceeds the tool result budget");
    }
    return new Result(List.of(new JsonResultContent(json)), false, "{}");
  }

  private static Result errorResult(String code, String detail) {
    String message = detail == null || detail.isBlank() ? code : code + ": " + detail;
    return Result.failure(message);
  }

  private static String codeFor(PluginCredentialUnavailableReason reason) {
    return switch (reason) {
      case NOT_CONNECTED -> CODE_NOT_CONNECTED;
      case AUTH_REFRESHING -> CODE_AUTH_REFRESHING;
      case REAUTH_REQUIRED -> CODE_REAUTH_REQUIRED;
      case REFRESH_UNCERTAIN -> CODE_REFRESH_UNCERTAIN;
      case EXPIRED -> CODE_EXPIRED;
    };
  }

  private static String credentialDetail(PluginCredentialUnavailableReason reason) {
    return switch (reason) {
      case NOT_CONNECTED -> "the MiniMax Mavis plugin is not connected";
      case AUTH_REFRESHING -> "MiniMax Mavis credentials are being refreshed; retry shortly";
      case REAUTH_REQUIRED -> "MiniMax Mavis credentials were rejected; sign in again";
      case REFRESH_UNCERTAIN -> "MiniMax Mavis credential refresh outcome is unknown; sign in again";
      case EXPIRED -> "MiniMax Mavis credentials expired; sign in again";
    };
  }
}
