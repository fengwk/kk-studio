package fun.fengwk.kkstudio.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

import fun.fengwk.kkstudio.platform.harness.tool.permission.ToolSettings;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsTestFixture;
import fun.fengwk.kkstudio.platform.settings.permission.PermissionAction;
import fun.fengwk.kkstudio.platform.settings.permission.PermissionRule;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

class E2eToolPermissionProfileTest {
  private static String readSql(InputStream stream) throws IOException {
    try (stream) {
      return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  @Test
  void closesSqlStreamsEvenOnReadFailure() throws IOException {
    InputStream valid = mock(InputStream.class);
    when(valid.readAllBytes()).thenReturn("sql".getBytes(StandardCharsets.UTF_8));
    assertEquals("sql", readSql(valid));
    verify(valid).close();
    InputStream broken = mock(InputStream.class);
    IOException failure = new IOException();
    when(broken.readAllBytes()).thenThrow(failure);
    assertSame(failure, assertThrows(IOException.class, () -> readSql(broken)));
    verify(broken).close();
  }

  /** 生产默认 permission 规则：write/edit/shell 各 {@code * -> ask}（read 保持不限制）。 */
  private static final List<PermissionRule> ASK_ALL =
      List.of(new PermissionRule("*", PermissionAction.ASK));

  private static final String DB_DEFAULT_RULES =
      "\"permission\":{\"shell\":[{\"action\":\"ask\",\"pattern\":\"*\"}]";
  private static final String E2E_READ_RULE = "\"read\":[{\"action\":\"ask\",\"pattern\":\"*\"}]";

  /**
   * 生产默认聚合保持 read 不受限：只有 write/edit/shell 进入 {@code * -> ask}。这由 {@code
   * PostgresqlSchemaSeedTest.baselineSystemSettingsRowDecodesToSafeDefaults} 守护与 {@code
   * V1__schema.sql} 默认行一致。
   */
  @Test
  void productionDefaultKeepsReadUnrestricted() {
    ToolSettings settings = new ToolSettings(SystemSettingsTestFixture.TOOL.permission());

    assertEquals(ASK_ALL, settings.rulesFor("write"));
    assertEquals(ASK_ALL, settings.rulesFor("edit"));
    assertEquals(ASK_ALL, settings.rulesFor("shell"));
    assertTrue(settings.rulesFor("read").isEmpty(), "production default must not restrict read");
  }

  /**
   * E2E profile 的 read 权限来自数据库 seed 的 system_setting 覆盖行（{@code db/seed/e2e/R__e2e_seed.sql}），
   * 而不是任何 profile 配置源；e2e 数据库应用该 seed 后 read/write/edit/shell 均为 {@code * -> ask}。
   */
  @Test
  void e2eDbSeedGrantsReadApproval() throws IOException {
    String seed = readSql(new ClassPathResource("db/seed/e2e/R__e2e_seed.sql").getInputStream());
    assertTrue(
        seed.contains("system_setting") && seed.contains(E2E_READ_RULE),
        "e2e seed must override the system_setting row and grant read -> ask");
  }

  /** V1 baseline 默认行保持 write/edit/shell 的 {@code * -> ask}（read 不在默认 permission 中）。 */
  @Test
  void v1BaselineKeepsReadUnrestricted() throws IOException {
    String baseline =
        readSql(new ClassPathResource("db/migration/V1__schema.sql").getInputStream());
    assertTrue(
        baseline.contains(DB_DEFAULT_RULES),
        "V1 default row must keep write/edit/shell ask with model-visible keys");
    assertTrue(baseline.contains("\"edit\":[{\"action\":\"ask\",\"pattern\":\"*\"}]"));
    assertTrue(baseline.contains("\"write\":[{\"action\":\"ask\",\"pattern\":\"*\"}]"));
    assertFalse(baseline.contains("\"read\""), "V1 default row must not add a read override");
  }
}
