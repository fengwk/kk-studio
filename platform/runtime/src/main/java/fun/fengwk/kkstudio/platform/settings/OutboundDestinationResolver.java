package fun.fengwk.kkstudio.platform.settings;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.platform.plugin.support.PluginHttpClient.DestinationException;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Objects;
import java.util.function.Supplier;

/** One policy decision over an entire DNS answer. Callers must connect using the returned address. */
@Component
public final class OutboundDestinationResolver {

  private final Supplier<OutboundDestinationPolicy> policy;
  private final DnsLookup dns;

  @Autowired
  public OutboundDestinationResolver(SystemSettingsSnapshot settings) {
    this(
        () -> new OutboundDestinationPolicy(settings.get().backendNetwork().allowedPrivateDestinations()),
        InetAddress::getAllByName);
  }

  public OutboundDestinationResolver(Supplier<OutboundDestinationPolicy> policy, DnsLookup dns) {
    this.policy = Objects.requireNonNull(policy);
    this.dns = Objects.requireNonNull(dns);
  }

  public InetAddress[] resolve(URI destination) throws DestinationException {
    try {
      OutboundDestinationPolicy.validateUri(destination);
      InetAddress[] addresses = dns.resolve(destination.getHost());
      if (addresses == null || addresses.length == 0) {
        throw new DestinationException("Outbound destination cannot be resolved");
      }
      OutboundDestinationPolicy current = policy.get();
      for (InetAddress address : addresses) {
        if (!current.allowsResolvedAddress(destination, address)) {
          throw new DestinationException("Outbound destination is not allowed");
        }
      }
      return addresses;
    } catch (UnknownHostException failure) {
      throw new DestinationException("Outbound destination cannot be resolved");
    } catch (IllegalArgumentException failure) {
      throw new DestinationException("Outbound destination is invalid");
    }
  }

  /** Checks a redirect target without following it or transferring any request headers or body. */
  public void validateRedirect(URI source, int status, String location) throws DestinationException {
    if (status >= 300 && status < 400 && location != null) {
      try {
        resolve(source.resolve(location));
      } catch (IllegalArgumentException failure) {
        throw new DestinationException("Outbound redirect destination is invalid");
      } catch (DestinationException failure) {
        throw new DestinationException("Outbound redirect blocked: " + failure.getMessage());
      }
    }
  }

  @FunctionalInterface
  public interface DnsLookup {
    InetAddress[] resolve(String host) throws UnknownHostException;
  }
}
