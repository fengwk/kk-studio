package fun.fengwk.kkstudio.platform.environment;

import static org.junit.jupiter.api.Assertions.assertFalse;

import org.junit.jupiter.api.Test;

/** Generated registration credentials differ from their digests. */
class EnvironmentRepositoryContractTest {

  @Test
  void generatedRegistrationCredentialDiffersFromItsDigest() {
    String token = RegistrationTokens.generate();
    String hash = RegistrationTokens.hash(token);

    assertFalse(token.equals(hash));
  }
}
