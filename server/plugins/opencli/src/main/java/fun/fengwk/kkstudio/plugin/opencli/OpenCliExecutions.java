package fun.fengwk.kkstudio.plugin.opencli;

import lombok.extern.slf4j.Slf4j;

import fun.fengwk.kkstudio.canvas.function.CanvasFunctionExecutionContext;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionFrozenOutput;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionUnknownException;
import fun.fengwk.kkstudio.plugin.opencli.OpenCliHubClient.Execution;
import fun.fengwk.kkstudio.plugin.opencli.OpenCliHubClient.ExecutionResource;
import fun.fengwk.kkstudio.plugin.opencli.OpenCliHubClient.HubResourceStream;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** 等待 Hub 执行结束并保存它的产物。 */
@Slf4j
final class OpenCliExecutions {

  private static final Duration RETRY_DELAY = Duration.ofSeconds(5);
  private static final int MAX_WAIT_SECONDS = 120;

  private final OpenCliHubClient client;
  private final String product;
  private final Clock clock;
  private final Sleeper sleeper;

  OpenCliExecutions(OpenCliHubClient client, String product, Clock clock, Sleeper sleeper) {
    this.client = Objects.requireNonNull(client, "client");
    this.product = Objects.requireNonNull(product, "product");
    this.clock = Objects.requireNonNull(clock, "clock");
    this.sleeper = Objects.requireNonNull(sleeper, "sleeper");
  }

  /** 等待执行结束；读取没有副作用，暂时读不到时在时限内继续读取。 */
  Execution awaitTerminal(
      CanvasFunctionExecutionContext context, String executionId, Duration maxWait) {
    Instant deadline = clock.instant().plus(maxWait);
    int waitSeconds = 0;
    OpenCliHubException unreadable = null;
    while (true) {
      if (!context.isRunning()) {
        throw new IllegalStateException("Canvas Function run is no longer running");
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
          log.warn("{} execution could not be read, trying again kind={}", product, failure.kind());
        }
        unreadable = failure;
      }
      Duration remaining = Duration.between(clock.instant(), deadline);
      if (!remaining.isPositive()) {
        if (unreadable != null) {
          throw unreadable;
        }
        throw new CanvasFunctionUnknownException(
            product + " did not finish in time; resume to keep waiting");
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
  static boolean worthReadingAgain(OpenCliHubException failure) {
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

  UUID saveOutput(
      CanvasFunctionExecutionContext context,
      CanvasFunctionFrozenOutput output,
      ExecutionResource resource) {
    try (HubResourceStream stream = client.openResource(resource)) {
      return context.materializeOutput(output, stream.content());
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
      throw new IllegalStateException(product + " polling was interrupted", interrupted);
    }
  }

  @FunctionalInterface
  interface Sleeper {
    void sleep(long millis) throws InterruptedException;
  }
}
