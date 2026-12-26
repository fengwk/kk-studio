package fun.fengwk.kkstudio.plugin.opencli;

import lombok.extern.slf4j.Slf4j;

import fun.fengwk.kkstudio.plugin.opencli.OpenCliHubClient.Execution;
import fun.fengwk.kkstudio.plugin.opencli.OpenCliHubClient.ExecutionResource;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/** 等待 Hub 执行结束并读取产物。 */
@Slf4j
final class OpenCliExecutions {

  private static final Duration RETRY_DELAY = Duration.ofSeconds(5);
  private static final int MAX_WAIT_SECONDS = 120;

  private final OpenCliHubClient client;
  private final Clock clock;
  private final Sleeper sleeper;

  OpenCliExecutions(OpenCliHubClient client, Clock clock, Sleeper sleeper) {
    this.client = Objects.requireNonNull(client, "client");
    this.clock = Objects.requireNonNull(clock, "clock");
    this.sleeper = Objects.requireNonNull(sleeper, "sleeper");
  }

  /** 等待执行结束；读取没有副作用，暂时读不到时在时限内继续读取。 */
  Execution awaitTerminal(BooleanSupplier running, String executionId, Duration maxWait) {
    Instant deadline = clock.instant().plus(maxWait);
    int waitSeconds = 0;
    OpenCliHubException unreadable = null;
    while (true) {
      if (!running.getAsBoolean()) {
        throw new IllegalStateException("OpenCLI polling stopped");
      }
      try {
        Execution execution = client.getExecution(executionId, waitSeconds);
        if (execution.status().terminal()) {
          return execution;
        }
        unreadable = null;
      } catch (OpenCliHubException failure) {
        if (!worthReadingAgain(failure)) {
          throw failure;
        }
        if (unreadable == null) {
          log.warn("OpenCLI execution could not be read, trying again kind={}", failure.kind());
        }
        unreadable = failure;
      }
      Duration remaining = Duration.between(clock.instant(), deadline);
      if (!remaining.isPositive()) {
        if (unreadable != null) {
          throw unreadable;
        }
        throw new OpenCliHubException(
            OpenCliHubException.Kind.INDETERMINATE, "OpenCLI execution did not finish in time");
      }
      if (unreadable == null) {
        waitSeconds = Math.clamp(remaining.toSeconds(), 1, MAX_WAIT_SECONDS);
      } else {
        waitSeconds = 0;
        sleep(remaining.compareTo(RETRY_DELAY) < 0 ? remaining : RETRY_DELAY);
      }
    }
  }

  /** 失败可能只是暂时的；凭据失效、4xx 与协议错误再读一次也不会改变。 */
  private static boolean worthReadingAgain(OpenCliHubException failure) {
    return switch (failure.kind()) {
      case UNREACHABLE, HTTP_STATUS, INDETERMINATE -> true;
      case CREDENTIAL_UNAVAILABLE,
          DISABLED,
          DESTINATION_REJECTED,
          AUTH_REJECTED,
          HTTP_CLIENT_ERROR,
          PROTOCOL -> false;
    };
  }

  <T> T readResource(Function<InputStream, T> reader, ExecutionResource resource) {
    try (InputStream content = client.openResource(resource)) {
      return reader.apply(content);
    } catch (IOException failure) {
      // 原始 IOException 可能含 URI/path，只抛固定文案。
      throw new UncheckedIOException(new IOException("failed to close OpenCLI Hub resource"));
    }
  }

  void sleep(Duration interval) {
    try {
      sleeper.sleep(interval.toMillis());
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("OpenCLI polling was interrupted", interrupted);
    }
  }

  @FunctionalInterface
  interface Sleeper {
    void sleep(long millis) throws InterruptedException;
  }
}
