package fun.fengwk.kkstudio.platform.events;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;

/** Executes node-local post-commit work without inheriting the publisher's transaction. */
@Slf4j
@Component
public final class PostCommitDispatcher {
  private final ThreadPoolExecutor executor;

  public PostCommitDispatcher(@Qualifier("postCommitExecutor") ThreadPoolExecutor executor) {
    this.executor = executor;
  }

  public void submit(String listener, Runnable action) {
    try {
      executor.execute(
          () -> {
            try {
              action.run();
            } catch (RuntimeException error) {
              log.error("Post-commit listener {} failed; not replayed", listener, error);
            }
          });
    } catch (RejectedExecutionException error) {
      log.error("Post-commit listener {} rejected; not replayed", listener, error);
    }
  }

  @PreDestroy
  void shutdown() {
    int dropped = executor.shutdownNow().size();
    if (dropped > 0) {
      log.warn(
          "Dropped {} queued post-commit listener invocations on shutdown; not replayed", dropped);
    }
  }
}
