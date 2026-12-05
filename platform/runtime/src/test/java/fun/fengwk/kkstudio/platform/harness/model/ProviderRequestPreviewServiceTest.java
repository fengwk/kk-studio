package fun.fengwk.kkstudio.platform.harness.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.harness.builtin.query.ProviderRequestPreviewService;
import fun.fengwk.kkstudio.platform.harness.thread.command.DatabaseTurnResolver;

import java.util.UUID;

class ProviderRequestPreviewServiceTest {

  private final HarnessRuntime runtime = mock(HarnessRuntime.class);
  private final DatabaseTurnResolver turnResolver = mock(DatabaseTurnResolver.class);
  private final DatabaseProviderResolutionService providerResolution =
      mock(DatabaseProviderResolutionService.class);
  private final ProviderRequestPreviewService service =
      new ProviderRequestPreviewService(runtime, turnResolver, providerResolution);

  @Test
  void requiresActorBeforeReadingPrivateProviderRequest() {
    UUID sessionId = UUID.randomUUID();
    UUID entryId = UUID.randomUUID();

    DomainException error =
        assertThrows(DomainException.class, () -> service.previewHistorical(sessionId, entryId));

    assertEquals("ACTOR_REQUIRED", error.reason());
    verifyNoInteractions(runtime, turnResolver, providerResolution);
  }
}
