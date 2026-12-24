package fun.fengwk.kkstudio.harness.spi.driver;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.generation.GenerationProjection;
import fun.fengwk.kkstudio.harness.model.ImageInputTier;

import java.util.UUID;

/** Shared image-input-tier requirement on locked Driver state. */
class LockedDriverStateTest {

  @Test
  void requireImageInputTierReturnsPresentTierAndRejectsMissingTier() {
    LockedDriverState present = state(ImageInputTier.P1080);
    assertEquals(ImageInputTier.P1080, present.requireImageInputTier("tool invocation one"));

    LockedDriverState missing = state(null);
    IllegalStateException error =
        assertThrows(
            IllegalStateException.class,
            () -> missing.requireImageInputTier("tool invocation two"));
    assertEquals("tool invocation two has no model request capabilities", error.getMessage());
  }

  private static LockedDriverState state(ImageInputTier tier) {
    return new LockedDriverState() {
      @Override
      public DriverActivity activity() {
        return DriverActivity.NONE;
      }

      @Override
      public UUID requestHeadEntryId() {
        return null;
      }

      @Override
      public UUID resultEntryId() {
        return null;
      }

      @Override
      public GenerationProjection projection() {
        return null;
      }

      @Override
      public ImageInputTier imageInputTier() {
        return tier;
      }
    };
  }
}
