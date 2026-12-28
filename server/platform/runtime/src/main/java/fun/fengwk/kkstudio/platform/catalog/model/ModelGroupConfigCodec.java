package fun.fengwk.kkstudio.platform.catalog.model;

import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DatabindException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupConfigDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupMemberDTO;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** {@code model.config} 的唯一严格类型化 codec 与结构校验。 */
@Component
public final class ModelGroupConfigCodec {

  private static final int MAX_MEMBERS = 64;

  private final ObjectMapper objectMapper;
  private final ObjectReader reader;

  public ModelGroupConfigCodec(ObjectMapper objectMapper) {
    this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
    this.reader =
        objectMapper
            .rebuild()
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .build()
            .readerFor(StoredGroup.class);
  }

  public ModelGroupConfigDTO decode(String json, List<ModelGroupMemberDTO> members) {
    if (json == null || json.isBlank()) {
      throw DomainException.validation("model", "group config must not be blank");
    }
    try {
      StoredGroup stored = reader.readValue(json);
      ModelGroupConfigDTO group = toDto(stored, members);
      validateShape(group);
      return group;
    } catch (DatabindException error) {
      throw DomainException.validation(
          "model", "group config is invalid: " + error.getOriginalMessage(), error);
    } catch (JacksonException error) {
      throw DomainException.validation("model", "group config must be valid JSON object", error);
    }
  }

  /** 把持久化成员读投影映射为展示 DTO，成员顺序保持输入顺序。 */
  public static List<ModelGroupMemberDTO> toMemberDtos(List<ModelGroupMember> members) {
    List<ModelGroupMemberDTO> result = new ArrayList<>(members.size());
    for (ModelGroupMember member : members) {
      ModelGroupMemberDTO dto = new ModelGroupMemberDTO();
      dto.setModelName(member.modelName());
      dto.setVariant(member.variant());
      result.add(dto);
    }
    return List.copyOf(result);
  }

  public String encode(ModelGroupConfigDTO group) {
    validateShape(group);
    try {
      return objectMapper.writeValueAsString(
          new StoredGroup(group.getFallbackStatusCodes(), group.getCooldownSeconds()));
    } catch (JacksonException error) {
      throw new IllegalStateException("cannot encode model group config", error);
    }
  }

  /**
   * 组结构校验：有序成员非空、引用字段 canonical、同引用不重复；状态码 400–599 且不重复；冷却为非负整数秒。
   *
   * <p>成员是否真实存在、是否为单 MODEL 以及 Variant 是否存在由写入服务在持锁事务内另行校验。写入服务在成员加锁前校验结构， 随后由 {@link #encode}
   * 在写入时再校验一次；两处都必需：前者决定加锁范围，后者保证 codec 只编码有效配置。
   */
  void validateShape(ModelGroupConfigDTO group) {
    if (group == null) {
      throw DomainException.validation("model", "group config is required");
    }
    group.setMembers(validateMembers(group.getMembers()));
    group.setFallbackStatusCodes(validateFallbackStatusCodes(group.getFallbackStatusCodes()));
    Integer cooldown = group.getCooldownSeconds();
    if (cooldown == null || cooldown < 0) {
      throw DomainException.validation(
          "model", "group.cooldownSeconds must be a non-negative integer");
    }
  }

  /** 有序成员非空、不超上限、引用字段 canonical 且同引用不重复；返回已规范化的副本。 */
  private static List<ModelGroupMemberDTO> validateMembers(List<ModelGroupMemberDTO> members) {
    if (members == null || members.isEmpty()) {
      throw DomainException.validation("model", "group.members must not be empty");
    }
    if (members.size() > MAX_MEMBERS) {
      throw DomainException.validation("model", "group.members must not exceed " + MAX_MEMBERS);
    }
    Set<String> seen = new HashSet<>();
    List<ModelGroupMemberDTO> checked = new ArrayList<>(members.size());
    for (int index = 0; index < members.size(); index++) {
      ModelGroupMemberDTO member = members.get(index);
      if (member == null) {
        throw DomainException.validation("model", "group.members[" + index + "] must not be null");
      }
      String modelName =
          requireCanonical(member.getModelName(), "group.members[" + index + "].modelName");
      String field = "group.members[" + index + "].variant";
      String variant =
          requireCanonical(member.getVariant() == null ? null : member.getVariant().strip(), field);
      if (variant.length() > ModelRuntimeConfigParser.MAX_VARIANT_ID_LENGTH) {
        throw DomainException.validation(
            "model",
            field
                + " must be <= "
                + ModelRuntimeConfigParser.MAX_VARIANT_ID_LENGTH
                + " characters");
      }
      if (!seen.add(modelName + '\u0000' + variant)) {
        throw DomainException.validation(
            "model", "group.members must not repeat a member reference");
      }
      ModelGroupMemberDTO normalized = new ModelGroupMemberDTO();
      normalized.setModelName(modelName);
      normalized.setVariant(variant);
      checked.add(normalized);
    }
    return checked;
  }

  /** 状态码必须是 400–599 且不重复；返回不可变副本，防止调用方事后改回未经校验的列表。 */
  private static List<Integer> validateFallbackStatusCodes(List<Integer> rawCodes) {
    if (rawCodes == null) {
      throw DomainException.validation("model", "group.fallbackStatusCodes is required");
    }
    Set<Integer> codes = new HashSet<>();
    for (Integer code : rawCodes) {
      if (code == null || code < 400 || code > 599) {
        throw DomainException.validation(
            "model", "group.fallbackStatusCodes must contain only HTTP error statuses 400-599");
      }
      if (!codes.add(code)) {
        throw DomainException.validation(
            "model", "group.fallbackStatusCodes must not contain duplicate statuses");
      }
    }
    return List.copyOf(rawCodes);
  }

  private static ModelGroupConfigDTO toDto(StoredGroup stored, List<ModelGroupMemberDTO> members) {
    if (stored == null) {
      return null;
    }
    ModelGroupConfigDTO group = new ModelGroupConfigDTO();
    group.setMembers(members);
    group.setFallbackStatusCodes(stored.fallbackStatusCodes());
    group.setCooldownSeconds(stored.cooldownSeconds());
    return group;
  }

  private record StoredGroup(List<Integer> fallbackStatusCodes, Integer cooldownSeconds) {}

  private static String requireCanonical(String value, String field) {
    if (value == null || value.isBlank()) {
      throw DomainException.validation("model", field + " must not be blank");
    }
    if (!value.equals(value.strip())) {
      throw DomainException.validation("model", field + " must not contain surrounding whitespace");
    }
    if (value.length() > 128) {
      throw DomainException.validation("model", field + " must be <= 128 characters");
    }
    return value;
  }
}
