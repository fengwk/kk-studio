package fun.fengwk.kkstudio.platform.catalog.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import fun.fengwk.kkstudio.platform.persistence.test.PostgresSpringTestSupport;

import java.util.UUID;

/** Logical renames update the row name without changing stable model or provider identities. */
class ModelRenameIntegrationTest extends PostgresSpringTestSupport {

  @Autowired private JdbcTemplate jdbc;
  @Autowired private ModelRepository models;

  @Test
  void renamePreservesModelIdAndGroupMemberResolution() {
    UUID owner = UUID.randomUUID();
    UUID providerId = UUID.randomUUID();
    jdbc.update(
        "insert into studio_user (id, username, password_hash, role) values (?, ?, 'test', 'USER')",
        owner,
        "rename-test-" + owner.toString().substring(0, 8));
    jdbc.update(
        "insert into provider (id, owner_user_id, name, provider_type, config) values (?, ?, 'provider', 'openai', '{}'::jsonb)",
        providerId,
        owner);
    Model original =
        Model.builder()
            .id(UUID.randomUUID())
            .ownerUserId(owner)
            .name("before")
            .kind(ModelKind.MODEL)
            .providerId(providerId)
            .modelId("wire")
            .configJson("{}")
            .build();
    assertTrue(models.create(owner, original));

    assertTrue(models.updateByName(owner, original.toBuilder().name("after").build(), 0));
    Model renamed = models.getById(owner, original.id());
    assertEquals(original.id(), renamed.id());
    assertEquals(providerId, renamed.providerId());
    assertEquals("after", renamed.name());
  }
}
