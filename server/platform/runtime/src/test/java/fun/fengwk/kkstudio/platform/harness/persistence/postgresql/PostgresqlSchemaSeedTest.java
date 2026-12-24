package fun.fengwk.kkstudio.platform.harness.persistence.postgresql;

import static fun.fengwk.kkstudio.platform.harness.persistence.postgresql.PostgresSchemaSupport.applyCanvasTestDatabase;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.platform.settings.SystemSettings;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsCodec;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsTestFixture;
import fun.fengwk.kkstudio.platform.settings.permission.PermissionAction;
import fun.fengwk.kkstudio.platform.settings.permission.PermissionRule;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/** 验证 dev 与 e2e seed 都具备幂等性，并且 e2e seed 永不存储真实凭据。重新执行不能改变确定性列的行内容。 */
class PostgresqlSchemaSeedTest extends PostgresSchemaSupport {

  private static final ObjectMapper OBJECT_MAPPER = JsonMapper.builder().build();
  private static final String VERSIONED_MIGRATIONS = "1";

  @BeforeEach
  void setup() throws Exception {
    try (Connection conn = newConnection()) {
      resetDatabase(conn);
      applyBaseline(conn);
    }
  }

  @Test
  void fixtureSeedIsIdempotentAndStable() throws Exception {
    applyAndAssertFixtureSeed();
    // 快照确定性列。
    String fixtureFingerprintBefore = fixtureSeedFingerprint();
    long maxVersionBefore = maxVersionAcrossAgentTables();
    // 重新执行：行内容必须保持一致（无版本变化、无时间戳变化）。
    applyAndAssertFixtureSeed();
    assertEquals(
        fixtureFingerprintBefore, fixtureSeedFingerprint(), "fixture seed must be idempotent");
    assertEquals(maxVersionBefore, maxVersionAcrossAgentTables(), "version must stay 0");
  }

  @Test
  void baselineSystemSettingsRowDecodesToSafeDefaults() throws Exception {
    // baseline 只有默认 system_setting 行（id=1、version=0），且可严格解码为安全默认聚合。
    try (Connection conn = newConnection();
        Statement st = conn.createStatement()) {
      assertSingleLong(conn, "select count(*) from system_setting", 1L);
      assertSingleLong(conn, "select id from system_setting", 1L);
      assertSingleLong(conn, "select version from system_setting", 0L);
      try (ResultSet rs = st.executeQuery("select config from system_setting")) {
        assertTrue(rs.next(), "default row must exist");
        String configJson = rs.getString(1);
        // fresh-install 默认代理必须明确直连，required noProxyHosts 不能依靠运行期补齐。
        JsonNode backendNetwork = OBJECT_MAPPER.readTree(configJson).path("backendNetwork");
        assertTrue(backendNetwork.isObject());
        assertTrue(backendNetwork.path("proxyUrl").isMissingNode());
        assertEquals("localhost,127.*,::1", backendNetwork.path("noProxyHosts").asText());
        assertTrue(backendNetwork.path("allowedPrivateDestinations").isString());
        assertEquals("", backendNetwork.path("allowedPrivateDestinations").asText());
        assertEquals(
            SystemSettingsTestFixture.DEFAULT,
            new SystemSettingsCodec().decode(configJson),
            "default row must decode to the safe default aggregate");
      }
    }
  }

  @Test
  void e2eSeedStoresNoCredentialsAndIsIdempotent() throws Exception {
    try (Connection conn = newConnection()) {
      applyE2eDatabase(conn);
      assertE2eSeedContent(conn);
      assertRepeatableMigrationRecorded(conn, "e2e seed");
      // 重新运行 profile migration，并断言确定性列不发生变化。
      String before = e2eFingerprint();
      applyE2eDatabase(conn);
      assertEquals(before, e2eFingerprint(), "e2e seed must be idempotent");
      assertE2eSeedContent(conn);
      assertRepeatableMigrationRecorded(conn, "e2e seed");
    }
    // 播种后，同一用户仍能用新 UUID 创建自己的 Provider。
    try (Connection conn = newConnection();
        Statement st = conn.createStatement()) {
      assertEquals(
          1,
          st.executeUpdate(
              "insert into provider (id, owner_user_id, name, kind)"
                  + " select gen_random_uuid(), id, 'post-seed-provider', 'openai'"
                  + " from studio_user where username = 'kkstudio'"));
    }
  }

