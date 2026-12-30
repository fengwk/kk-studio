package fun.fengwk.kkstudio.harness.spi.driver;

import fun.fengwk.kkstudio.harness.api.generation.GenerationProjection;

/** Neutral locked state for a Thread without a Driver-owned open turn. */
public final class NoDriverState implements LockedDriverState {

  public static final NoDriverState INSTANCE = new NoDriverState();

  private NoDriverState() {}

  @Override
  public DriverActivity activity() {
    return DriverActivity.NONE;
  }

  @Override
  public Long requestHeadEntryId() {
    return null;
  }

  @Override
  public Long resultEntryId() {
    return null;
  }

  @Override
  public GenerationProjection projection() {
    return null;
  }
}
