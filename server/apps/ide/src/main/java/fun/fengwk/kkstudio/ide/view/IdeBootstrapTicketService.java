package fun.fengwk.kkstudio.ide.view;

import fun.fengwk.kkstudio.platform.account.StudioSessionDigest;
import fun.fengwk.kkstudio.platform.daemon.DaemonConnectionIdentity;
import fun.fengwk.kkstudio.platform.daemon.server.OneTimeTicketStore;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** One-time bootstrap tickets bound to an IDE view and its authenticated Studio session. */
public class IdeBootstrapTicketService {

  private final OneTimeTicketStore<IdeBrowserSessionBinding> store = new OneTimeTicketStore<>();
  private final SecretKeySpec signingKey = newSigningKey();

  public String issue(
      DaemonConnectionIdentity identity,
      String viewId,
      long bindingEpoch,
      String workspacePath,
      UUID userId,
      UUID chatSpaceId,
      StudioSessionDigest studioSessionDigest,
      String studioOrigin,
      String ideOrigin) {
    String nonce =
        store.issue(
            new IdeBrowserSessionBinding(
                identity,
                viewId,
                bindingEpoch,
                workspacePath,
                userId,
                chatSpaceId,
                studioSessionDigest,
                studioOrigin,
                ideOrigin));
    return nonce + "." + signature(nonce);
  }

  public Optional<IdeBrowserSessionBinding> consume(String ticket) {
    if (ticket == null || !ticket.matches("[A-Za-z0-9_-]{43}\\.[A-Za-z0-9_-]{43}")) {
      return Optional.empty();
    }
    String nonce = ticket.substring(0, 43);
    if (!MessageDigest.isEqual(
        signature(nonce).getBytes(StandardCharsets.US_ASCII),
        ticket.substring(44).getBytes(StandardCharsets.US_ASCII))) {
      return Optional.empty();
    }
    return store.consume(nonce);
  }

  private String signature(String nonce) {
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(signingKey);
      return Base64.getUrlEncoder()
          .withoutPadding()
          .encodeToString(mac.doFinal(nonce.getBytes(StandardCharsets.US_ASCII)));
    } catch (GeneralSecurityException error) {
      throw new IllegalStateException("Cannot sign IDE bootstrap", error);
    }
  }

  private static SecretKeySpec newSigningKey() {
    byte[] bytes = new byte[32];
    new SecureRandom().nextBytes(bytes);
    return new SecretKeySpec(bytes, "HmacSHA256");
  }

  /** Revoke only unconsumed tickets for the exact daemon, view and binding epoch. */
  public void revoke(DaemonConnectionIdentity identity, String viewId, long bindingEpoch) {
    Objects.requireNonNull(identity, "identity");
    Objects.requireNonNull(viewId, "viewId");
    if (bindingEpoch <= 0) {
      throw new IllegalArgumentException("bindingEpoch must be positive");
    }
    store.revoke(
        binding ->
            binding.identity().equals(identity)
                && binding.viewId().equals(viewId)
                && binding.bindingEpoch() == bindingEpoch);
  }

  /** Revoke only tickets for epochs strictly older than the current binding. */
  public void revokeOlderThan(
      DaemonConnectionIdentity identity, String viewId, long currentBindingEpoch) {
    Objects.requireNonNull(identity, "identity");
    Objects.requireNonNull(viewId, "viewId");
    if (currentBindingEpoch <= 0) {
      throw new IllegalArgumentException("currentBindingEpoch must be positive");
    }
    store.revoke(
        binding ->
            binding.identity().equals(identity)
                && binding.viewId().equals(viewId)
                && binding.bindingEpoch() < currentBindingEpoch);
  }

  int pendingCount() {
    return store.pendingCount();
  }
}
