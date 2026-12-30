package fun.fengwk.kkstudio.plugin.minimaxmavis;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.resource.ResourceRef;
import fun.fengwk.kkstudio.platform.plugin.PluginResourceGateway;
import fun.fengwk.kkstudio.platform.plugin.PluginResourceUnavailableException;
import fun.fengwk.kkstudio.platform.plugin.resource.PluginMediaFamily;
import fun.fengwk.kkstudio.platform.plugin.resource.SessionResourceUri;

import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 媒体输入解析与生成结果暂存。
 *
 * <p>模型参数的资源约定是「公开 HTTP(S) URL 或当前 Session 有权访问的 {@code resource://files/<uuid>}」。公开 URL 原样交给
 * Provider；资源 URI 必须经 {@link PluginResourceGateway} 解析成受控短期 HTTPS 地址，因此 Plugin 自己从不读取 Resource
 * 字节，也不会把 Session 凭据或本地路径交给第三方。
 *
 * <p>带媒体输出的能力只从响应约定字段读取第三方临时地址：{@code synthesize_speech} 取顶层 {@code output_url}； {@code
 * batch_text_to_audio}、{@code image_synthesize}、{@code batch_text_to_music} 取 {@code
 * success_items[].output_url}； {@code query_video_generation} 仅在 {@code status} 为 {@code succeeded}
 * 时取 {@code video_url}。这些地址逐个流式暂存为全局 Blob 上传引用（{@code blob-upload:<uploadId>}），历史里只留下稳定
 * Resource，绝不保留临时 CDN URL。
 *
 * <p>批量能力成功转存且 {@code failed_items} 非空时，失败项原样随结果返回；成功项超过 10 个、媒体字段缺失或不是可用的绝对 HTTPS
 * 地址都是协议错误，绝不静默忽略。没有成功项时返回网关原始 JSON。
 */
public final class MiniMaxMavisResourceAccess {

  private static final String SESSION_RESOURCE_SCHEME = "resource:";

  /** 单次调用最多暂存的媒体数量；超出的响应视为对协议契约的违背。 */
  private static final int MAX_STAGED_MEDIA = 10;

  private static final int MAX_JSON_RESULT_BYTES = 512 * 1024;

  private static final String HTTPS_SCHEME = "https";

  private final PluginResourceGateway gateway;

  public MiniMaxMavisResourceAccess(PluginResourceGateway gateway) {
    this.gateway = gateway;
  }

  /** 一次响应暂存后的媒体资源引用与批量失败项。 */
  public record StagedOutputs(List<ResourceRef> resources, JsonNode failedItems) {

    public StagedOutputs {
      resources = List.copyOf(resources);
    }

    static StagedOutputs none() {
      return new StagedOutputs(List.of(), null);
    }
  }

  /**
   * 仅解析能力协议声明的资源参数为受控短期 URL；包括提示词在内的其他参数原样保留。
   *
   * @param sessionId 本次调用所属会话 id（来自 Tool invocation context）；它是资源鉴权的唯一身份来源，因此缺失时资源 URI
   *     必须确定性失败而不是退化为未鉴权访问
   * @throws PluginResourceUnavailableException 拿不到调用上下文，或资源无法在契约内解析
   */
  public JsonNode resolveInputs(MavisCapability capability, Long sessionId, JsonNode arguments) {
    if (!(arguments instanceof ObjectNode object)) {
      return arguments;
    }
    ObjectNode resolved = object.deepCopy();
    switch (capability) {
      case REVERSE_IMAGE -> resolveUrlField(sessionId, resolved, "image_url");
      case EXTRACT_WEB -> resolveItemUrls(sessionId, resolved.get("tasks"));
      case UNDERSTAND_IMAGE -> resolveItemUrls(sessionId, resolved.get("image_info"));
      case UNDERSTAND_AUDIO -> resolveItemUrls(sessionId, resolved.get("audio_info"));
      case UNDERSTAND_VIDEO -> resolveItemUrls(sessionId, resolved.get("video_info"));
      case ASR -> resolveUrlField(sessionId, resolved.get("audio_info"), "url");
      case GENERATE_IMAGE -> {
        if (resolved.get("requests") instanceof ArrayNode requests) {
          for (JsonNode request : requests) {
            if (request.get("input_urls") instanceof ArrayNode urls) {
              for (int index = 0; index < urls.size(); index++) {
                JsonNode url = urls.get(index);
                if (isResource(url)) {
                  urls.set(index, resolveSessionResource(sessionId, url.textValue()));
                }
              }
            }
          }
        }
      }
      case SUBMIT_VIDEO -> {
        resolveUrlField(sessionId, resolved.get("input_image"), "url");
        resolveUrlField(sessionId, resolved.get("last_frame_image"), "url");
        resolveItemUrls(sessionId, resolved.get("reference_images"));
        resolveItemUrls(sessionId, resolved.get("reference_videos"));
        resolveItemUrls(sessionId, resolved.get("reference_audios"));
      }
      default -> {
        return arguments;
      }
    }
    return resolved;
  }

  /**
   * 把响应约定媒体字段中的第三方媒体逐个暂存为 Blob 上传引用。
   *
   * <p>{@code beforeRequest} 是宿主为本次调用给出的权威授权检查，必须原样交给每一项暂存；暂存实现会在每次真正出网（下载 GET 与预签名上传 PUT）
   * 之前紧前执行它，因此冻结的调用 scope 不会丢失。
   *
   * @return 稳定 Resource 引用列表与批量失败项；响应没有成功媒体项时返回空资源列表
   * @throws MavisProtocolException 成功项超过上限、媒体字段缺失或不是可用的绝对 HTTPS 地址
   */
  public StagedOutputs stageOutputs(
      JsonNode payload, MavisCapability capability, String toolCallId, Runnable beforeRequest) {
    PluginMediaFamily family = capability.outputMediaFamily();
    if (family == null) {
      return StagedOutputs.none();
    }
    List<URI> mediaUris = mediaUris(payload, capability);
    if (mediaUris.isEmpty()) {
      return StagedOutputs.none();
    }
    JsonNode failedItems = failedItems(payload, capability);
    if (failedItems != null) {
      // 首次暂存前按实际交付的 JSON 投影检查预算。
      checkedJson(failureProjection(failedItems));
    }
    List<ResourceRef> staged = new ArrayList<>(mediaUris.size());
    for (int index = 0; index < mediaUris.size(); index++) {
      staged.add(
          gateway.stageRemoteMedia(
              mediaUris.get(index),
              family,
              toolCallId + "-" + capability.id() + "-" + (index + 1),
              beforeRequest));
    }
    return new StagedOutputs(staged, failedItems);
  }

  static ObjectNode failureProjection(JsonNode failedItems) {
    ObjectNode failure = JsonNodeFactory.instance.objectNode();
    failure.set("failed_items", failedItems);
    return failure;
  }

  static String checkedJson(JsonNode payload) {
    String json = payload.toString();
    if (json.getBytes(StandardCharsets.UTF_8).length > MAX_JSON_RESULT_BYTES) {
      throw new ResponseTooLargeException();
    }
    return json;
  }

  static final class ResponseTooLargeException extends MavisProtocolException {
    ResponseTooLargeException() {
      super("MiniMax Mavis response exceeds the tool result budget");
    }
  }

  private static List<URI> mediaUris(JsonNode payload, MavisCapability capability) {
    return switch (capability) {
      case TTS -> List.of(requireHttpsUri(payload.get("output_url"), "output_url"));
      case TTS_BATCH, GENERATE_IMAGE, GENERATE_MUSIC -> successItemUris(payload);
      case QUERY_VIDEO -> queryVideoUris(payload);
      default -> List.of();
    };
  }

  private static List<URI> successItemUris(JsonNode payload) {
    JsonNode items = payload.get("success_items");
    if (items == null) {
      return List.of();
    }
    if (!items.isArray()) {
      throw new MavisProtocolException(
          "MiniMax Mavis response field success_items must be an array");
    }
    if (items.size() > MAX_STAGED_MEDIA) {
      throw new MavisProtocolException(
          "MiniMax Mavis response field success_items must not exceed "
              + MAX_STAGED_MEDIA
              + " items");
    }
    List<URI> uris = new ArrayList<>(items.size());
    for (JsonNode item : items) {
      if (!item.isObject()) {
        throw new MavisProtocolException(
            "MiniMax Mavis response success_items entries must be objects");
      }
      uris.add(requireHttpsUri(item.get("output_url"), "success_items.output_url"));
    }
    return uris;
  }

  private static List<URI> queryVideoUris(JsonNode payload) {
    JsonNode status = payload.get("status");
    if (status == null || !status.isTextual() || !"succeeded".equals(status.textValue())) {
      return List.of();
    }
    return List.of(requireHttpsUri(payload.get("video_url"), "video_url"));
  }

  private static JsonNode failedItems(JsonNode payload, MavisCapability capability) {
    return switch (capability) {
      case TTS_BATCH, GENERATE_IMAGE, GENERATE_MUSIC -> requireFailedItems(payload);
      default -> null;
    };
  }

  private static JsonNode requireFailedItems(JsonNode payload) {
    JsonNode failed = payload.get("failed_items");
    if (failed == null) {
      return null;
    }
    if (!failed.isArray()) {
      throw new MavisProtocolException(
          "MiniMax Mavis response field failed_items must be an array");
    }
    return failed.size() == 0 ? null : failed;
  }

  private static URI requireHttpsUri(JsonNode node, String field) {
    if (node == null || !node.isTextual() || !isAbsoluteHttpsUrl(node.textValue())) {
      throw new MavisProtocolException(
          "MiniMax Mavis response field " + field + " is not an absolute https url");
    }
    return URI.create(node.textValue());
  }

  private static boolean isAbsoluteHttpsUrl(String value) {
    if (value == null || value.isBlank() || !value.startsWith(HTTPS_SCHEME)) {
      return false;
    }
    try {
      URI uri = new URI(value);
      return uri.isAbsolute()
          && HTTPS_SCHEME.equalsIgnoreCase(uri.getScheme())
          && uri.getHost() != null;
    } catch (URISyntaxException error) {
      return false;
    }
  }

  private void resolveItemUrls(Long sessionId, JsonNode items) {
    if (items instanceof ArrayNode array) {
      for (JsonNode item : array) {
        resolveUrlField(sessionId, item, "url");
      }
    }
  }

  private void resolveUrlField(Long sessionId, JsonNode parent, String field) {
    if (parent instanceof ObjectNode object && isResource(object.get(field))) {
      object.put(field, resolveSessionResource(sessionId, object.get(field).textValue()));
    }
  }

  private static boolean isResource(JsonNode node) {
    return node != null
        && node.isTextual()
        && (node.textValue().startsWith(SESSION_RESOURCE_SCHEME)
            || node.textValue().startsWith("blob-upload:"));
  }

  private String resolveSessionResource(Long sessionId, String resourceUri) {
    if (sessionId == null) {
      throw new PluginResourceUnavailableException(
          "session resource access requires an invocation session id");
    }
    if (ResourceRef.blobUploadId(resourceUri) == null
        && SessionResourceUri.parse(resourceUri).isEmpty()) {
      throw new PluginResourceUnavailableException(
          "unsupported session resource reference: " + SessionResourceUri.PREFIX + "<fileToken>");
    }
    URI resolved = gateway.resolveSessionResource(sessionId, resourceUri);
    requireUsableDownloadUri(resolved);
    return resolved.toASCIIString();
  }

  /** 校验网关交回的地址确实是受控的 HTTPS 下载地址：无 userinfo、无 fragment、host 非空。 */
  private static void requireUsableDownloadUri(URI resolved) {
    if (resolved == null
        || !resolved.isAbsolute()
        || !HTTPS_SCHEME.equalsIgnoreCase(resolved.getScheme())
        || resolved.getHost() == null
        || resolved.getUserInfo() != null
        || resolved.getFragment() != null) {
      throw new PluginResourceUnavailableException(
          "the plugin resource gateway did not return a usable https download url");
    }
  }
}
