package fun.fengwk.kkstudio.platform.daemon.relay;

import fun.fengwk.kkstudio.mux.MuxSession;
import fun.fengwk.kkstudio.mux.MuxStream;
import fun.fengwk.kkstudio.platform.daemon.protocol.P2pSignal;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes.Daemon;

import java.io.IOException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/** Only live local connections are stored here. Lookup never routes to another node. */
public final class RelayConnections {
  private record Endpoint(
      MuxSession mux,
      BooleanSupplier ready,
      Predicate<String> enabled,
      Predicate<P2pSignal> signal) {}

  private final ConcurrentHashMap<Daemon, Endpoint> endpoints = new ConcurrentHashMap<>();

  /** {@code enabled} reports the capabilities negotiated on this connection generation. */
  public Runnable register(
      Daemon identity,
      MuxSession mux,
      BooleanSupplier ready,
      Predicate<String> enabled,
      Predicate<P2pSignal> signal) {
    var endpoint = new Endpoint(mux, ready, enabled, signal);
    endpoints.put(identity, endpoint);
    return () -> endpoints.remove(identity, endpoint);
  }

  public boolean isReady(Daemon target) {
    var endpoint = endpoints.get(target);
    return endpoint != null && endpoint.ready().getAsBoolean();
  }

  public boolean supports(Daemon daemon, String capability) {
    var endpoint = endpoints.get(daemon);
    return endpoint != null
        && endpoint.ready().getAsBoolean()
        && endpoint.enabled().test(capability);
  }

  public boolean signal(Daemon target, P2pSignal signal) {
    var endpoint = endpoints.get(target);
    return endpoint != null && endpoint.ready().getAsBoolean() && endpoint.signal().test(signal);
  }

  /** Opens the target side of an admitted relay; it never receives initiator parameters. */
  public MuxStream openRelay(Daemon target) throws IOException {
    var endpoint = endpoints.get(target);
    if (endpoint == null || !endpoint.ready().getAsBoolean()) {
      return null;
    }
    return endpoint.mux().open("relay", 1, new byte[0]);
  }

  @FunctionalInterface
  public interface Incoming {
    void serve(Daemon source, MuxStream stream);
  }
}
