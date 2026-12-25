package fun.fengwk.kkstudio.platform.settings;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.platform.plugin.support.PluginHttpClient.DestinationException;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;

class OutboundDestinationResolverTest {

  private static final URI HOST = URI.create("https://configured.test");

  /**
   * A public answer does not authorize other answers, and the checked array is the one handed to
   * routing.
   */
  @Test
  void validatesAllAnswersAndReturnsTheCheckedAddresses() throws Exception {
    InetAddress[] addresses = {
      InetAddress.getByName("93.184.215.14"), InetAddress.getByName("169.254.169.253")
    };
    assertEquals(
        "Outbound destination is not allowed",
        assertThrows(
                DestinationException.class, () -> resolver("", host -> addresses).resolve(HOST))
            .getMessage());
    assertSame(addresses, resolver("169.254.169.253/32", host -> addresses).resolve(HOST));
  }

  /** Missing answers fail with a fixed diagnosis, without a network request. */
  @Test
  void reportsDnsFailureWithoutEchoingInput() throws Exception {
    var missing =
        resolver(
            "",
            host -> {
              throw new UnknownHostException(host);
            });
    var empty = resolver("", host -> new InetAddress[0]);
    for (var resolver : new OutboundDestinationResolver[] {missing, empty}) {
      assertEquals(
          "Outbound destination cannot be resolved",
          assertThrows(DestinationException.class, () -> resolver.resolve(HOST)).getMessage());
    }
  }

  private static OutboundDestinationResolver resolver(
      String allowlist, OutboundDestinationResolver.DnsLookup lookup) {
    return new OutboundDestinationResolver(() -> new OutboundDestinationPolicy(allowlist), lookup);
  }
}
