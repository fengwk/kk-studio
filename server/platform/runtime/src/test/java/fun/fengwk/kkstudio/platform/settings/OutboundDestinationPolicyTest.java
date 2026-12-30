package fun.fengwk.kkstudio.platform.settings;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.URI;

class OutboundDestinationPolicyTest {

  @Test
  void blocksPrivateAddressesUnlessHostOrNetworkIsExplicitlyTrusted() throws Exception {
    // A resolved address must be checked, rather than trusting a hostname or doing a second lookup.
    InetAddress loopback = InetAddress.getByAddress(new byte[] {127, 0, 0, 1});
    InetAddress internal = InetAddress.getByAddress(new byte[] {(byte) 10, 2, 3, 4});
    InetAddress publicAddress = InetAddress.getByAddress(new byte[] {8, 8, 8, 8});
    OutboundDestinationPolicy denied = new OutboundDestinationPolicy("");
    assertFalse(denied.allowsResolvedAddress(URI.create("http://127.0.0.1"), loopback));
    assertFalse(denied.allowsResolvedAddress(URI.create("http://example.test"), internal));
    assertTrue(denied.allowsResolvedAddress(URI.create("http://example.test"), publicAddress));
    assertTrue(
        new OutboundDestinationPolicy("service.internal")
            .allowsResolvedAddress(URI.create("http://service.internal"), internal));
    assertTrue(
        new OutboundDestinationPolicy("10.2.0.0/16")
            .allowsResolvedAddress(URI.create("http://service.internal"), internal));
  }

  @Test
  void handlesIpv6AndRejectsInvalidAllowlistForms() throws Exception {
    InetAddress ula = InetAddress.getByName("fd12:3456::1");
    assertFalse(
        new OutboundDestinationPolicy("")
            .allowsResolvedAddress(URI.create("http://[fd12:3456::1]"), ula));
    assertFalse(
        new OutboundDestinationPolicy("")
            .allowsResolvedAddress(URI.create("http://[::1]"), InetAddress.getByName("::1")));
    assertFalse(
        new OutboundDestinationPolicy("")
            .allowsResolvedAddress(
                URI.create("http://[2002:a02:304::]"), InetAddress.getByName("2002:a02:304::")));
    assertFalse(
        new OutboundDestinationPolicy("")
            .allowsResolvedAddress(
                URI.create("http://[64:ff9b::a02:304]"),
                InetAddress.getByName("64:ff9b::a02:304")));
    assertTrue(
        new OutboundDestinationPolicy("fd12:3456::/32")
            .allowsResolvedAddress(URI.create("http://internal.test"), ula));
    assertThrows(
        IllegalArgumentException.class, () -> new OutboundDestinationPolicy("10.0.0.1/33"));
    assertThrows(IllegalArgumentException.class, () -> new OutboundDestinationPolicy("*.internal"));
    assertThrows(
        IllegalArgumentException.class, () -> new OutboundDestinationPolicy("host,,other"));
  }

  @Test
  void matchesEquivalentIpv6LiteralsWithoutWideningTheHostRule() throws Exception {
    var policy = new OutboundDestinationPolicy("[FD12:3456:0:0:0:0:0:1]");
    assertTrue(
        policy.allowsResolvedAddress(
            URI.create("https://[fd12:3456::1]"), InetAddress.getByName("fd12:3456::1")));
    assertFalse(
        policy.allowsResolvedAddress(
            URI.create("https://[fd12:3456::2]"), InetAddress.getByName("fd12:3456::2")));
    assertThrows(IllegalArgumentException.class, () -> new OutboundDestinationPolicy("example:80"));
    assertThrows(
        IllegalArgumentException.class, () -> new OutboundDestinationPolicy("fe80::1%eth0"));
  }

  @Test
  void uriValidationRejectsNonHttpSchemesAndUserInfo() {
    assertDoesNotThrow(
        () -> OutboundDestinationPolicy.validateUri(URI.create("https://example.test/a")));
    assertThrows(
        IllegalArgumentException.class,
        () -> OutboundDestinationPolicy.validateUri(URI.create("file:///etc/passwd")));
    assertThrows(
        IllegalArgumentException.class,
        () -> OutboundDestinationPolicy.validateUri(URI.create("https://user@example.test/")));
  }
}
