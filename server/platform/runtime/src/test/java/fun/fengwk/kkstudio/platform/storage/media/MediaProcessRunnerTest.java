package fun.fengwk.kkstudio.platform.storage.media;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

class MediaProcessRunnerTest {

  @TempDir Path tempDir;

  /** 真实子进程超时后必须被强制终止，不能无限阻塞 finalize worker。 */
  @Test
  void timesOutLongRunningProcess() throws Exception {
    Path script = writeScript("slow", "echo $$\nexec sleep 5\n");
    Path stdout = tempDir.resolve("stdout");
    MediaProcessRunner runner = new MediaProcessRunner();
    try {
      IllegalStateException error =
          assertThrows(
              IllegalStateException.class,
              () ->
                  runner.run(
                      List.of(script.toString()),
                      stdout,
                      tempDir.resolve("stderr"),
                      Duration.ofMillis(100)));
      assertTrue(error.getMessage().contains("timed out"));
      long pid = Long.parseLong(Files.readString(stdout).strip());
      assertTrue(pid > 0);
      var process = ProcessHandle.of(pid);
      if (process.isPresent()) {
        process.get().onExit().get(1, TimeUnit.SECONDS);
      }
    } finally {
      if (Files.exists(stdout) && Files.size(stdout) > 0) {
        ProcessHandle.of(Long.parseLong(Files.readString(stdout).strip()))
            .filter(child -> child.parent().filter(ProcessHandle.current()::equals).isPresent())
            .ifPresent(ProcessHandle::destroyForcibly);
      }
    }
  }

  /** 非零退出必须携带有限错误文本并作为媒体参数错误返回。 */
  @Test
  void rejectsNonZeroExit() throws Exception {
    Path script = writeScript("fail", "echo expected-failure >&2\nexit 9\n");
    MediaProcessRunner runner = new MediaProcessRunner();

    IllegalArgumentException error =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                runner.run(
                    List.of(script.toString()),
                    tempDir.resolve("stdout"),
                    tempDir.resolve("stderr"),
                    Duration.ofSeconds(1)));
    assertTrue(error.getMessage().contains("expected-failure"));
  }

  private Path writeScript(String name, String body) throws Exception {
    Path script = tempDir.resolve(name);
    Files.writeString(script, "#!/bin/sh\n" + body);
    assertTrue(script.toFile().setExecutable(true));
    return script;
  }
}
