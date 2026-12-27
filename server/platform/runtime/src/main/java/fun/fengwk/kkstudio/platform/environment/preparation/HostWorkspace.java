package fun.fengwk.kkstudio.platform.environment.preparation;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;

import java.util.List;
import java.util.UUID;

/** Managed files on a specific READY host. Calls perform external I/O outside database locks. */
public interface HostWorkspace {
  record Target(HostStamp host, UUID sessionId, UUID threadId) {}

  /** Absolute path and exact commit returned by successful preparation. */
  record Checkout(String directory, String commit) {}

  record Status(String directory, @Nullable String commit, @Nullable String unavailableReason) {}

  record Change(String path, String kind) {}

  boolean available(HostStamp host);

  Checkout prepare(Target target);

  Checkout fork(Target target, String commit);

  Status inspect(Target target);

  /** Reusing the same key returns the original commit, even after later writes. */
  String snapshot(Target target, UUID operationId);

  String rebuild(Target target);

  @Nullable String mergeBase(HostStamp host, UUID sessionId, String source, String target);

  List<Change> diff(HostStamp host, UUID sessionId, String from, String to);

  byte[] read(HostStamp host, UUID sessionId, String commit, String path, int maxBytes);
}
