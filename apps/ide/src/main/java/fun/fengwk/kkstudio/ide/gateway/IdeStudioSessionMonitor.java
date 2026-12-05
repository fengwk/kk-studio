package fun.fengwk.kkstudio.ide.gateway;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.eclipse.jetty.io.Connection;
import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.platform.account.StudioAccountService;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** 定期校验已交接的 IDE 连接的 Studio 登录；登录凭据只留在入口节点内存中。 */
@Slf4j
@Component
@RequiredArgsConstructor
public class IdeStudioSessionMonitor {

  static final String LISTENER_ATTRIBUTE = IdeStudioSessionMonitor.class.getName() + ".listener";

  private final StudioAccountService accounts;
  private final ScheduledExecutorService scheduler =
      Executors.newSingleThreadScheduledExecutor(
          Thread.ofPlatform().daemon().name("ide-session-check").factory());
  private final ConcurrentHashMap<Connection, Login> active = new ConcurrentHashMap<>();

  @PostConstruct
  void start() {
    scheduler.scheduleWithFixedDelay(this::tick, 5, 5, TimeUnit.SECONDS);
  }

  @PreDestroy
  void stop() {
    scheduler.shutdownNow();
    active.clear();
  }

  Connection.Listener listener(String token, UUID userId) {
    Login login = new Login(token, userId);
    return new Connection.Listener() {
      @Override
      public void onOpened(Connection connection) {
        active.put(connection, login);
        // Endpoint close or monitor shutdown may race with Jetty's onOpen callback.
        if (scheduler.isShutdown() || !connection.getEndPoint().isOpen()) {
          active.remove(connection);
        }
      }

      @Override
      public void onClosed(Connection connection) {
        active.remove(connection);
      }
    };
  }

  void tick() {
    // Both successful and failed checks are shared only within this scan.
    Map<Login, Boolean> authenticated = new HashMap<>();
    active.forEach(
        (connection, login) -> {
          if (!authenticated.computeIfAbsent(login, this::isAuthenticated)) {
            connection.close();
          }
        });
  }

  private boolean isAuthenticated(Login login) {
    try {
      return accounts
          .authenticate(login.token())
          .filter(p -> login.userId().equals(p.userId()))
          .isPresent();
    } catch (RuntimeException ex) {
      // The exception may contain credentials; never log it.
      log.warn("Unable to revalidate an IDE connection; closing it");
      return false;
    }
  }

  private record Login(String token, UUID userId) {}
}
