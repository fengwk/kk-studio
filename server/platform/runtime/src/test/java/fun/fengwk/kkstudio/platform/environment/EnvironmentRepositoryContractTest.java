package fun.fengwk.kkstudio.platform.environment;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** Registration credentials are canonical and represented persistently only by their digest. */
class EnvironmentRepositoryContractTest {

  /**
   * Generated credentials have the accepted wire form and their stored digest is not the secret.
   */
  @Test
  void registrationCredentialIsHashedBeforePersistence() {
    String token = RegistrationTokens.generate();
    String hash = RegistrationTokens.hash(token);

    assertTrue(RegistrationTokens.isHash(hash));
    assertFalse(token.equals(hash));
    assertFalse(RegistrationTokens.isHash(token));
  }
}
