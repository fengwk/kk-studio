package fun.fengwk.kkstudio.platform.harness.read;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.platform.storage.ReadDeadline;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

class SharedReadWindowTest {
  @Test
  void sharedWindows() throws Exception {
    Path root = Path.of("").toAbsolutePath();
    while (!Files.isDirectory(root.resolve("environment/internal/coding/testdata"))) {
      root = root.getParent();
      assertNotNull(root);
    }
    var fixture =
        new JsonMapper()
            .readTree(
                Files.readString(
                    root.resolve("environment/internal/coding/testdata/read-windows.json")));
    for (var c : fixture.get("cases")) {
      String input = c.get("unit").asText().repeat(c.get("count").asInt());
      Integer limit = c.get("limit").asInt() == 0 ? null : c.get("limit").asInt();
      String error = c.get("error").asText();
      if (!error.isEmpty()) {
        assertEquals(
            error,
            assertThrows(
                    PlatformReadException.class,
                    () -> format(input, limit, c.get("column").asInt()))
                .getMessage());
        continue;
      }
      String result = format(input, limit, c.get("column").asInt());
      assertEquals(c.get("expectedJava").asText(), result, c.get("name").asText());
      List<String> actual = new ArrayList<>();
      result
          .lines()
          .filter(line -> line.matches(" *[0-9]+\\|.*"))
          .forEach(line -> actual.add(line.substring(line.indexOf('|') + 1)));
      List<String> expected = new ArrayList<>();
      c.get("body").forEach(line -> expected.add(line.asText()));
      assertEquals(expected, actual, c.get("name").asText());
      int next = c.get("nextLine").asInt();
      assertEquals(next > 0, result.contains("truncated: yes"));
      if (next > 0) {
        assertTrue(result.contains("next: " + next + ":" + c.get("nextColumn").asInt()));
      }
    }
  }

  private static String format(String input, Integer limit, int column) {
    return TextReadWindow.format(
        new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)),
        1,
        limit,
        column,
        "p",
        "unsupported",
        ReadDeadline.after(Duration.ofSeconds(10)));
  }
}
