package fun.fengwk.kkstudio.harness.spi.driver;

import java.util.Objects;

/** Declared Driver capabilities; idle compaction support never implies active support. */
public record DriverCapabilities(boolean fork, ManualCompaction manualCompaction) {
  public DriverCapabilities {
    Objects.requireNonNull(manualCompaction, "manualCompaction");
  }

  public enum ManualCompaction {
    UNSUPPORTED,
    IDLE_SUMMARY,
    IDLE_NATIVE
  }
}
