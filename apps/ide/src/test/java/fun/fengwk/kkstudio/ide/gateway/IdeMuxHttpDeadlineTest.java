package fun.fengwk.kkstudio.ide.gateway;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.platform.cluster.NodeMuxConnections;

import java.io.IOException;
import java.time.Duration;

class IdeMuxHttpDeadlineTest {
  @Test
  void expiredDeadlineClosesMuxStream() throws Exception {
    NodeMuxConnections.Stream stream = mock(NodeMuxConnections.Stream.class);
    Thread deadline = IdeMuxHttpDeadline.start(stream, Duration.ZERO);
    deadline.join(5000);

    assertFalse(deadline.isAlive());
    verify(stream).close();
  }

  @Test
  void expiredDeadlineTerminatesEvenIfMuxCloseFails() throws Exception {
    NodeMuxConnections.Stream stream = mock(NodeMuxConnections.Stream.class);
    doThrow(new IOException("close failed")).when(stream).close();
    Thread deadline = IdeMuxHttpDeadline.start(stream, Duration.ZERO);
    deadline.join(5000);

    assertFalse(deadline.isAlive());
    verify(stream).close();
  }

  @Test
  void interruptingDeadlineCancelsWaitWithoutClosingMuxStream() throws Exception {
    NodeMuxConnections.Stream stream = mock(NodeMuxConnections.Stream.class);

    Thread deadline = IdeMuxHttpDeadline.start(stream);
    deadline.interrupt();
    deadline.join(1000);

    assertFalse(deadline.isAlive());
    verifyNoInteractions(stream);
  }
}