  @Test
  void e2eSeedCatalogAndMiniMaxCredentialTargetsAreDeterministic() throws Exception {
    try (Connection conn = newConnection()) {
      applyE2eDatabase(conn);
      try (Statement st = conn.createStatement()) {
        assertEquals(
            "anthropic:anthropic,deepseek:openai,google:google,minimax:openai_responses,"
                + "minimax-anthropic:anthropic,openai:openai_responses,xai:openai_responses,"
                + "zai:openai",
            singleString(
                st, "select string_agg(name || ':' || kind, ',' order by name)" + " from provider"),
            "the complete E2E seed catalog must retain its deterministic provider names");
        assertEquals(
            "minimax:openai_responses",
            singleString(st, "select name || ':' || kind from provider where name = 'minimax'"),
            "the MiniMax credential synchronizer targets the minimax provider name");
        assertEquals(
            "minimax-anthropic:anthropic",
            singleString(
                st,
                "select name || ':' || kind from provider" + " where name = 'minimax-anthropic'"),
            "the real E2E credential synchronizer targets the minimax-anthropic provider name");
        // 所有 Provider 都携带超时列且不覆盖重试名单；缓存和原生 thinking 由 variant 定义。
        assertSingleLong(
            conn,
            "select count(*) from provider"
                + " where model_call_timeout_millis is distinct from 1800000"
                + " or model_call_idle_timeout_millis is distinct from 120000"
                + " or http_retry_status_codes is not null",
            0L);
        assertEquals(
            "claude-fable-5-dd-3M-xaMiniM",
            singleString(
                st,
                "select m.upstream_model_id from model m"
                    + " join provider p on p.owner_user_id = m.owner_user_id"
                    + " and p.id = m.provider_id"
                    + " where p.name = 'minimax-anthropic' and m.name = 'MiniMax-M3'"),
            "minimax-anthropic/MiniMax-M3 must carry its real upstream wire model identity");
        assertEquals(
            "minimax/MiniMax-M3-Responses,minimax-anthropic/MiniMax-M3",
            singleString(
                st,
                "select string_agg(p.name || '/' || m.name, ',' order by p.name, m.name)"
                    + " from model m join provider p on p.owner_user_id = m.owner_user_id"
                    + " and p.id = m.provider_id where m.name <> m.upstream_model_id"),
            "only the two MiniMax rows may differ between logical name and wire modelId");

        JsonNode geminiVariants =
            OBJECT_MAPPER.readTree(
                singleString(
                    st,
                    "select (m.config->'variants')::text from model m"
                        + " join provider p on p.owner_user_id = m.owner_user_id"
                        + " and p.id = m.provider_id"
                        + " where p.name = 'google' and m.name = 'gemini-3.8-flash'"));
        JsonNode minimalVariant = null;
        for (JsonNode v : geminiVariants) {
          if ("minimal".equals(v.path("id").asText())) {
            minimalVariant = v;
            break;
          }
        }
        assertNotNull(minimalVariant, "gemini-3.8-flash must carry minimal variant");
        assertEquals(
            "low",
            minimalVariant.path("reasoningEffort").asText(),
            "gemini-3.8-flash logical minimal variant must emit wire low");
      }
    }
  }

  /** e2e 数据库的 system_setting 覆盖行必须把 read 提升到 {@code * -> ask}（V1 默认行不限制 read）。 */
  @Test
  void e2eSeedSystemSettingGrantsReadApproval() throws Exception {
    try (Connection conn = newConnection()) {
      applyE2eDatabase(conn);
      try (Statement st = conn.createStatement();
          ResultSet rs = st.executeQuery("select config from system_setting where id = 1")) {
        assertTrue(rs.next(), "e2e database must carry the system_setting row");
        SystemSettings settings = new SystemSettingsCodec().decode(rs.getString(1));
        assertEquals(SystemSettingsTestFixture.BACKEND_NETWORK, settings.backendNetwork());
        assertEquals(
            List.of(new PermissionRule("*", PermissionAction.ASK)),
            settings.tool().permission().get("read"),
            "e2e seed must grant read -> ask in the effective DB settings");
      }
    }
  }

