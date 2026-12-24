package fun.fengwk.kkstudio.ide.gateway;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.daemon.ide.EnvironmentIdeStream.Exchange;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeStreamResponse;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentChangeNotifier;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/** Owner-side authorization deadline for both HTTP exchanges and upgraded connections. */
@Slf4j
@Component
final class IdeStreamAuthorization {
  private static final long REVIEW_INTERVAL = Duration.ofSeconds(5).toNanos();
  private static final long REVIEW_DEADLINE = Duration.ofSeconds(10).toNanos();

  private final NotificationBus notifications;
  private final LongSupplier now;
  private final ExecutorService checks = Executors.newVirtualThreadPerTaskExecutor();
  private final ScheduledExecutorService timer =
      Executors.newSingleThreadScheduledExecutor(
          Thread.ofPlatform().daemon().name("ide-stream-authorization").factory());
  private final Set<ProtectedExchange> active = ConcurrentHashMap.newKeySet();

  @Autowired
  IdeStreamAuthorization(NotificationBus notifications) {
    this(notifications, System::nanoTime);
  }

  IdeStreamAuthorization(NotificationBus notifications, LongSupplier now) {
    this.notifications = notifications;
    this.now = now;
  }

  @PostConstruct
  void start() {
    // Member removal and account disable can affect assets used by other users. Recheck all
    // IDE dependencies rather than guessing from the actor in the notification payload.
    notifications.subscribe("chat_space_access", payload -> recheckAll(), this::recheckAll);
    notifications.subscribe(
        EnvironmentChangeNotifier.DELETED_TOPIC,
        payload ->
            active.forEach(
                stream -> {
                  if (stream.environmentId.value().toString().equals(payload)) {
                    stream.review(true);
                  }
                }),
        this::recheckAll);
    timer.scheduleAtFixedRate(this::tick, 1, 1, TimeUnit.SECONDS);
  }

  @PreDestroy
  void stop() {
    timer.shutdownNow();
    checks.shutdownNow();
    active.forEach(ProtectedExchange::close);
  }

  Exchange protect(EnvironmentId environmentId, Exchange delegate, BooleanSupplier authorize) {
    var stream = new ProtectedExchange(environmentId, delegate, authorize);
    active.add(stream);
    // Cover a notification racing the initial authorization and stream registration.
    stream.review(true);
    return stream;
  }

  void tick() {
    active.forEach(stream -> stream.review(false));
  }

  private void recheckAll() {
    active.forEach(stream -> stream.review(true));
  }

  private final class ProtectedExchange implements Exchange {
    private final EnvironmentId environmentId;
    private final Exchange delegate;
    private final BooleanSupplier authorize;
    private long lastVerified = now.getAsLong();
    private boolean checking;
    private boolean hinted;
    private boolean closed;

    ProtectedExchange(EnvironmentId environmentId, Exchange delegate, BooleanSupplier authorize) {
      this.environmentId = environmentId;
      this.delegate = delegate;
      this.authorize = authorize;
    }

    void review(boolean hint) {
      synchronized (this) {
        if (closed) {
          return;
        }
        long elapsed = now.getAsLong() - lastVerified;
        if (!checks.isShutdown() && elapsed < REVIEW_DEADLINE) {
          hinted |= hint;
          if (checking || (!hinted && elapsed < REVIEW_INTERVAL)) {
            return;
          }
          checking = true;
          hinted = false;
          try {
            checks.execute(this::check);
            return;
          } catch (RejectedExecutionException shutdown) {
            // Shutdown raced registration or a recheck.
          }
        }
      }
      close();
    }

    private void check() {
      long started = now.getAsLong();
      boolean authorized;
      try {
        authorized = authorize.getAsBoolean();
      } catch (RuntimeException error) {
        // An unavailable authority must not extend the deadline; never log credentials.
        log.debug("Unable to revalidate an IDE stream");
        authorized = false;
      }
      boolean recheck;
      synchronized (this) {
        if (closed) {
          return;
        }
        if (authorized && now.getAsLong() - lastVerified < REVIEW_DEADLINE) {
          checking = false;
          lastVerified = started;
          recheck = hinted;
        } else {
          authorized = false;
          recheck = false;
        }
      }
      // review 与 close 可能关闭底层流，必须在监视器外调用。
      if (recheck) {
        review(true);
      } else if (!authorized) {
        close();
      }
    }

    @Override
    public IdeStreamResponse readResponse() throws IOException {
      return delegate.readResponse();
    }

    @Override
    public CompletionStage<ByteBuffer> read() {
      return delegate.read();
    }

    @Override
    public CompletionStage<Void> write(ByteBuffer source) {
      return delegate.write(source);
    }

    @Override
    public CompletionStage<Void> endOutput() {
      return delegate.endOutput();
    }

    @Override
    public void close() {
      synchronized (this) {
        if (closed) {
          return;
        }
        closed = true;
      }
      active.remove(this);
      delegate.close();
    }
  }
}
