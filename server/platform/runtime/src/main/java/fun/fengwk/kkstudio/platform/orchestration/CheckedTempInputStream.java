package fun.fengwk.kkstudio.platform.orchestration;

import fun.fengwk.kkstudio.common.error.DomainException;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.function.BooleanSupplier;

/** ManagedTempPublisher probes EOF with read() before closing the upload for publication. */
final class CheckedTempInputStream extends FilterInputStream {
  private final BooleanSupplier authorized;

  CheckedTempInputStream(InputStream content, BooleanSupplier authorized) {
    super(content);
    this.authorized = authorized;
  }

  @Override
  public int read() throws IOException {
    int value = super.read();
    if (value == -1 && !authorized.getAsBoolean()) {
      throw DomainException.forbidden("RESOURCE_DENIED", "File unavailable");
    }
    return value;
  }
}
