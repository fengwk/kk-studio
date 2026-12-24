package fun.fengwk.kkstudio.harness.spi.driver;

import fun.fengwk.kkstudio.harness.api.generation.GenerationProjection;

import java.util.UUID;

/** Neutral locked state for a Thread without a Driver-owned open turn. */
public final class NoDriverState implements LockedDriverState {

  public static final NoDriverState INSTANCE = new NoDriverState();

  private NoDriverState() {}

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
}
