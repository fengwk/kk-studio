package fun.fengwk.kkstudio.platform.harness.tool.gateway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionHandle;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityTerminationCause;

import java.time.Duration;

/** {@link RemoteToolExecution#terminate} 对清理失败的日志与原始异常保留。 */
class RemoteToolExecutionTest {

  @Test
  void terminateWithoutOriginalFailureLogsExceptionTypeOnlyWarning() {
    RuntimeException cleanupFailure =
        new IllegalStateException("sensitive-cleanup-body-must-not-be-logged");
    EnvironmentCapabilityExecutionHandle handle = throwingHandle(cleanupFailure);

    Logger logger = (Logger) LoggerFactory.getLogger(RemoteToolExecution.class);
    Level previousLevel = logger.getLevel();
    boolean previousAdditivity = logger.isAdditive();
    ListAppender<ILoggingEvent> logs = new ListAppender<>();
    logs.setContext(logger.getLoggerContext());
    logs.start();
    logger.addAppender(logs);
    logger.setLevel(Level.WARN);
    logger.setAdditive(false);
    try {
      RemoteToolExecution.terminate(handle, EnvironmentCapabilityTerminationCause.CANCELLED, null);

      assertEquals(
          1, logs.list.size(), "cleanup failure without original exception must be logged");
      ILoggingEvent event = logs.list.getFirst();
      assertEquals(Level.WARN, event.getLevel());
      assertTrue(event.getFormattedMessage().contains("IllegalStateException"));
      assertFalse(
          event.getFormattedMessage().contains("sensitive-cleanup-body-must-not-be-logged"));
      assertNull(event.getThrowableProxy());
    } finally {
      logger.detachAppender(logs);
      logger.setLevel(previousLevel);
      logger.setAdditive(previousAdditivity);
    }
  }

  @Test
  void terminateWithOriginalFailureAddsSuppressedWithoutWarning() {
    IllegalStateException original = new IllegalStateException("original failure");
    RuntimeException cleanupFailure = new IllegalArgumentException("cleanup failure");
    EnvironmentCapabilityExecutionHandle handle = throwingHandle(cleanupFailure);

    Logger logger = (Logger) LoggerFactory.getLogger(RemoteToolExecution.class);
    Level previousLevel = logger.getLevel();
    boolean previousAdditivity = logger.isAdditive();
    ListAppender<ILoggingEvent> logs = new ListAppender<>();
    logs.setContext(logger.getLoggerContext());
    logs.start();
    logger.addAppender(logs);
    logger.setLevel(Level.WARN);
    logger.setAdditive(false);
    try {
      RemoteToolExecution.terminate(
          handle, EnvironmentCapabilityTerminationCause.CANCELLED, original);

      assertEquals(1, original.getSuppressed().length);
      assertEquals(cleanupFailure, original.getSuppressed()[0]);
      assertTrue(logs.list.isEmpty(), "attached cleanup failure must not also log a warning");
    } finally {
      logger.detachAppender(logs);
      logger.setLevel(previousLevel);
      logger.setAdditive(previousAdditivity);
    }
  }

  private static EnvironmentCapabilityExecutionHandle throwingHandle(RuntimeException failure) {
    return new EnvironmentCapabilityExecutionHandle() {
      @Override
      public void cancel() {}

      @Override
      public boolean isCancelled() {
        return false;
      }

      @Override
      public void terminate(EnvironmentCapabilityTerminationCause cause) {
        throw failure;
      }

      @Override
      public Duration terminalDeliveryGrace() {
        return Duration.ZERO;
      }
    };
  }
}