  @Test
  void canvasTestSeedEnablesOnlyTheRequiredNonSecretRuntimeSettings() throws Exception {
    try (Connection conn = newConnection()) {
      applyCanvasTestDatabase(conn);
      SystemSettings settings;
      try (Statement st = conn.createStatement();
          ResultSet rs = st.executeQuery("select config from system_setting where id = 1")) {
        assertTrue(rs.next());
        settings = new SystemSettingsCodec().decode(rs.getString(1));
      }

      assertEquals(900L, settings.storageMedia().uploadExpiresSeconds());
      assertEquals(SystemSettingsTestFixture.BACKEND_NETWORK, settings.backendNetwork());
      assertRepeatableMigrationRecorded(conn, "canvas test seed");

      // 重新执行 canvas-test 迁移，断言 repeatable migration 二次运行幂等且设置保持正确。
      applyCanvasTestDatabase(conn);
      try (Statement st = conn.createStatement();
          ResultSet rs = st.executeQuery("select config from system_setting where id = 1")) {
        assertTrue(rs.next());
        SystemSettings reloaded = new SystemSettingsCodec().decode(rs.getString(1));
        assertEquals(
            settings, reloaded, "canvas test settings must remain identical after re-migration");
      }
    }
  }

  /** 验证从空库执行 Flyway bootstrap 时，各 profile 应用唯一 baseline 与对应 repeatable seeds。 */
  @Test
  void cleanSlateBootstrapAcrossAllProfiles() throws Exception {
    // 1. 空库 bootstrap 测试 fixture
    try (Connection conn = newConnection()) {
      resetDatabase(conn);
      applyFixtureDatabase(conn);
      assertSingleLong(
          conn,
          "select count(*) from flyway_schema_history where version = '1' and success = true",
          1L);
      assertRepeatableMigrationRecorded(conn, "fixture seed");
      assertSingleString(
          conn,
          "select string_agg(version, ',' order by installed_rank)"
              + " from flyway_schema_history where version is not null",
          VERSIONED_MIGRATIONS);
      assertFixtureSeedPresent(conn);
    }

    // 2. 空库 bootstrap e2e profile
    try (Connection conn = newConnection()) {
      resetDatabase(conn);
      applyE2eDatabase(conn);
      assertSingleLong(
          conn,
          "select count(*) from flyway_schema_history where version = '1' and success = true",
          1L);
      assertRepeatableMigrationRecorded(conn, "e2e seed");
      assertSingleString(
          conn,
          "select string_agg(version, ',' order by installed_rank)"
              + " from flyway_schema_history where version is not null",
          VERSIONED_MIGRATIONS);
      assertE2eSeedContent(conn);
    }

    // 3. 空库 bootstrap canvas-test profile：只有 canvas-test 设置，不预置任何 Catalog
    try (Connection conn = newConnection()) {
      resetDatabase(conn);
      applyCanvasTestDatabase(conn);
      assertSingleLong(
          conn,
          "select count(*) from flyway_schema_history where version = '1' and success = true",
          1L);
      assertRepeatableMigrationRecorded(conn, "canvas test seed");
      assertSingleString(
          conn,
          "select string_agg(version, ',' order by installed_rank)"
              + " from flyway_schema_history where version is not null",
          VERSIONED_MIGRATIONS);
      assertSingleLong(conn, "select count(*) from provider", 0L);
      assertSingleLong(conn, "select count(*) from system_setting where id = 1", 1L);
    }
  }

