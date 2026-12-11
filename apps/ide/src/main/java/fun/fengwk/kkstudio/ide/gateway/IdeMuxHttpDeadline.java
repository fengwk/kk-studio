package fun.fengwk.kkstudio.ide.gateway;

import lombok.extern.slf4j.Slf4j;

import fun.fengwk.kkstudio.platform.cluster.NodeMuxConnections;

import java.io.IOException;

/** Bounds one IDE HTTP Mux exchange and resets its stream if request/response I/O stalls. */
@Slf4j
final class IdeMuxHttpDeadline {
  private IdeMuxHttpDeadline() {}

  static Thread start(NodeMuxConnections.Stream stream) {
    return Thread.startVirtualThread(
        () -> {
          try {
            Thread.sleep(IdeGatewayConstants.DEFAULT_REQUEST_TIMEOUT.toMillis());
            stream.close();
          } catch (InterruptedException cancelled) {
            Thread.currentThread().interrupt();
          } catch (IOException closeFailure) {
            log.debug("failed to cancel expired IDE HTTP Mux stream", closeFailure);
          }
        });
  }
}
