package fun.fengwk.kkstudio.platform.catalog.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import fun.fengwk.kkstudio.harness.builtin.driver.BuiltinExecution;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelGroupCooldowns;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupMemberDTO;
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

  @Autowired private HarnessStore harnessStore;

  /**
   * Membership order is relational, name changes preserve IDs, and cooldowns only match group
   * version.
   */
  @Test
  void persistsStableModelsOrderedMembersAndVersionedCooldowns() {
    UUID owner = createOwner();
    UUID providerId = createProvider(owner);
    Model first = createModel(owner, providerId, "first");
    UUID adminOwner = createOwner("ADMIN");
    assertNull(models.getById(adminOwner, first.id()));
    assertTrue(models.listAll(adminOwner).isEmpty());
    assertFalse(
        models.updateByName(
            adminOwner, first.toBuilder().ownerUserId(adminOwner).name("takeover").build(), 0));
    Model second = createModel(owner, providerId, "second");
    Model group = createGroup(owner, "fallback");

    models.replaceGroupMembers(
        owner, group.id(), List.of(second.id(), first.id()), List.of("safe", "fast"));
    assertEquals(
        List.of("second", "first"),
        models.listGroupMembers(owner, group.id()).stream()
            .map(ModelGroupMemberDTO::getModelName)
            .toList());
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

    assertTrue(
        models.updateByName(
            owner,
            group.toBuilder()
                .groupConfigJson("{\"fallbackStatusCodes\":[503],\"cooldownSeconds\":15}")
                .build(),
            0));
    harnessStore.transaction(
        tx -> {
          var cooldowns = tx.driverStorage(BuiltinExecution.DRIVER, ModelGroupCooldowns.class);
          assertFalse(cooldowns.isCooling(groupIdentity, 1, memberIdentity, "fast"));
          assertTrue(cooldowns.lock(groupIdentity, 0, memberIdentity, "fast").isEmpty());
          assertFalse(cooldowns.isCooling(groupIdentity, 1, memberIdentity, "fast"));
          return null;
        });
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

  private UUID createProvider(UUID ownerId) {
    UUID providerId = UUID.randomUUID();
    jdbc.update(
        "insert into provider (id, owner_user_id, name, provider_type, config) values (?, ?, 'provider', 'openai', '{}'::jsonb)",
        providerId,
        ownerId);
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
            .configJson("{}")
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
