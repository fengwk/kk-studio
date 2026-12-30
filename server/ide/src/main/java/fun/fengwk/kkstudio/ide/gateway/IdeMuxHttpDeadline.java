package fun.fengwk.kkstudio.ide.gateway;

import lombok.extern.slf4j.Slf4j;

import fun.fengwk.kkstudio.ide.view.IdeGatewayConstants;
import fun.fengwk.kkstudio.platform.cluster.NodeMuxConnections;

import java.io.IOException;
import java.time.Duration;

/** Bounds one IDE HTTP Mux exchange and resets its stream if request/response I/O stalls. */
@Slf4j
final class IdeMuxHttpDeadline {
  private IdeMuxHttpDeadline() {}

  static Thread start(NodeMuxConnections.Stream stream) {
    return start(stream, IdeGatewayConstants.DEFAULT_REQUEST_TIMEOUT);
  }

  static Thread start(NodeMuxConnections.Stream stream, Duration timeout) {
    return Thread.startVirtualThread(
        () -> {
          try {
            Thread.sleep(timeout.toMillis());
            stream.close();
          } catch (InterruptedException cancelled) {
            Thread.currentThread().interrupt();
          } catch (IOException closeFailure) {
            log.debug("failed to cancel expired IDE HTTP Mux stream", closeFailure);
          }
        });
  }
}