  /** 验证 checksum 变化后 Flyway 重跑 seed、恢复 seed 管理的行，同时保留用户新增的模型。 */
  @Test
  void repeatableMigrationRestoresSeedRowsAndPreservesUserRows() throws Exception {
    Path tempDir = Files.createTempDirectory("flyway-repeatable-replay-test");
    try {
      Path migrationDir = Files.createDirectories(tempDir.resolve("migration"));
      Path seedDir = Files.createDirectories(tempDir.resolve("seed"));

      String v1Content = readResource("db/migration/V1__schema.sql");
      String rDevContent = readResource("db/seed/fixture/R__fixture_seed.sql");

      Path v1File = migrationDir.resolve("V1__schema.sql");
      Path rDevFile = seedDir.resolve("R__fixture_seed.sql");
      Files.writeString(v1File, v1Content, StandardCharsets.UTF_8);
      Files.writeString(rDevFile, rDevContent, StandardCharsets.UTF_8);

      String migrationLoc = "filesystem:" + migrationDir.toAbsolutePath();
      String seedLoc = "filesystem:" + seedDir.toAbsolutePath();

      try (Connection conn = newConnection()) {
        resetDatabase(conn);

        // 1. 首次 migrate：应用唯一 V1 baseline 与初始 R__fixture_seed
        migrate(conn, migrationLoc, seedLoc);
        assertSingleLong(
            conn,
            "select count(*) from flyway_schema_history where version = '1' and success = true",
            1L);
        assertSingleLong(
            conn,
            "select count(*) from flyway_schema_history where version is null and description ="
                + " 'fixture seed' and success = true",
            1L);
        assertFixtureSeedPresent(conn);

        // 2. 人为篡改 seed 管理的行，并为同一 Provider 插入测试用户模型。
        try (Statement st = conn.createStatement()) {
          st.executeUpdate("update provider set credential = 'tampered-key' where name = 'stub'");
          st.executeUpdate(
              "update agent set system_prompt = 'tampered-prompt' where name ="
                  + " 'default-assistant'");
          st.executeUpdate(
              "insert into model"
                  + " (id, owner_user_id, name, kind, provider_id, upstream_model_id, description, config) "
                  + "values (md5('kkstudio:test:user-stub-model')::uuid,"
                  + " '00000000-0000-0000-0000-000000000001', 'user-stub-model', 'MODEL',"
                  + " md5('kkstudio:fixture:provider:stub')::uuid, 'stub-wire-extra',"
                  + " 'user model', '{}'::jsonb)");
        }
        assertSingleLong(
            conn,
            "select count(*) from provider where name = 'stub' and credential ="
                + " 'tampered-key'",
            1L);

        // 3. 修改 R__fixture_seed.sql 内容，触发 checksum 变化
        String updatedRDevContent =
            rDevContent + "\n-- modified checksum for repeatable migration replay verification\n";
        Files.writeString(rDevFile, updatedRDevContent, StandardCharsets.UTF_8);

        // 4. 再次执行 migrate：Flyway 必须识别 checksum 变化并重跑 repeatable seed
        migrate(conn, migrationLoc, seedLoc);

        // 5. 断言产生了第二次 repeatable fixture seed 执行记录
        assertSingleLong(
            conn,
            "select count(*) from flyway_schema_history where version is null and description ="
                + " 'fixture seed' and success = true",
            2L);

        // 6. seed 管理的行恢复，用户模型不被删除。
        assertFixtureSeedPresent(conn);
        try (Statement st = conn.createStatement()) {
          assertEquals(
              "You are the local acceptance stub assistant for kk-studio.",
              singleString(st, "select system_prompt from agent where name = 'default-assistant'"));
        }
        assertSingleLong(
            conn,
            "select count(*) from model where id = md5('kkstudio:test:user-stub-model')::uuid",
            1L);
      }
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void deleteRecursively(Path root) throws IOException {
    if (Files.exists(root)) {
      Files.walkFileTree(
          root,
          new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs)
                throws IOException {
              Files.delete(file);
              return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException exc)
                throws IOException {
              Files.delete(dir);
              return FileVisitResult.CONTINUE;
            }
          });
    }
  }

  private static void applyAndAssertFixtureSeed() throws Exception {
    try (Connection conn = newConnection()) {
      applyFixtureDatabase(conn);
      assertFixtureSeedPresent(conn);
      assertRepeatableMigrationRecorded(conn, "fixture seed");
    }
  }

