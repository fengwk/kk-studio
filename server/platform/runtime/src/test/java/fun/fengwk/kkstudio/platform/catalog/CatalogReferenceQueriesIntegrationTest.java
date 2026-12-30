package fun.fengwk.kkstudio.platform.catalog;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.Driver;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;

import fun.fengwk.kkstudio.platform.account.TestIds;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRepository;
import fun.fengwk.kkstudio.platform.harness.persistence.postgresql.PostgresSchemaSupport;

import java.sql.Connection;
import java.sql.SQLException;

/** Owner-scoped catalog reference queries against the current V1 schema. */
class CatalogReferenceQueriesIntegrationTest {

  private JdbcClient fixture;
  private Long ownerId;
  private Long providerId;
  private Long modelId;

  @BeforeEach
  void setUp() throws SQLException {
    try (Connection connection = PostgresSchemaSupport.newConnection()) {
      PostgresSchemaSupport.resetDatabase(connection);
      PostgresSchemaSupport.applyBaseline(connection);
    }
    SimpleDriverDataSource dataSource =
        new SimpleDriverDataSource(
            new Driver(),
            PostgresSchemaSupport.POSTGRES.getJdbcUrl(),
            PostgresSchemaSupport.POSTGRES.getUsername(),
            PostgresSchemaSupport.POSTGRES.getPassword());
    fixture = JdbcClient.create(dataSource);
    ownerId = TestIds.next();
    providerId = TestIds.next();
    modelId = TestIds.next();
    fixture
        .sql(
            "insert into studio_user (id, username, password_hash, role) values (:id, :username, 'test', 'USER')")
        .param("id", ownerId)
        .param("username", "catalog-query-" + ownerId.toString().substring(0, 8))
        .update();
  }

  @Test
  void existenceChecksAreScopedToTheModelOwnerAndNormalizedReferences() {
    Long unusedProviderId = TestIds.next();
    Long groupId = TestIds.next();
    Long agentId = TestIds.next();
    insertProvider(providerId, "provider");
    insertProvider(unusedProviderId, "unused-provider");
    insertModel(modelId, "member", "MODEL", providerId, "wire-member", "{}", null);
    insertModel(groupId, "group", "GROUP", null, null, null, "{\"cooldownSeconds\":0}");
    fixture
        .sql(
            "insert into model_group_member (group_model_id, position, owner_user_id, member_model_id, variant) values (:group, 0, :owner, :member, 'fast')")
        .param("group", groupId)
        .param("owner", ownerId)
        .param("member", modelId)
        .update();
    fixture
        .sql(
            "insert into agent (id, owner_user_id, name, driver, default_model_id, system_prompt, variant) values (:id, :owner, 'builtin-agent', 'builtin', :model, '', 'default')")
        .param("id", agentId)
        .param("owner", ownerId)
        .param("model", modelId)
        .update();

    ModelRepository models = new ModelRepository(fixture);
    assertTrue(
        models.listByProvider(ownerId, providerId).stream()
            .anyMatch(model -> model.id().equals(modelId)));
    assertTrue(models.listByProvider(ownerId, unusedProviderId).isEmpty());
    assertTrue(models.hasGroupsReferencing(ownerId, modelId));
    assertFalse(models.hasGroupsReferencing(ownerId, TestIds.next()));
    assertTrue(models.hasVariantReferences(ownerId, modelId, "fast"));
    assertTrue(models.hasVariantReferences(ownerId, modelId, "default"));
    assertFalse(models.hasVariantReferences(ownerId, modelId, "missing"));
    assertTrue(models.hasAgents(ownerId, modelId));
    assertFalse(models.hasAgents(ownerId, TestIds.next()));
    assertTrue(models.listByProvider(TestIds.next(), providerId).isEmpty());
  }

  private void insertProvider(Long id, String name) {
    fixture
        .sql(
            "insert into provider (id, owner_user_id, name, kind) values (:id, :owner, :name, 'openai')")
        .param("id", id)
        .param("owner", ownerId)
        .param("name", name)
        .update();
  }

  private void insertModel(
      Long id,
      String name,
      String kind,
      Long provider,
      String modelId,
      String config,
      String groupConfig) {
    fixture
        .sql(
            "insert into model (id, owner_user_id, name, kind, provider_id, upstream_model_id, config) values (:id, :owner, :name, :kind, :provider, :modelId, cast(:config as jsonb))")
        .param("id", id)
        .param("owner", ownerId)
        .param("name", name)
        .param("kind", kind)
        .param("provider", provider)
        .param("modelId", modelId)
        .param("config", "GROUP".equals(kind) ? groupConfig : config)
        .update();
  }
}
