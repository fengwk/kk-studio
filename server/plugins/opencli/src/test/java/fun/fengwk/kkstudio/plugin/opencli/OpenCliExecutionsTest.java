package fun.fengwk.kkstudio.plugin.opencli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.InOrder;

import fun.fengwk.kkstudio.plugin.opencli.OpenCliHubClient.Execution;
import fun.fengwk.kkstudio.plugin.opencli.OpenCliHubClient.ExecutionResource;
import fun.fengwk.kkstudio.plugin.opencli.OpenCliHubClient.ExecutionStatus;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.List;

/** 等待 Hub 执行与保存产物；时间由 {@link ManualClock} 推进。 */
class OpenCliExecutionsTest {

  private static final Execution RUNNING = execution(ExecutionStatus.RUNNING);
  private static final Execution SUCCEEDED = execution(ExecutionStatus.SUCCEEDED);

  private final ManualClock clock = new ManualClock();
  private final OpenCliHubClient client = mock(OpenCliHubClient.class);
  private final OpenCliExecutions executions = new OpenCliExecutions(client, clock, clock::sleep);

  /** 首次立即读取，之后由 Hub 保持长轮询，单次最多等待 120 秒且不超过剩余时限。 */
  @Test
  void waitsWithLongPollsWithinTheLimit() {
    when(client.getExecution("exec-1", 0)).thenReturn(RUNNING);
    when(client.getExecution("exec-1", 120))
        .thenAnswer(
            ignored -> {
              clock.sleep(120_000L);
              return RUNNING;
            });
    when(client.getExecution("exec-1", 60)).thenReturn(SUCCEEDED);

    assertSame(SUCCEEDED, executions.awaitTerminal(() -> true, "exec-1", Duration.ofMinutes(3)));

    InOrder reads = inOrder(client);
    reads.verify(client).getExecution("exec-1", 0);
    reads.verify(client).getExecution("exec-1", 120);
    reads.verify(client).getExecution("exec-1", 60);
    reads.verifyNoMoreInteractions();
  }

  @Test
  void reportsAnUnfinishedExecutionWhenTheLimitIsReached() {
    when(client.getExecution(anyString(), anyInt()))
        .thenAnswer(
            invocation -> {
              clock.sleep(invocation.<Integer>getArgument(1) * 1000L);
              return RUNNING;
            });

    OpenCliHubException error =
        assertThrows(
            OpenCliHubException.class,
            () -> executions.awaitTerminal(() -> true, "exec-1", Duration.ofMinutes(3)));

    assertEquals(OpenCliHubException.Kind.INDETERMINATE, error.kind());
    assertEquals("OpenCLI execution did not finish in time", error.getMessage());
    assertEquals(ManualClock.START.plusSeconds(180), clock.instant());
  }

  /** 连接失败、超时与 5xx 隔 5 秒再读一次；其余失败再读也不会改变，立即抛出。 */
  @ParameterizedTest
  @EnumSource(OpenCliHubException.Kind.class)
  void readsAgainOnlyAfterFailuresThatMayPass(OpenCliHubException.Kind kind) {
    OpenCliHubException failure = new OpenCliHubException(kind, "read failed");
    when(client.getExecution("exec-1", 0)).thenThrow(failure).thenReturn(SUCCEEDED);

    boolean mayPass =
        switch (kind) {
          case UNREACHABLE, HTTP_STATUS, INDETERMINATE -> true;
          case CREDENTIAL_UNAVAILABLE,
              DISABLED,
              DESTINATION_REJECTED,
              AUTH_REJECTED,
              HTTP_CLIENT_ERROR,
              PROTOCOL -> false;
        };
    if (mayPass) {
      assertSame(SUCCEEDED, executions.awaitTerminal(() -> true, "exec-1", Duration.ofMinutes(3)));
      assertEquals(ManualClock.START.plusSeconds(5), clock.instant());
    } else {
      assertSame(
          failure,
          assertThrows(
              OpenCliHubException.class,
              () -> executions.awaitTerminal(() -> true, "exec-1", Duration.ofMinutes(3))));
      verify(client).getExecution("exec-1", 0);
    }
  }

  /** 到时限仍读不到时抛出读取失败，而不是声称执行没有完成；重试不会越过时限。 */
  @Test
  void reportsTheReadFailureWhenTheLimitIsReachedWhileUnreadable() {
    OpenCliHubException failure =
        new OpenCliHubException(OpenCliHubException.Kind.INDETERMINATE, "connection reset");
    when(client.getExecution("exec-1", 0)).thenThrow(failure);

    assertSame(
        failure,
        assertThrows(
            OpenCliHubException.class,
            () -> executions.awaitTerminal(() -> true, "exec-1", Duration.ofSeconds(12))));

    verify(client, times(4)).getExecution("exec-1", 0);
    assertEquals(ManualClock.START.plusSeconds(12), clock.instant());
  }

  @Test
  void stopsWithoutReadingWhenTheRunIsNoLongerRunning() {

    IllegalStateException error =
        assertThrows(
            IllegalStateException.class,
            () -> executions.awaitTerminal(() -> false, "exec-1", Duration.ofMinutes(3)));

    assertEquals("OpenCLI polling stopped", error.getMessage());
    verifyNoInteractions(client);
  }

  @Test
  void interruptedSleepKeepsTheInterruptFlag() {
    OpenCliExecutions interrupted =
        new OpenCliExecutions(
            client,
            clock,
            ignored -> {
              throw new InterruptedException("stop");
            });

    IllegalStateException error =
        assertThrows(IllegalStateException.class, () -> interrupted.sleep(Duration.ofSeconds(1)));

    assertEquals("OpenCLI polling was interrupted", error.getMessage());
    assertTrue(Thread.interrupted());
  }

  /** 产物流由本方法关闭；关闭失败时只给固定文案，不串原始原因。 */
  @Test
  void readsTheResourceAndReportsAFixedMessageWhenItsStreamCannotBeClosed() {
    ExecutionResource resource =
        new ExecutionResource("image/png", 1L, null, "/api/resources/image.png");
    InputStream content = new ByteArrayInputStream(new byte[] {1});
    when(client.openResource(resource)).thenReturn(content);

    assertSame(content, executions.readResource(stream -> stream, resource));

    InputStream failing =
        new ByteArrayInputStream(new byte[] {1}) {
          @Override
          public void close() throws IOException {
            throw new IOException("private path");
          }
        };
    when(client.openResource(resource)).thenReturn(failing);
    UncheckedIOException error =
        assertThrows(
            UncheckedIOException.class, () -> executions.readResource(stream -> stream, resource));
    assertEquals("failed to close OpenCLI Hub resource", error.getCause().getMessage());
    assertNull(error.getCause().getCause());
  }

  private static Execution execution(ExecutionStatus status) {
    return new Execution("exec-1", status, "", List.of(), true);
  }
}
