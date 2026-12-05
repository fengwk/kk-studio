package fun.fengwk.kkstudio.platform.daemon.relay;

import fun.fengwk.kkstudio.mux.MuxSession;
import fun.fengwk.kkstudio.mux.MuxStream;
import fun.fengwk.kkstudio.platform.daemon.protocol.RelayRtcSignal;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.Daemon;

import java.io.IOException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/** Only live local connections are stored here. Lookup never routes to another node. */
public final class RelayConnections {
  private record Endpoint(
      MuxSession mux, BooleanSupplier ready, Predicate<RelayRtcSignal> signal) {}

  private final ConcurrentHashMap<Daemon, Endpoint> endpoints = new ConcurrentHashMap<>();

  public Runnable register(Daemon identity, MuxSession mux, BooleanSupplier ready) {
    return register(identity, mux, ready, ignored -> false);
  }

  public Runnable register(
      Daemon identity, MuxSession mux, BooleanSupplier ready, Predicate<RelayRtcSignal> signal) {
    var endpoint = new Endpoint(mux, ready, signal);
    endpoints.put(identity, endpoint);
    return () -> endpoints.remove(identity, endpoint);
  }

  public boolean isReady(Daemon target) {
    var endpoint = endpoints.get(target);
    return endpoint != null && endpoint.ready().getAsBoolean();
  }

  public boolean signal(Daemon target, RelayRtcSignal signal) {
    var endpoint = endpoints.get(target);
    return endpoint != null && endpoint.ready().getAsBoolean() && endpoint.signal().test(signal);
  }

  public MuxStream open(Daemon target, byte[] parameters) throws IOException {
    var endpoint = endpoints.get(target);
    return endpoint == null || !endpoint.ready().getAsBoolean()
        ? null
        : endpoint.mux().open("relay", 1, parameters);
  }

  @FunctionalInterface
  public interface Incoming {
    void serve(Daemon source, MuxStream stream);
  }
}
