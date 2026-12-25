package fun.fengwk.kkstudio.platform.catalog.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import fun.fengwk.kkstudio.harness.builtin.port.BuiltinExecution;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelGroupCooldowns;
import fun.fengwk.kkstudio.harness.model.FrozenModelIdentity;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupMemberDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupUpdateDTO;
import fun.fengwk.kkstudio.platform.persistence.test.PostgresSpringTestSupport;

import java.util.List;
import java.util.UUID;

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
            .map(ModelGroupMemberDTO::getModelName)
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
            .map(ModelGroupMemberDTO::getModelName)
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
        (ModelGroupDTO) modelService.toDto(owner, models.getById(owner, group.id()));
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
    assertEquals(reversed, models.listGroupMembers(owner, group.id()));

    var changed = new ModelGroupMemberDTO();
    changed.setModelName("renamed");
    changed.setVariant("safe");
    config.setMembers(List.of(changed, reversed.get(1)));
    update.setExpectedVersion(updated.getVersion() + 1);
    modelService.updateModel(owner, group.name(), update);
    assertEquals(config.getMembers(), models.listGroupMembers(owner, group.id()));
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
