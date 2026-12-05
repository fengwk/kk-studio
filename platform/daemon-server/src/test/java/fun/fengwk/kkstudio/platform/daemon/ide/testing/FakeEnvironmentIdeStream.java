package fun.fengwk.kkstudio.platform.daemon.ide.testing;

import fun.fengwk.kkstudio.platform.daemon.ide.EnvironmentIdeStream;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeStreamOpen;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonConnectionIdentity;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** In-process IDE stream bound to one daemon connection identity. */
public final class FakeEnvironmentIdeStream implements EnvironmentIdeStream {
  private final Object lock = new Object();
  private final DaemonConnectionIdentity identity;
  private final List<FakeIdeExchange> exchanges = new ArrayList<>();
  private boolean draining;
  private boolean disconnected;

  public FakeEnvironmentIdeStream(DaemonConnectionIdentity identity) {
    this.identity = Objects.requireNonNull(identity, "identity");
  }

  @Override
  public DaemonConnectionIdentity identity() {
    return identity;
  }

  @Override
  public FakeIdeExchange open(IdeStreamOpen request) {
    Objects.requireNonNull(request, "request");
    FakeIdeExchange exchange = new FakeIdeExchange(request, new FakeIdeDataStream());
    synchronized (lock) {
      if (disconnected || draining) {
        throw new IllegalStateException("IDE stream is not accepting opens");
      }
      exchanges.add(exchange);
    }
    return exchange;
  }

  public List<FakeIdeExchange> exchanges() {
    synchronized (lock) {
      return List.copyOf(exchanges);
    }
  }

  public void drain() {
    synchronized (lock) {
      draining = true;
    }
  }

  public void disconnect() {
    List<FakeIdeExchange> snapshot;
    synchronized (lock) {
      disconnected = true;
      draining = true;
      snapshot = List.copyOf(exchanges);
    }
    for (FakeIdeExchange exchange : snapshot) {
      exchange.failResponse(new IOException("IDE stream disconnected"));
    }
  }
}