  private static void assertFixtureSeedPresent(Connection conn) throws Exception {
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("select count(*) from provider where name = 'stub'")) {
      assertTrue(rs.next());
      assertEquals(1L, rs.getLong(1));
    }
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("select credential from provider where name = 'stub'")) {
      assertTrue(rs.next());
      assertEquals("stub-key", rs.getString(1));
    }
    try (Statement st = conn.createStatement();
        ResultSet rs =
            st.executeQuery("select count(*) from model where name = 'acceptance-stub'")) {
      assertTrue(rs.next());
      assertEquals(1L, rs.getLong(1));
    }
    try (Statement st = conn.createStatement();
        ResultSet rs =
            st.executeQuery("select count(*) from agent where name = 'default-assistant'")) {
      assertTrue(rs.next());
      assertEquals(1L, rs.getLong(1));
    }
  }

  private static void assertE2eSeedContent(Connection conn) throws Exception {
    try (Statement st = conn.createStatement();
        ResultSet rs =
            st.executeQuery("select count(*) from provider where credential is not null")) {
      assertTrue(rs.next());
      assertEquals(
          0L,
          rs.getLong(1),
          "no e2e provider may carry a credential; a real secret must never be checked in");
    }
    assertSingleCount(conn, "provider", 8L);
    assertSingleCount(conn, "model", 21L);
    assertSingleCount(conn, "agent", 1L);
    try (Statement st = conn.createStatement()) {
      assertEquals(
          "minimax:MiniMax-M2.7:MODEL:high",
          singleString(
              st,
              "select p.name || ':' || m.name || ':' || m.kind || ':' || (a.config ->> 'variant')"
                  + " from agent a"
                  + " join model m on m.owner_user_id = a.owner_user_id and m.id = a.default_model_id"
                  + " join provider p on p.owner_user_id = m.owner_user_id and p.id = m.provider_id"
                  + " where a.name = 'default-assistant' and a.driver = 'builtin'"),
          "the default E2E agent must use its owner's minimax MODEL with the high variant");
    }
    assertPiModelCatalog(conn);
  }

  private static void assertPiModelCatalog(Connection conn) throws Exception {
    try (InputStream input =
            Objects.requireNonNull(
                PostgresqlSchemaSeedTest.class.getResourceAsStream("pi-model-catalog.json"));
        InputStream variantInput =
            Objects.requireNonNull(
                PostgresqlSchemaSeedTest.class.getResourceAsStream("e2e-model-variants.json"));
        Statement st = conn.createStatement()) {
      JsonNode expected = OBJECT_MAPPER.readTree(input);
      JsonNode variants = OBJECT_MAPPER.readTree(variantInput);
      assertEquals(
          expected.size(), variants.size(), "every model must have an expected variant list");
      for (JsonNode model : expected) {
        JsonNode modelVariants = variants.path(model.path("name").asText());
        assertTrue(modelVariants.isArray(), "model variant expectation must be present");
        ((ObjectNode) model.path("config")).set("variants", modelVariants);
      }
      JsonNode actual =
          OBJECT_MAPPER.readTree(
              singleString(
                  st,
                  "select jsonb_agg(jsonb_build_object("
                      + "'provider', p.name,"
                      + "'name', m.name,"
                      + "'modelId', m.upstream_model_id,"
                      + "'description', m.description,"
                      + "'config', m.config"
                      + ") order by p.name, m.name)::text"
                      + " from model m"
                      + " join provider p on p.owner_user_id = m.owner_user_id"
                      + " and p.id = m.provider_id"
                      + " where m.kind = 'MODEL'"));
      assertEquals(
          canonicalModels(expected),
          canonicalModels(actual),
          "E2E models must match the effective Pi catalog (with target paid-real models reconciled to Pi 0.85.1)");
    }
  }

  private static JsonNode canonicalModels(JsonNode models) {
    ArrayList<JsonNode> sorted = new ArrayList<>();
    models.forEach(sorted::add);
    sorted.sort(
        Comparator.comparing(
            model -> model.path("provider").asText() + "/" + model.path("name").asText()));
    ArrayNode canonical = OBJECT_MAPPER.createArrayNode();
    sorted.forEach(canonical::add);
    return canonical;
  }

  private static void assertSingleCount(Connection conn, String table, long expected)
      throws Exception {
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("select count(*) from " + table)) {
      assertTrue(rs.next());
      assertEquals(expected, rs.getLong(1), () -> table + " row count mismatch");
    }
  }

  private static String fixtureSeedFingerprint() throws Exception {
    // 把 fixture seed 拥有的所有行的确定性列值拼接在一起。
    StringBuilder sb = new StringBuilder();
    try (Connection conn = newConnection();
        Statement st = conn.createStatement()) {
      sb.append(
          singleString(
              st,
              "select string_agg(name || '|' || kind || '|' || coalesce(credential,''),"
                  + " ';' order by name) from provider"));
      sb.append('|');
      sb.append(
          singleString(
              st,
              "select string_agg(p.name || '/' || m.name || '|' || m.version,"
                  + " ';' order by p.name, m.name) from model m"
                  + " join provider p on p.owner_user_id = m.owner_user_id"
                  + " and p.id = m.provider_id"));
      sb.append('|');
      sb.append(
          singleString(
              st,
              "select string_agg(name || '|' || coalesce(system_prompt, ''), ';' order by name)"
                  + " from agent"));
    }
    return sb.toString();
  }

  private static long maxVersionAcrossAgentTables() throws Exception {
    long max = 0L;
    try (Connection conn = newConnection();
        Statement st = conn.createStatement();
        ResultSet rs =
            st.executeQuery(
                "select greatest("
                    + "(select coalesce(max(version), 0) from provider),"
                    + "(select coalesce(max(version), 0) from model),"
                    + "(select coalesce(max(version), 0) from agent))")) {
      assertTrue(rs.next());
      max = rs.getLong(1);
    }
    return max;
  }

  private static String e2eFingerprint() throws Exception {
    StringBuilder sb = new StringBuilder();
    try (Connection conn = newConnection();
        Statement st = conn.createStatement()) {
      sb.append(
          singleString(
              st,
              "select string_agg(name || '|' || kind || '|' ||"
                  + " coalesce(base_url, '') || '|' || coalesce(credential, '') || '|' ||"
                  + " version, ';' order by name) from provider"));
      sb.append('|');
      sb.append(
          singleString(
              st,
              "select string_agg(p.name || '/' || m.name || '|' || coalesce(m.description, '')"
                  + " || '|' || m.config::text || '|' || m.version,"
                  + " ';' order by p.name, m.name) from model m"
                  + " join provider p on p.owner_user_id = m.owner_user_id"
                  + " and p.id = m.provider_id"));
      sb.append('|');
      sb.append(
          singleString(
              st,
              "select string_agg(name || '|' || coalesce(system_prompt, ''), ';' order by name)"
                  + " from agent"));
    }
    return sb.toString();
  }

  private static String singleString(Statement st, String sql) throws Exception {
    try (ResultSet rs = st.executeQuery(sql)) {
      assertTrue(rs.next(), "no result for: " + sql);
      String value = rs.getString(1);
      assertNotNull(value, "string aggregate unexpectedly null for " + sql);
      return value;
    }
  }

  private static void assertSingleString(Connection conn, String sql, String expected)
      throws Exception {
    try (Statement st = conn.createStatement()) {
      assertEquals(expected, singleString(st, sql), sql);
    }
  }

  private static String readResource(String path) throws Exception {
    return new String(
        Objects.requireNonNull(
                PostgresqlSchemaSeedTest.class.getClassLoader().getResourceAsStream(path), path)
            .readAllBytes(),
        StandardCharsets.UTF_8);
  }

  private static void assertSingleLong(Connection conn, String sql, long expected)
      throws Exception {
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      assertTrue(rs.next());
      assertEquals(expected, rs.getLong(1), sql);
    }
  }

  private static void assertRepeatableMigrationRecorded(Connection conn, String description)
      throws Exception {
    assertSingleLong(
        conn,
        "select count(*) from flyway_schema_history"
            + " where version is null and description = '"
            + description
            + "' and success = true",
        1L);
  }
}
