package fun.fengwk.kkstudio.platform.catalog.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupConfigDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupMemberDTO;

import java.util.Collections;
import java.util.List;

class ModelGroupConfigCodecTest {

  private final ModelGroupConfigCodec codec =
      new ModelGroupConfigCodec(JsonMapper.builder().build());

  /**
   * Group policy JSON excludes normalized members; relation rows supply their ordered DTO
   * projection.
   */
  @Test
  void decodesPolicyWithOrderedMembersAndEncodesPolicyOnly() throws Exception {
    String json = "{\"fallbackStatusCodes\":[429,503],\"cooldownSeconds\":60}";
    List<ModelGroupMemberDTO> members = List.of(member("first", "fast"), member("second", "safe"));
    ModelGroupConfigDTO dto = codec.decode(json, members);

    assertEquals(
        List.of("first", "second"),
        dto.getMembers().stream().map(ModelGroupMemberDTO::getModelName).toList());
    assertEquals(List.of(429, 503), dto.getFallbackStatusCodes());
    assertEquals(60, dto.getCooldownSeconds());
    assertEquals(
        JsonMapper.builder().build().readTree(json),
        JsonMapper.builder().build().readTree(codec.encode(dto)));
  }

  /** Strict decoding and policy validation reject malformed persisted content. */
  @Test
  void rejectsInvalidStoredGroups() {
    for (String json :
        List.of(
            "",
            "null",
            "{\"members\":[],\"fallbackStatusCodes\":[],\"cooldownSeconds\":0}",
            "{\"fallbackStatusCodes\":[],\"cooldownSeconds\":0}",
            "{\"fallbackStatusCodes\":[399],\"cooldownSeconds\":0}",
            "{\"fallbackStatusCodes\":[],\"cooldownSeconds\":-1}",
            "{\"fallbackStatusCodes\":[],\"cooldownSeconds\":0,\"extra\":1}",
            "{\"fallbackStatusCodes\":[429,429],\"cooldownSeconds\":0}",
            "{\"fallbackStatusCodes\":[],\"cooldownSeconds\":1.5}",
            "{\"fallbackStatusCodes\":[],\"fallbackStatusCodes\":[],\"cooldownSeconds\":0}")) {
      assertThrows(
          DomainException.class, () -> codec.decode(json, List.of(member("a", "v"))), json);
    }
  }

  /**
   * The membership DTO still validates its shape even though membership is persisted separately.
   */
  @Test
  void rejectsInvalidMembersBeforeEncoding() {
    ModelGroupConfigDTO group =
        codec.decode(
            "{\"fallbackStatusCodes\":[],\"cooldownSeconds\":0}", List.of(member("a", "v")));
    ModelGroupMemberDTO member = group.getMembers().getFirst();
    member.setModelName("x".repeat(129));
    assertEquals(
        "group.members[0].modelName must be <= 128 characters",
        assertThrows(DomainException.class, () -> codec.encode(group)).getMessage());
    member.setModelName("a");
    group.setMembers(Collections.nCopies(65, member));
    assertEquals(
        "group.members must not exceed 64",
        assertThrows(DomainException.class, () -> codec.encode(group)).getMessage());
  }

  /** Unknown stored policy fields retain the field name for diagnosis. */
  @Test
  void rejectsUnknownPolicyFields() {
    DomainException error =
        assertThrows(
            DomainException.class,
            () ->
                codec.decode(
                    "{\"fallbackStatusCodes\":[],\"cooldownSeconds\":0,\"extra\":1}",
                    List.of(member("a", "v"))));
    assertTrue(error.getMessage().contains("extra"), error.getMessage());
  }

  private static ModelGroupMemberDTO member(String name, String variant) {
    ModelGroupMemberDTO member = new ModelGroupMemberDTO();
    member.setModelName(name);
    member.setVariant(variant);
    return member;
  }
}
