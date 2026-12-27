package fun.fengwk.kkstudio.platform.catalog.model;

import static fun.fengwk.kkstudio.harness.model.ModelInputModality.AUDIO;
import static fun.fengwk.kkstudio.harness.model.ModelInputModality.IMAGE;
import static fun.fengwk.kkstudio.harness.model.ModelInputModality.TEXT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinExecution;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelGroupCooldowns;
import fun.fengwk.kkstudio.harness.model.FrozenModelIdentity;
import fun.fengwk.kkstudio.harness.model.ModelInputModality;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupConfigDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupMemberDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupUpdateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.SingleModelCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.SingleModelUpdateDTO;
import fun.fengwk.kkstudio.platform.persistence.test.PostgresSpringTestSupport;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * PostgreSQL model identity, normalized group ordering, variant references, and cooldown
 * versioning.
 */
class ModelServiceTest extends PostgresSpringTestSupport {

  @Autowired private JdbcTemplate jdbc;
  @Autowired private ModelRepository models;
  @Autowired private ModelRuntimeConfigParser configParser;
  @Autowired private ModelService modelService;

  @Autowired private HarnessStore harnessStore;

  /**
   * Membership order is relational, name changes preserve IDs, and cooldowns only match group
   * version.
   */
  @Test
  void persistsStableModelsOrderedMembersAndVersionedCooldowns() {
    UUID owner = createOwner();
    UUID providerId = createProvider(owner, "first-provider");
    UUID secondProviderId = createProvider(owner, "second-provider");
    Model first = createModel(owner, providerId, "first");
    UUID adminOwner = createOwner("ADMIN");
    assertNull(models.getById(adminOwner, first.id()));
    assertTrue(models.listAll(adminOwner).isEmpty());
    assertFalse(
        models.updateByName(
            adminOwner, first.toBuilder().ownerUserId(adminOwner).name("takeover").build(), 0));
    Model second = createModel(owner, secondProviderId, "second");
    Model group = createGroup(owner, "fallback");

    models.replaceGroupMembers(
        owner, group.id(), List.of(second.id(), first.id()), List.of("safe", "fast"));
    assertEquals(
        List.of("second", "first"),
        models.listGroupMembers(owner, group.id()).stream()
            .map(ModelGroupMember::modelName)
            .toList());
    assertEquals(
        List.of(secondProviderId, providerId), models.groupMemberProviderIds(owner, group.id()));
    assertEquals(List.of(), models.groupMemberProviderIds(adminOwner, group.id()));
    assertTrue(models.hasVariantReferences(owner, first.id(), "fast"));

    assertTrue(models.updateByName(owner, first.toBuilder().name("renamed").build(), 0));
    assertEquals(first.id(), models.getByName(owner, "renamed").id());
    assertEquals(
        List.of("second", "renamed"),
        models.listGroupMembers(owner, group.id()).stream()
            .map(ModelGroupMember::modelName)
            .toList());

    String groupIdentity = new FrozenModelIdentity(owner, group.id()).encode();
    String memberIdentity = new FrozenModelIdentity(owner, first.id()).encode();
    harnessStore.transaction(
        tx -> {
          var cooldowns = tx.driverStorage(BuiltinExecution.DRIVER, ModelGroupCooldowns.class);
          cooldowns
              .lock(groupIdentity, 0, memberIdentity, "fast")
              .orElseThrow()
              .freeze(tx.now().plusSeconds(60));
          assertTrue(cooldowns.isCooling(groupIdentity, 0, memberIdentity, "fast"));
          return null;
        });

    List<String> originalRows = memberRows(owner, group.id());
    ModelGroupDTO before =
        modelService.listModels(owner).stream()
            .filter(ModelGroupDTO.class::isInstance)
            .map(ModelGroupDTO.class::cast)
            .findFirst()
            .orElseThrow();
    var config = before.getGroup();
    config.setFallbackStatusCodes(List.of(503));
    config.setCooldownSeconds(15);
    ModelGroupUpdateDTO update = new ModelGroupUpdateDTO();
    update.setName(group.name());
    update.setExpectedVersion(before.getVersion());
    update.setGroup(config);
    ModelGroupDTO updated = (ModelGroupDTO) modelService.updateModel(owner, group.name(), update);
    assertEquals(1L, updated.getVersion());
    assertEquals(config, updated.getGroup());
    assertEquals(originalRows, memberRows(owner, group.id()));
    assertEquals(
        0,
        jdbc.queryForObject(
            "select count(*) from model_group_cooldown where group_model_id = ? and group_version = 1",
            Integer.class,
            group.id()));
    harnessStore.transaction(
        tx -> {
          var cooldowns = tx.driverStorage(BuiltinExecution.DRIVER, ModelGroupCooldowns.class);
          assertFalse(cooldowns.isCooling(groupIdentity, 1, memberIdentity, "fast"));
          assertTrue(cooldowns.lock(groupIdentity, 0, memberIdentity, "fast").isEmpty());
          return null;
        });

    List<ModelGroupMemberDTO> reversed = config.getMembers().reversed();
    config.setMembers(reversed);
    update.setExpectedVersion(updated.getVersion());
    modelService.updateModel(owner, group.name(), update);
    assertEquals(
        reversed, ModelGroupConfigCodec.toMemberDtos(models.listGroupMembers(owner, group.id())));

    var changed = new ModelGroupMemberDTO();
    changed.setModelName("renamed");
    changed.setVariant("safe");
    config.setMembers(List.of(changed, reversed.get(1)));
    update.setExpectedVersion(updated.getVersion() + 1);
    modelService.updateModel(owner, group.name(), update);
    assertEquals(
        config.getMembers(),
        ModelGroupConfigCodec.toMemberDtos(models.listGroupMembers(owner, group.id())));
  }

