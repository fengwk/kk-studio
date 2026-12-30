package fun.fengwk.kkstudio.platform.settings;

import java.net.IDN;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Policy primitives for outbound HTTP destinations. Callers must apply {@link
 * #allowsResolvedAddress} to the address returned by the same DNS lookup used to establish the
 * connection; URI-only checks cannot prevent DNS rebinding and must never be treated as connection
 * authorization.
 */
public final class OutboundDestinationPolicy {

  private final List<String> allowedHosts;
  private final List<Network> allowedNetworks;

  public OutboundDestinationPolicy(String allowlist) {
    List<String> hosts = new ArrayList<>();
    List<Network> networks = new ArrayList<>();
    for (String entry : entries(allowlist)) {
      if (entry.indexOf('/') >= 0) {
        networks.add(Network.parse(entry));
      } else {
        hosts.add(normalizeHost(entry));
      }
    }
    allowedHosts = List.copyOf(hosts);
    allowedNetworks = List.copyOf(networks);
  }

  /** Checks URI structure and whether it has a usable host, not the network destination. */
  public static void validateUri(URI uri) {
    Objects.requireNonNull(uri, "uri");
    String scheme = uri.getScheme();
    if (scheme == null
        || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))
        || uri.getHost() == null
        || uri.getRawUserInfo() != null
        || uri.getRawFragment() != null) {
      throw new IllegalArgumentException("Outbound URI must be an http(s) URL with a host");
    }
    if (!uri.getHost().equals(uri.getHost().strip())) {
      throw new IllegalArgumentException("Outbound URI host is invalid");
    }
  }

  /** Checks the exact address returned by the lookup used for the connection. */
  public boolean allowsResolvedAddress(URI destination, InetAddress address) {
    validateUri(destination);
    Objects.requireNonNull(address, "address");
    String host = normalizeHost(destination.getHost());
    if (!isPrivateOrSpecial(address)) {
      return true;
    }
    if (allowedHosts.contains(host)) {
      return true;
    }
    for (Network network : allowedNetworks) {
      if (network.contains(address)) {
        return true;
      }
    }
    return false;
  }

  /** Validates the comma-separated host/CIDR syntax without resolving host names. */
  public static void validateAllowlist(String allowlist) {
    new OutboundDestinationPolicy(allowlist);
  }

  private static List<String> entries(String allowlist) {
    Objects.requireNonNull(allowlist, "allowlist");
    if (allowlist.isBlank()) {
      return List.of();
    }
    List<String> result = new ArrayList<>();
    for (String value : allowlist.split(",", -1)) {
      String item = value.strip();
      if (item.isEmpty()) {
        throw new IllegalArgumentException("Empty destination allowlist entry");
      }
      result.add(item);
    }
    return result;
  }

  private static String normalizeHost(String host) {
    Objects.requireNonNull(host, "host");
    String value = host.strip();
    if (value.startsWith("[") && value.endsWith("]")) {
      value = value.substring(1, value.length() - 1);
    }
    if (value.isEmpty() || value.indexOf('*') >= 0 || value.indexOf('/') >= 0) {
      throw new IllegalArgumentException("Invalid destination host");
    }
    if (value.indexOf(':') >= 0) {
      return parseAddress(value).getHostAddress();
    }
    if (looksLikeIpv4(value)) {
      parseAddress(value);
      return value;
    }
    String ascii = IDN.toASCII(value, IDN.USE_STD3_ASCII_RULES).toLowerCase(Locale.ROOT);
    if (ascii.length() > 253 || ascii.isEmpty()) {
      throw new IllegalArgumentException("Invalid destination host");
    }
    return ascii;
  }

  private static boolean looksLikeIpv4(String host) {
    boolean hasDot = host.indexOf('.') >= 0;
    if (!hasDot) {
      return false;
    }
    for (int i = 0; i < host.length(); i++) {
      char c = host.charAt(i);
      if ((c < '0' || c > '9') && c != '.') {
        return false;
      }
    }
    return true;
  }

  private static InetAddress parseAddress(String text) {
    if (text.indexOf('%') >= 0) {
      throw new IllegalArgumentException("Scoped IP addresses are not allowed");
    }
    if (text.indexOf(':') < 0) {
      String[] octets = text.split("\\.", -1);
      if (octets.length != 4) {
        throw new IllegalArgumentException("Invalid IPv4 address");
      }
      byte[] bytes = new byte[4];
      for (int i = 0; i < 4; i++) {
        if (octets[i].isEmpty() || (octets[i].length() > 1 && octets[i].charAt(0) == '0')) {
          throw new IllegalArgumentException("Invalid IPv4 address");
        }
        int value;
        try {
          value = Integer.parseInt(octets[i]);
        } catch (NumberFormatException invalid) {
          throw new IllegalArgumentException("Invalid IPv4 address");
        }
        if (value < 0 || value > 255) {
          throw new IllegalArgumentException("Invalid IPv4 address");
        }
        bytes[i] = (byte) value;
      }
      try {
        return InetAddress.getByAddress(bytes);
      } catch (UnknownHostException impossible) {
        throw new IllegalStateException(impossible);
      }
    }
    try {
      // Brackets force the JDK's IPv6 literal parser, never a hostname lookup.
      InetAddress parsed = InetAddress.getByName("[" + text + "]");
      if (!(parsed instanceof Inet6Address)) {
        throw new IllegalArgumentException("Invalid IPv6 address");
      }
      return parsed;
    } catch (UnknownHostException invalid) {
      throw new IllegalArgumentException("Invalid IPv6 address");
    }
  }

  private static boolean isPrivateOrSpecial(InetAddress address) {
    if (address.isAnyLocalAddress()
        || address.isLoopbackAddress()
        || address.isLinkLocalAddress()
        || address.isSiteLocalAddress()
        || address.isMulticastAddress()) {
      return true;
    }
    byte[] bytes = address.getAddress();
    if (address instanceof Inet4Address) {
      int first = Byte.toUnsignedInt(bytes[0]);
      int second = Byte.toUnsignedInt(bytes[1]);
      int third = Byte.toUnsignedInt(bytes[2]);
      return first == 0
          || first == 100 && second >= 64 && second <= 127
          || first == 192
              && (second == 0 && (third == 0 || third == 2) || second == 88 && third == 99)
          || first == 198 && (second == 18 || second == 19 || second == 51 && third == 100)
          || first == 203 && second == 0 && third == 113
          || first >= 240;
    }
    if (address instanceof Inet6Address) {
      int first = Byte.toUnsignedInt(bytes[0]);
      int second = Byte.toUnsignedInt(bytes[1]);
      boolean uniqueLocal = (first & 0xfe) == 0xfc;
      boolean documentation =
          first == 0x20 && second == 0x01 && bytes[2] == 0x0d && bytes[3] == (byte) 0xb8;
      boolean mappedV4 =
          allZero(bytes, 0, 10) && bytes[10] == (byte) 0xff && bytes[11] == (byte) 0xff;
      boolean nat64 =
          first == 0x00
              && second == 0x64
              && bytes[2] == (byte) 0xff
              && bytes[3] == (byte) 0x9b
              && allZero(bytes, 4, 12);
      boolean sixToFour = first == 0x20 && second == 0x02;
      if (mappedV4 || nat64 || sixToFour) {
        int offset = mappedV4 ? 12 : sixToFour ? 2 : 12;
        try {
          return isPrivateOrSpecial(
              InetAddress.getByAddress(
                  new byte[] {
                    bytes[offset], bytes[offset + 1], bytes[offset + 2], bytes[offset + 3]
                  }));
        } catch (UnknownHostException impossible) {
          throw new IllegalStateException(impossible);
        }
      }
      boolean localNat64 =
          first == 0x00
              && second == 0x64
              && bytes[2] == (byte) 0xff
              && bytes[3] == (byte) 0x9b
              && bytes[4] == 0
              && bytes[5] == 1;
      boolean teredo = first == 0x20 && second == 0x01 && bytes[2] == 0 && bytes[3] == 0;
      return uniqueLocal || documentation || localNat64 || teredo || (first & 0xe0) != 0x20;
    }
    return true;
  }

  private static boolean allZero(byte[] bytes, int start, int end) {
    for (int i = start; i < end; i++) {
      if (bytes[i] != 0) {
        return false;
      }
    }
    return true;
  }

  private record Network(byte[] address, int prefix) {

    private static Network parse(String value) {
      String[] parts = value.split("/", -1);
      if (parts.length != 2 || parts[1].isEmpty()) {
        throw new IllegalArgumentException("Invalid destination CIDR");
      }
      InetAddress address = parseAddress(parts[0]);
      int max = address.getAddress().length * 8;
      int prefix;
      try {
        prefix = Integer.parseInt(parts[1]);
      } catch (NumberFormatException invalid) {
        throw new IllegalArgumentException("Invalid destination CIDR");
      }
      if (prefix < 0 || prefix > max) {
        throw new IllegalArgumentException("Invalid destination CIDR");
      }
      byte[] bytes = address.getAddress();
      for (int i = 0; i < bytes.length; i++) {
        int remaining = prefix - i * 8;
        int mask = remaining >= 8 ? 0xff : remaining <= 0 ? 0 : 0xff << (8 - remaining);
        bytes[i] = (byte) (Byte.toUnsignedInt(bytes[i]) & mask);
      }
      return new Network(bytes, prefix);
    }

    private boolean contains(InetAddress candidate) {
      byte[] bytes = candidate.getAddress();
      if (bytes.length != address.length) {
        return false;
      }
      for (int bit = 0; bit < prefix; bit++) {
        int mask = 1 << (7 - bit % 8);
        if ((bytes[bit / 8] & mask) != (address[bit / 8] & mask)) {
          return false;
        }
      }
      return true;
    }
  }
}
