package fun.fengwk.kkstudio.platform.daemon.relay;

import java.util.Base64;
import java.util.Objects;
import java.util.UUID;

/** Shared identities and authorization scopes for grant-backed relay and P2P flows. */
public final class RelayTypes {
  private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
  private static final Base64.Decoder DECODER = Base64.getUrlDecoder();

  private RelayTypes() {}

  public static String encodePublicKey(byte[] key) {
    Objects.requireNonNull(key, "key");
    if (key.length != 32) {
      throw new IllegalArgumentException("Invalid relay public key");
    }
    return ENCODER.encodeToString(key);
  }

  public static byte[] decodePublicKey(String encoded) {
    Objects.requireNonNull(encoded, "encoded");
    byte[] key = DECODER.decode(encoded);
    if (key.length != 32 || !ENCODER.encodeToString(key).equals(encoded)) {
      throw new IllegalArgumentException("Invalid relay public key");
    }
    return key;
  }

  /** Identity read from the current READY lease and proved by the outer Noise session. */
  public record Daemon(Long environmentId, UUID instanceId, UUID generation, String publicKey) {
    public Daemon {
      Objects.requireNonNull(environmentId, "environmentId");
      Objects.requireNonNull(instanceId, "instanceId");
      Objects.requireNonNull(generation, "generation");
      decodePublicKey(publicKey);
    }
  }

  public sealed interface Source permits BrowserSource, DaemonSource {}

  public record BrowserSource(Long userId, UUID connectionId) implements Source {}

  public record DaemonSource(Daemon daemon) implements Source {
    public DaemonSource {
      Objects.requireNonNull(daemon, "daemon");
    }
  }

  /** File scope for one endpoint of a registered Environment copy operation. */
  public record CopyScope(
      Long executionId,
      Long controlId,
      Long operationId,
      String mode,
      String path,
      Long otherEndpointId) {
    public CopyScope {
      Objects.requireNonNull(executionId, "executionId");
      Objects.requireNonNull(controlId, "controlId");
      Objects.requireNonNull(operationId, "operationId");
      Objects.requireNonNull(mode, "mode");
      Objects.requireNonNull(path, "path");
      Objects.requireNonNull(otherEndpointId, "otherEndpointId");
      if (!mode.equals("read") && !mode.equals("upload")) {
        throw new IllegalArgumentException("Invalid copy grant mode");
      }
      if (path.isBlank()) {
        throw new IllegalArgumentException("Invalid copy grant path");
      }
    }
  }
}
