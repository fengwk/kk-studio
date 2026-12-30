package fun.fengwk.kkstudio.web.events;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

/** Runs one ChatSpace scenario in its own JUnit temporary directory and browser process. */
final class ChatSpaceBrowser {
  private ChatSpaceBrowser() {}

  static void run(Path work, ObjectMapper mapper, String scenario, Object config) throws Exception {
    Path studio = configured("studio-dist");
    Path node = configured("node");
    Path playwright = configured("playwright-module");
    assertTrue(Files.isRegularFile(studio.resolve("index.html")), "built Studio index is missing");
    assertTrue(Files.isExecutable(node), "Node executable is missing");
    assertTrue(Files.exists(playwright), "Playwright module is missing");

    copyScript(work, "chat-space-browser.mjs");
    Path script = copyScript(work, scenario);
    Path log = work.resolve("browser-stages.log");
    var command =
        new ProcessBuilder(node.toString(), script.toString(), playwright.toString())
            .directory(work.toFile())
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .redirectOutput(log.toFile());
    var env = command.environment();
    env.put("TMPDIR", work.toString());
    env.put("TMP", work.toString());
    env.put("TEMP", work.toString());
    env.remove("DEBUG");
    env.remove("PWDEBUG");
    env.remove("NODE_OPTIONS");
    var process = command.start();
    try {
      // Synthetic session cookies travel only on stdin, never in the command line or diagnostics.
      try (var in = process.getOutputStream()) {
        mapper.writeValue(in, config);
      }
      if (!process.waitFor(95, TimeUnit.SECONDS)) {
        fail("browser timed out at " + browserStatus(log));
      }
      String status = browserStatus(log);
      assertEquals(0, process.exitValue(), "browser failed at " + status);
      assertEquals("done", status);
    } finally {
      if (process.isAlive()) {
        process.descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
      }
    }
  }

  private static Path copyScript(Path work, String name) throws IOException {
    Path script = work.resolve(name);
    try (var in = ChatSpaceBrowser.class.getResourceAsStream(name)) {
      assertNotNull(in, "browser acceptance resource is missing: " + name);
      Files.copy(in, script);
    }
    return script;
  }

  private static Path configured(String name) {
    String property = "kk-studio.it.ide." + name;
    String value = System.getProperty(property);
    assertNotNull(value, "missing -D" + property);
    assertTrue(!value.isBlank(), "empty -D" + property);
    return Path.of(value).toAbsolutePath().normalize();
  }

  private static String browserStatus(Path log) throws IOException {
    String stage = "startup";
    String failure = "";
    for (String line : Files.readAllLines(log)) {
      if (line.matches("stage [a-z-]+")) {
        stage = line.substring(6);
      } else if (line.matches(
          "failure (Error|TimeoutError|AssertionError|TypeError|SyntaxError) (scenario|support) [0-9]+:[0-9]+")) {
        failure = " (" + line.substring(8) + ")";
      }
    }
    return stage + failure;
  }
}
