package fun.fengwk.kkstudio.platform.plugin;

import java.net.URI;

/** Interactive login protocol. Only the platform claims attempts and persists credentials. */
public interface AuthProvider {

  /** Fixed, registered HTTPS callback, or null for a manual-only provider. */
  default URI callbackUri() {
    return null;
  }

  /** Build the public login URL. Never include the verifier or any credential. */
  String startLogin(String region, String state, String verifier);

  /**
   * Validate the callback locally (including its target). Return its state, or null for a
   * manual-only protocol with no state. Must never perform I/O or echo input on failure.
   */
  String validateCallback(String region, String callbackUrl);

  /** Finish the claimed login using only fixed, trusted transport destinations. */
  PluginCredentialMaterial completeLogin(String region, String callbackUrl, String verifier);
}