  /** 收窄成员的输入类型后，引用它的每个模型组仍须有共同输入类型；否则拒绝，且不留下任何修改。 */
  @Test
  void memberUpdateKeepsACommonInputModalityForEveryGroup() {
    UUID owner = createOwner();
    createProvider(owner, "provider");
    modelService.createModel(owner, single("vision", TEXT, IMAGE));
    modelService.createModel(owner, single("drawing", IMAGE, AUDIO));
    modelService.createModel(owner, group("fallback", "vision", "drawing"));

    DomainException rejected =
        assertThrows(
            DomainException.class,
            () -> modelService.updateModel(owner, "vision", update("vision", TEXT)));
    assertEquals(DomainErrorCode.IN_USE, rejected.code());
    assertEquals(
        "model input modalities are still required by group: fallback", rejected.getMessage());
    assertEquals(
        Map.of(
            "vision", List.of(TEXT, IMAGE),
            "drawing", List.of(IMAGE, AUDIO),
            "fallback", List.of(IMAGE)),
        inputModalities(owner));

    assertEquals(
        1L, modelService.updateModel(owner, "vision", update("vision", IMAGE)).getVersion());
    assertEquals(
        Map.of(
            "vision", List.of(IMAGE),
            "drawing", List.of(IMAGE, AUDIO),
            "fallback", List.of(IMAGE)),
        inputModalities(owner));
  }

  private Map<String, List<ModelInputModality>> inputModalities(UUID owner) {
    return modelService.listModels(owner).stream()
        .collect(
            Collectors.toMap(
                ModelDTO::getName, model -> model.getConfig().getAbilities().getInputModalities()));
  }

  private static SingleModelCreateDTO single(String name, ModelInputModality... modalities) {
    SingleModelCreateDTO create = new SingleModelCreateDTO();
    create.setName(name);
    create.setProviderName("provider");
    ModelTestData.executable(create);
    create.getConfig().getAbilities().setInputModalities(List.of(modalities));
    return create;
  }

  private static SingleModelUpdateDTO update(String name, ModelInputModality... modalities) {
    SingleModelUpdateDTO update = new SingleModelUpdateDTO();
    update.setName(name);
    update.setProviderName("provider");
    ModelTestData.executable(update);
    update.getConfig().getAbilities().setInputModalities(List.of(modalities));
    update.setExpectedVersion(0L);
    return update;
  }

  private static ModelGroupCreateDTO group(String name, String... members) {
    ModelGroupConfigDTO config = new ModelGroupConfigDTO();
    config.setFallbackStatusCodes(List.of(503));
    config.setCooldownSeconds(15);
    config.setMembers(
        Arrays.stream(members)
            .map(
                member -> {
                  ModelGroupMemberDTO dto = new ModelGroupMemberDTO();
                  dto.setModelName(member);
                  dto.setVariant("default");
                  return dto;
                })
            .toList());
    ModelGroupCreateDTO create = new ModelGroupCreateDTO();
    create.setName(name);
    create.setGroup(config);
    return create;
  }

  private List<String> memberRows(UUID owner, UUID group) {
    return jdbc.queryForList(
        "select ctid::text from model_group_member"
            + " where owner_user_id = ? and group_model_id = ? order by position",
        String.class,
        owner,
        group);
  }

  private UUID createOwner() {
    return createOwner("USER");
  }

  private UUID createOwner(String role) {
    UUID ownerId = UUID.randomUUID();
    jdbc.update(
        "insert into studio_user (id, username, password_hash, role) values (?, ?, 'test', ?)",
        ownerId,
        "model-test-" + ownerId.toString().substring(0, 8),
        role);
    return ownerId;
  }

  private UUID createProvider(UUID ownerId, String name) {
    UUID providerId = UUID.randomUUID();
    jdbc.update(
        "insert into provider (id, owner_user_id, name, kind) values (?, ?, ?, 'openai')",
        providerId,
        ownerId,
        name);
    return providerId;
  }

  private Model createModel(UUID ownerId, UUID providerId, String name) {
    Model model =
        Model.builder()
            .id(UUID.randomUUID())
            .ownerUserId(ownerId)
            .name(name)
            .kind(ModelKind.MODEL)
            .providerId(providerId)
            .providerName("provider")
            .modelId("wire-" + name)
            .configJson(
                configParser.encode(
                    ModelTestData.buildConfig(
                        32768,
                        4096,
                        true,
                        false,
                        "test",
                        "test-v1",
                        List.of("fast", "safe"),
                        "fast")))
            .build();
    assertTrue(models.create(ownerId, model));
    return model;
  }

  private Model createGroup(UUID ownerId, String name) {
    Model group =
        Model.builder()
            .id(UUID.randomUUID())
            .ownerUserId(ownerId)
            .name(name)
            .kind(ModelKind.GROUP)
            .groupConfigJson("{\"fallbackStatusCodes\":[],\"cooldownSeconds\":0}")
            .build();
    assertTrue(models.create(ownerId, group));
    return group;
  }
}
