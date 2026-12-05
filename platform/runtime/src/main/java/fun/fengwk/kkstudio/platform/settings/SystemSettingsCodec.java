package fun.fengwk.kkstudio.platform.settings;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.cfg.CoercionAction;
import tools.jackson.databind.cfg.CoercionInputShape;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.type.LogicalType;

import fun.fengwk.kkstudio.harness.api.entry.ModelSelection;
import fun.fengwk.kkstudio.harness.api.retry.InvocationRetryBackoffStrategy;
import fun.fengwk.kkstudio.harness.model.ImageInputTier;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessModelSelectionDTO;
import fun.fengwk.kkstudio.platform.harness.tool.permission.PermissionAction;
import fun.fengwk.kkstudio.platform.harness.tool.permission.PermissionKeyValidator;
import fun.fengwk.kkstudio.platform.harness.tool.permission.PermissionRule;
import fun.fengwk.kkstudio.platform.settings.dto.SystemSettingsAdvancedDTO;
import fun.fengwk.kkstudio.platform.settings.dto.SystemSettingsAiRuntimeDTO;
import fun.fengwk.kkstudio.platform.settings.dto.SystemSettingsBackendNetworkDTO;
import fun.fengwk.kkstudio.platform.settings.dto.SystemSettingsEnvironmentDTO;
import fun.fengwk.kkstudio.platform.settings.dto.SystemSettingsMuxDTO;
import fun.fengwk.kkstudio.platform.settings.dto.SystemSettingsSectionsDTO;
import fun.fengwk.kkstudio.platform.settings.dto.SystemSettingsStorageMediaDTO;
import fun.fengwk.kkstudio.platform.settings.dto.SystemSettingsToolDTO;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * System settings 聚合的唯一 JSON 边界。
 *
 * <p>职责：
 *
 * <ul>
 *   <li>{@link #decode}：严格解码持久化的 canonical JSON（未知字段、重复字段、尾随 token、错误类型、缺失/null required 字段、
 *       Boolean 标量强制转换全部拒绝），失败即存储数据损坏；
 *   <li>{@link #encode}：把聚合编码为确定性 canonical JSON（键排序、map 键排序、省略 null），语义从不依赖键顺序；
 *   <li>{@link #fromDto} / {@link #toSections}：share 层 DTO 与领域聚合之间的显式双向映射，DTO 缺失字段给出精确的 field 级错误。
 * </ul>
 *
 * <p>所有范围/跨字段/启用前提校验都在 {@link SystemSettings} 的 canonical constructor 中执行；本类只负责 JSON 形状与 DTO 映射。
 */
@Component
public class SystemSettingsCodec {

  private final ObjectMapper canonicalMapper;
  private final ObjectReader settingsReader;

  public SystemSettingsCodec() {
    // canonical 存储格式与 HTTP 序列化格式是两个独立契约：convention 的 ObjectMapper 会把 long/Long 输出为十进制
    // 字符串（为前端友好），而 config 的 canonical JSON 明确要求时长/字节为数值。因此 codec 使用独立的 plain mapper，
    // 避免该定制泄漏进持久化格式或让解码把字符串数值当合法输入。
    // codec 无外部依赖，使用无参构造函数，不注入任何 ObjectMapper。
    JsonMapper strictMapper =
        JsonMapper.builder()
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            // 存储边界自身拒绝重复字段：同一字段出现两次时无法判断哪份值生效，属损坏数据。
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            // 显式 null 的 required primitive 必须拒绝，而不是回退到 0/false。
            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .withCoercionConfig(
                LogicalType.Integer,
                config ->
                    config
                        .setCoercion(CoercionInputShape.String, CoercionAction.Fail)
                        .setCoercion(CoercionInputShape.Float, CoercionAction.Fail))
            // 布尔只接受 JSON true/false：string/整数/浮点标量一律拒绝（jackson 2.19.0 默认允许 string->boolean 与
            // 0/1->boolean）。
            .withCoercionConfig(
                LogicalType.Boolean,
                config ->
                    config
                        .setCoercion(CoercionInputShape.String, CoercionAction.Fail)
                        .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                        .setCoercion(CoercionInputShape.Float, CoercionAction.Fail))
            .withCoercionConfig(
                LogicalType.Textual,
                config ->
                    config
                        .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                        .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
                        .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail))
            .build();
    this.settingsReader = strictMapper.readerFor(SystemSettings.class);

    this.canonicalMapper =
        JsonMapper.builder()
            .enable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
            // Jackson 3 默认把 record 的 creator 属性排在前面，会屏蔽字母序；canonical 契约要求所有层级键有序。
            .disable(MapperFeature.SORT_CREATOR_PROPERTIES_FIRST)
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
            .changeDefaultPropertyInclusion(
                inclusion -> inclusion.withValueInclusion(JsonInclude.Include.NON_NULL))
            .build();
  }

  /** 严格解码持久化的 canonical JSON 为领域聚合。 */
  public SystemSettings decode(String json) {
    if (json == null || json.isBlank()) {
      throw new IllegalStateException("stored system settings config is blank");
    }
    try {
      SystemSettings settings = settingsReader.readValue(json);
      assertRequiredFieldsStored(settings, json);
      return settings;
    } catch (JacksonException error) {
      throw new IllegalStateException(
          "stored system settings config is invalid: " + rootMessage(error), rootCause(error));
    }
  }

  /**
   * 校验存储 JSON 携带聚合 canonical 重编码所需的全部字段。required primitive 缺失时会被解码为 0/false 默认值，其 canonical
   * 重编码与存储树对比即暴露形状差异；null 引用字段被 canonical 编码省略，属合法省略，不受影响。
   *
   * <p>不启用 FAIL_ON_MISSING_CREATOR_PROPERTIES / FAIL_ON_NULL_CREATOR_PROPERTIES：jackson 2.19.0
   * 下这两个开关会连同 nullable 引用 creator 属性一起拒绝，破坏 canonical 的省略 null 语义；因此以已解码聚合的 canonical 重编码定义必须存在的字段。
   */
  private void assertRequiredFieldsStored(SystemSettings settings, String storedJson)
      throws JacksonException {
    JsonNode stored = canonicalMapper.readTree(storedJson);
    JsonNode required = canonicalMapper.valueToTree(settings);
    String missing = firstMissingRequiredField(required, stored, "");
    if (missing != null) {
      throw new IllegalStateException(
          "stored system settings config is invalid: missing required field " + missing);
    }
  }

  /** 返回 required 树中在 actual 树里缺失或为 null 的第一个字段路径；全部覆盖返回 null。 */
  private static String firstMissingRequiredField(JsonNode required, JsonNode actual, String path) {
    if (required.isObject()) {
      if (!actual.isObject()) {
        return null;
      }
      for (Map.Entry<String, JsonNode> field : required.properties()) {
        JsonNode actualValue = actual.get(field.getKey());
        String fieldPath = path.isEmpty() ? field.getKey() : path + "." + field.getKey();
        if (actualValue == null || actualValue.isNull()) {
          if (!"backendNetwork.allowedPrivateDestinations".equals(fieldPath)) {
            return fieldPath;
          }
          continue;
        }
        String nested = firstMissingRequiredField(field.getValue(), actualValue, fieldPath);
        if (nested != null) {
          return nested;
        }
      }
    }
    return null;
  }

  /** 把领域聚合编码为确定性 canonical JSON。 */
  public String encode(SystemSettings settings) {
    try {
      return canonicalMapper.writeValueAsString(Objects.requireNonNull(settings, "settings"));
    } catch (JacksonException error) {
      throw new IllegalStateException("cannot encode system settings", error);
    }
  }

  /** 校验并转换 PUT 请求的七个 section 为领域聚合；缺失字段给出 field 级错误。 */
  public SystemSettings fromDto(SystemSettingsSectionsDTO sections) {
    if (sections == null) {
      throw new IllegalArgumentException("system settings are required");
    }
    return new SystemSettings(
        toTool(sections.getTool()),
        toAiRuntime(sections.getAiRuntime()),
        toEnvironment(sections.getEnvironment()),
        toBackendNetwork(sections.getBackendNetwork()),
        toStorageMedia(sections.getStorageMedia()),
        toMux(sections.getMux()),
        toAdvanced(sections.getAdvanced()));
  }

  /** 把领域聚合七个 section 映射为 DTO 载体（GET 响应 / 测试对比）。 */
  public SystemSettingsSectionsDTO toSections(SystemSettings settings) {
    return toSections(settings, new SystemSettingsSectionsDTO());
  }

  /** 直接填充目标 DTO，避免在响应中再次复制各 section。 */
  public <T extends SystemSettingsSectionsDTO> T toSections(SystemSettings settings, T dto) {
    Objects.requireNonNull(settings, "settings");
    Objects.requireNonNull(dto, "dto");
    dto.setTool(fromTool(settings.tool()));
    dto.setAiRuntime(fromAiRuntime(settings.aiRuntime()));
    dto.setEnvironment(fromEnvironment(settings.environment()));
    dto.setBackendNetwork(fromBackendNetwork(settings.backendNetwork()));
    dto.setStorageMedia(fromStorageMedia(settings.storageMedia()));
    dto.setMux(fromMux(settings.mux()));
    dto.setAdvanced(fromAdvanced(settings.advanced()));
    return dto;
  }

  private static SystemSettings.Tool toTool(SystemSettingsToolDTO dto) {
    if (dto == null) {
      throw new IllegalArgumentException("tool is required");
    }
    return new SystemSettings.Tool(
        toPermission(dto.getPermission()),
        requiredInt(dto.getMaxOutputMib(), "tool.maxOutputMib"),
        requiredLong(dto.getModelGatewayBusyRetryMillis(), "tool.modelGatewayBusyRetryMillis"),
        requiredLong(
            dto.getToolGatewayOverloadRetryMillis(), "tool.toolGatewayOverloadRetryMillis"));
  }

  private static SystemSettings.AiRuntime toAiRuntime(SystemSettingsAiRuntimeDTO dto) {
    if (dto == null) {
      throw new IllegalArgumentException("aiRuntime is required");
    }
    InvocationRetryBackoffStrategy strategy =
        Objects.requireNonNull(dto.getRetryBackoffStrategy(), "aiRuntime.retryBackoffStrategy");
    return new SystemSettings.AiRuntime(
        requiredInt(dto.getRetryMaxRetries(), "aiRuntime.retryMaxRetries"),
        strategy,
        requiredLong(dto.getRetryBaseDelayMillis(), "aiRuntime.retryBaseDelayMillis"),
        requiredLong(dto.getRetryMaxDelayMillis(), "aiRuntime.retryMaxDelayMillis"),
        toModelSelection(dto.getCompactionModel(), "aiRuntime.compactionModel"),
        requiredInt(dto.getCompactionKeepRecentTokens(), "aiRuntime.compactionKeepRecentTokens"),
        requiredInt(dto.getSubagentMaxDepth(), "aiRuntime.subagentMaxDepth"),
        requiredInt(dto.getSubagentMaxConcurrency(), "aiRuntime.subagentMaxConcurrency"),
        requiredInt(dto.getSubagentMaxTotalConcurrency(), "aiRuntime.subagentMaxTotalConcurrency"),
        requiredInt(dto.getSubagentMaxTurns(), "aiRuntime.subagentMaxTurns"),
        requiredStatusCodes(
            dto.getModelHttpRetryStatusCodes(), "aiRuntime.modelHttpRetryStatusCodes"));
  }

  /** 可空压缩模型引用的 wire→领域转换：缺失 modelName 或非法 canonical 形态给出 field 级错误。 */
  private static @Nullable ModelSelection toModelSelection(
      @Nullable HarnessModelSelectionDTO dto, String field) {
    if (dto == null) {
      return null;
    }
    String modelName = requiredText(dto.getModelName(), field + ".modelName");
    try {
      return new ModelSelection(modelName, dto.getVariant());
    } catch (IllegalArgumentException error) {
      throw new IllegalArgumentException(field + " is invalid", error);
    }
  }

  /** 可空压缩模型引用的领域→wire 转换：组引用不携带 variant。 */
  private static @Nullable HarnessModelSelectionDTO fromModelSelection(
      @Nullable ModelSelection selection) {
    if (selection == null) {
      return null;
    }
    HarnessModelSelectionDTO dto = new HarnessModelSelectionDTO();
    dto.setModelName(selection.modelName());
    dto.setVariant(selection.variant());
    return dto;
  }

  private static SystemSettings.Environment toEnvironment(SystemSettingsEnvironmentDTO dto) {
    if (dto == null) {
      throw new IllegalArgumentException("environment is required");
    }
    return new SystemSettings.Environment(
        requiredLong(dto.getHeartbeatTimeoutMillis(), "environment.heartbeatTimeoutMillis"));
  }

  private static SystemSettings.BackendNetwork toBackendNetwork(
      SystemSettingsBackendNetworkDTO dto) {
    if (dto == null) {
      throw new IllegalArgumentException("backendNetwork is required");
    }
    return new SystemSettings.BackendNetwork(
        dto.getProxyUrl(),
        requiredText(dto.getNoProxyHosts(), "backendNetwork.noProxyHosts"),
        dto.getAllowedPrivateDestinations() == null ? "" : dto.getAllowedPrivateDestinations());
  }

  private static SystemSettingsBackendNetworkDTO fromBackendNetwork(
      SystemSettings.BackendNetwork backendNetwork) {
    SystemSettingsBackendNetworkDTO dto = new SystemSettingsBackendNetworkDTO();
    dto.setProxyUrl(backendNetwork.proxyUrl());
    dto.setNoProxyHosts(backendNetwork.noProxyHosts());
    dto.setAllowedPrivateDestinations(backendNetwork.allowedPrivateDestinations());
    return dto;
  }

  private static SystemSettings.StorageMedia toStorageMedia(SystemSettingsStorageMediaDTO dto) {
    if (dto == null) {
      throw new IllegalArgumentException("storageMedia is required");
    }
    return new SystemSettings.StorageMedia(
        requiredLong(dto.getUploadExpiresSeconds(), "storageMedia.uploadExpiresSeconds"),
        requiredLong(
            dto.getS3PresignDefaultExpiresSeconds(), "storageMedia.s3PresignDefaultExpiresSeconds"),
        requiredLong(
            dto.getS3PresignMaxExpiresSeconds(), "storageMedia.s3PresignMaxExpiresSeconds"),
        requiredLong(
            dto.getCanvasMediaProcessTimeoutMillis(),
            "storageMedia.canvasMediaProcessTimeoutMillis"),
        requiredInt(dto.getThumbnailMaxDimension(), "storageMedia.thumbnailMaxDimension"),
        requiredInt(dto.getThumbnailQuality(), "storageMedia.thumbnailQuality"),
        requiredImageTier(dto.getImageTier(), "storageMedia.imageTier"),
        requiredLong(
            dto.getTemporaryResourceTtlSeconds(), "storageMedia.temporaryResourceTtlSeconds"),
        requiredLong(
            dto.getTemporaryResourceCleanupIntervalSeconds(),
            "storageMedia.temporaryResourceCleanupIntervalSeconds"),
        requiredInt(dto.getMaxImagesPerRequest(), "storageMedia.maxImagesPerRequest"));
  }

  private static SystemSettings.Mux toMux(SystemSettingsMuxDTO dto) {
    if (dto == null) {
      throw new IllegalArgumentException("mux is required");
    }
    return new SystemSettings.Mux(dto.getStunUrls());
  }

  private static SystemSettings.Advanced toAdvanced(SystemSettingsAdvancedDTO dto) {
    if (dto == null) {
      throw new IllegalArgumentException("advanced is required");
    }
    return new SystemSettings.Advanced(
        requiredLong(
            dto.getProcessorLeaseDurationMillis(), "advanced.processorLeaseDurationMillis"),
        requiredLong(
            dto.getProcessorHeartbeatIntervalMillis(), "advanced.processorHeartbeatIntervalMillis"),
        requiredLong(
            dto.getThreadResolveFailureDelayMillis(), "advanced.threadResolveFailureDelayMillis"),
        requiredLong(
            dto.getModelDispatchBusyFallbackDelayMillis(),
            "advanced.modelDispatchBusyFallbackDelayMillis"),
        requiredLong(
            dto.getToolPreflightFailureDelayMillis(), "advanced.toolPreflightFailureDelayMillis"),
        requiredLong(
            dto.getToolDispatchBusyFallbackDelayMillis(),
            "advanced.toolDispatchBusyFallbackDelayMillis"),
        requiredInt(
            dto.getApplicationEventQueueCapacity(), "advanced.applicationEventQueueCapacity"),
        requiredLong(dto.getApplicationEventMaxBytes(), "advanced.applicationEventMaxBytes"),
        requiredLong(
            dto.getApplicationEventSendTimeoutMillis(),
            "advanced.applicationEventSendTimeoutMillis"),
        requiredLong(
            dto.getApplicationEventHeartbeatIntervalMillis(),
            "advanced.applicationEventHeartbeatIntervalMillis"),
        requiredLong(
            dto.getPostgresqlWorkNotificationPollMillis(),
            "advanced.postgresqlWorkNotificationPollMillis"),
        requiredLong(
            dto.getPostgresqlWorkReconnectBackoffMillis(),
            "advanced.postgresqlWorkReconnectBackoffMillis"));
  }

  private static Map<String, List<PermissionRule>> toPermission(
      Map<String, List<SystemSettingsToolDTO.PermissionRuleDTO>> dto) {
    if (dto == null) {
      throw new IllegalArgumentException("tool.permission is required");
    }
    Map<String, List<PermissionRule>> result = new LinkedHashMap<>();
    dto.forEach(
        (toolName, rules) -> {
          PermissionKeyValidator.requireValid(toolName, "tool.permission key");
          if (rules == null) {
            throw new IllegalArgumentException("tool.permission." + toolName + " is required");
          }
          List<PermissionRule> converted = new ArrayList<>();
          for (SystemSettingsToolDTO.PermissionRuleDTO rule : rules) {
            if (rule == null) {
              throw new IllegalArgumentException(
                  "tool.permission." + toolName + " rule must not be null");
            }
            converted.add(
                new PermissionRule(
                    requiredText(rule.getPattern(), "tool.permission." + toolName + " pattern"),
                    PermissionAction.fromValue(
                        requiredText(
                            rule.getAction(), "tool.permission." + toolName + " action"))));
          }
          result.put(toolName, converted);
        });
    return result;
  }

  private static SystemSettingsToolDTO fromTool(SystemSettings.Tool tool) {
    SystemSettingsToolDTO dto = new SystemSettingsToolDTO();
    Map<String, List<SystemSettingsToolDTO.PermissionRuleDTO>> permission = new LinkedHashMap<>();
    tool.permission()
        .forEach(
            (toolName, rules) -> {
              List<SystemSettingsToolDTO.PermissionRuleDTO> ruleDtos = new ArrayList<>();
              for (PermissionRule rule : rules) {
                SystemSettingsToolDTO.PermissionRuleDTO ruleDto =
                    new SystemSettingsToolDTO.PermissionRuleDTO();
                ruleDto.setPattern(rule.pattern());
                ruleDto.setAction(rule.action().value());
                ruleDtos.add(ruleDto);
              }
              permission.put(toolName, ruleDtos);
            });
    dto.setPermission(permission);
    dto.setMaxOutputMib(tool.maxOutputMib());
    dto.setModelGatewayBusyRetryMillis(tool.modelGatewayBusyRetryMillis());
    dto.setToolGatewayOverloadRetryMillis(tool.toolGatewayOverloadRetryMillis());
    return dto;
  }

  private static SystemSettingsAiRuntimeDTO fromAiRuntime(SystemSettings.AiRuntime aiRuntime) {
    SystemSettingsAiRuntimeDTO dto = new SystemSettingsAiRuntimeDTO();
    dto.setRetryMaxRetries(aiRuntime.retryMaxRetries());
    dto.setRetryBackoffStrategy(aiRuntime.retryBackoffStrategy());
    dto.setRetryBaseDelayMillis(aiRuntime.retryBaseDelayMillis());
    dto.setRetryMaxDelayMillis(aiRuntime.retryMaxDelayMillis());
    dto.setCompactionModel(fromModelSelection(aiRuntime.compactionModel()));
    dto.setCompactionKeepRecentTokens(aiRuntime.compactionKeepRecentTokens());
    dto.setSubagentMaxDepth(aiRuntime.subagentMaxDepth());
    dto.setSubagentMaxConcurrency(aiRuntime.subagentMaxConcurrency());
    dto.setSubagentMaxTotalConcurrency(aiRuntime.subagentMaxTotalConcurrency());
    dto.setSubagentMaxTurns(aiRuntime.subagentMaxTurns());
    dto.setModelHttpRetryStatusCodes(aiRuntime.modelHttpRetryStatusCodes());
    return dto;
  }

  private static SystemSettingsEnvironmentDTO fromEnvironment(
      SystemSettings.Environment environment) {
    SystemSettingsEnvironmentDTO dto = new SystemSettingsEnvironmentDTO();
    dto.setHeartbeatTimeoutMillis(environment.heartbeatTimeoutMillis());
    return dto;
  }

  private static SystemSettingsStorageMediaDTO fromStorageMedia(
      SystemSettings.StorageMedia storageMedia) {
    SystemSettingsStorageMediaDTO dto = new SystemSettingsStorageMediaDTO();
    dto.setUploadExpiresSeconds(storageMedia.uploadExpiresSeconds());
    dto.setS3PresignDefaultExpiresSeconds(storageMedia.s3PresignDefaultExpiresSeconds());
    dto.setS3PresignMaxExpiresSeconds(storageMedia.s3PresignMaxExpiresSeconds());
    dto.setCanvasMediaProcessTimeoutMillis(storageMedia.canvasMediaProcessTimeoutMillis());
    dto.setThumbnailMaxDimension(storageMedia.thumbnailMaxDimension());
    dto.setThumbnailQuality(storageMedia.thumbnailQuality());
    dto.setImageTier(storageMedia.imageTier().wireName());
    dto.setTemporaryResourceTtlSeconds(storageMedia.temporaryResourceTtlSeconds());
    dto.setTemporaryResourceCleanupIntervalSeconds(
        storageMedia.temporaryResourceCleanupIntervalSeconds());
    dto.setMaxImagesPerRequest(storageMedia.maxImagesPerRequest());
    return dto;
  }

  private static SystemSettingsMuxDTO fromMux(SystemSettings.Mux mux) {
    SystemSettingsMuxDTO dto = new SystemSettingsMuxDTO();
    dto.setStunUrls(mux.stunUrls());
    return dto;
  }

  private static SystemSettingsAdvancedDTO fromAdvanced(SystemSettings.Advanced advanced) {
    SystemSettingsAdvancedDTO dto = new SystemSettingsAdvancedDTO();
    dto.setProcessorLeaseDurationMillis(advanced.processorLeaseDurationMillis());
    dto.setProcessorHeartbeatIntervalMillis(advanced.processorHeartbeatIntervalMillis());
    dto.setThreadResolveFailureDelayMillis(advanced.threadResolveFailureDelayMillis());
    dto.setModelDispatchBusyFallbackDelayMillis(advanced.modelDispatchBusyFallbackDelayMillis());
    dto.setToolPreflightFailureDelayMillis(advanced.toolPreflightFailureDelayMillis());
    dto.setToolDispatchBusyFallbackDelayMillis(advanced.toolDispatchBusyFallbackDelayMillis());
    dto.setApplicationEventQueueCapacity(advanced.applicationEventQueueCapacity());
    dto.setApplicationEventMaxBytes(advanced.applicationEventMaxBytes());
    dto.setApplicationEventSendTimeoutMillis(advanced.applicationEventSendTimeoutMillis());
    dto.setApplicationEventHeartbeatIntervalMillis(
        advanced.applicationEventHeartbeatIntervalMillis());
    dto.setPostgresqlWorkNotificationPollMillis(advanced.postgresqlWorkNotificationPollMillis());
    dto.setPostgresqlWorkReconnectBackoffMillis(advanced.postgresqlWorkReconnectBackoffMillis());
    return dto;
  }

  private static long requiredLong(Long value, String field) {
    if (value == null) {
      throw new IllegalArgumentException(field + " is required");
    }
    return value;
  }

  private static int requiredInt(Integer value, String field) {
    if (value == null) {
      throw new IllegalArgumentException(field + " is required");
    }
    return value;
  }

  private static String requiredText(String value, String field) {
    if (value == null) {
      throw new IllegalArgumentException(field + " is required");
    }
    return value;
  }

  /** 解析图片档位的规范 wire 名称；未知名称给出 field 级错误，绝不回退到默认档位。 */
  private static ImageInputTier requiredImageTier(String value, String field) {
    try {
      return ImageInputTier.fromWireName(requiredText(value, field));
    } catch (IllegalArgumentException error) {
      throw new IllegalArgumentException(field + " is invalid: " + error.getMessage());
    }
  }

  private static List<Integer> requiredStatusCodes(List<Integer> value, String field) {
    if (value == null) {
      throw new IllegalArgumentException(field + " is required");
    }
    return value;
  }

  private static String rootMessage(Throwable error) {
    Throwable root = rootCause(error);
    return root.getMessage() == null ? error.getMessage() : root.getMessage();
  }

  private static Throwable rootCause(Throwable error) {
    Throwable cursor = error;
    while (cursor.getCause() != null) {
      cursor = cursor.getCause();
    }
    return cursor;
  }
}
