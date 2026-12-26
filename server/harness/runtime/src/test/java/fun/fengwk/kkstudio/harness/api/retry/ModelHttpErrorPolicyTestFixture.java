package fun.fengwk.kkstudio.harness.api.retry;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 测试共享的默认 HTTP 重试策略；默认名单直接读 {@code V1__schema.sql} 的初始化行，不复制默认值。 */
public final class ModelHttpErrorPolicyTestFixture {

  private static final Pattern SEED_STATUS_CODES =
      Pattern.compile("\"modelHttpRetryStatusCodes\"\\s*:\\s*\\[([^]]*)\\]");

  public static final List<Integer> DEFAULT_RETRY_STATUS_CODES = readSeedStatusCodes();
  public static final ModelHttpErrorPolicy DEFAULT =
      new ModelHttpErrorPolicy(DEFAULT_RETRY_STATUS_CODES);

  private ModelHttpErrorPolicyTestFixture() {}

  private static List<Integer> readSeedStatusCodes() {
    String sql = readBaselineSql();
    Matcher matcher = SEED_STATUS_CODES.matcher(sql);
    if (!matcher.find()) {
      throw new IllegalStateException("V1__schema.sql is missing modelHttpRetryStatusCodes seed");
    }
    List<Integer> codes = new ArrayList<>();
    for (String part : matcher.group(1).split(",")) {
      String token = part.trim();
      if (!token.isEmpty()) {
        codes.add(Integer.parseInt(token));
      }
    }
    return List.copyOf(codes);
  }

  private static String readBaselineSql() {
    try (InputStream in =
        ModelHttpErrorPolicyTestFixture.class
            .getClassLoader()
            .getResourceAsStream("db/migration/V1__schema.sql")) {
      if (in != null) {
        return new String(in.readAllBytes(), StandardCharsets.UTF_8);
      }
      Path dir = Path.of("").toAbsolutePath();
      for (int i = 0; i < 5 && dir != null; i++, dir = dir.getParent()) {
        for (String relative :
            new String[] {
              "server/schema/src/main/resources/db/migration/V1__schema.sql",
              "schema/src/main/resources/db/migration/V1__schema.sql"
            }) {
          Path candidate = dir.resolve(relative);
          if (Files.isRegularFile(candidate)) {
            return Files.readString(candidate, StandardCharsets.UTF_8);
          }
        }
      }
      throw new IllegalStateException("V1__schema.sql not found on classpath or repository");
    } catch (IOException error) {
      throw new IllegalStateException("cannot read V1__schema.sql", error);
    }
  }
}
