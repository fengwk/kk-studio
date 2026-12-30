package fun.fengwk.kkstudio.mux;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

class PeerCloseTest {
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void closesAfterOutputOrWaitFailure(boolean interrupt) throws Exception {
    var process = new StubProcess(interrupt);
    var peer = new MuxInteropTest.Peer(process);
    try {
      IOException failure = assertThrows(IOException.class, peer::close);
      assertEquals(interrupt, Thread.interrupted());
      assertSame(
          interrupt ? process.interruption : process.failure,
          interrupt ? failure.getCause() : failure);
      assertFalse(process.isAlive());
      assertEquals(1, process.closed);
      peer.watchdog.join(1000);
      assertFalse(peer.watchdog.isAlive());
    } finally {
      Thread.interrupted();
      process.destroy();
      peer.watchdog.interrupt();
      peer.watchdog.join(1000);
    }
  }

  private static final class StubProcess extends Process {
    final IOException failure = new IOException("output close");
    final InterruptedException interruption = new InterruptedException();
    final Thread owner = Thread.currentThread();
    final CountDownLatch stopped = new CountDownLatch(1);
    final boolean interrupt;
    int closed;

    StubProcess(boolean interrupt) {
      this.interrupt = interrupt;
    }

    @Override
    public InputStream getInputStream() {
      return new InputStream() {
        @Override
        public int read() {
          return -1;
        }

        @Override
        public void close() {
          closed++;
        }
      };
    }

    @Override
    public OutputStream getOutputStream() {
      return new OutputStream() {
        @Override
        public void write(int value) {}

        @Override
        public void close() throws IOException {
          if (!interrupt) {
            throw failure;
          }
        }
      };
    }

    @Override
    public InputStream getErrorStream() {
      return InputStream.nullInputStream();
    }

    @Override
    public boolean waitFor(long timeout, TimeUnit unit) throws InterruptedException {
      if (Thread.currentThread() == owner && isAlive()) {
        if (interrupt) {
          throw interruption;
        }
        return false;
      }
      return stopped.await(timeout, unit);
    }

    @Override
    public int waitFor() throws InterruptedException {
      stopped.await();
      return 0;
    }

    @Override
    public int exitValue() {
      if (stopped.getCount() != 0) {
        throw new IllegalThreadStateException();
      }
      return 0;
    }

    @Override
    public void destroy() {
      stopped.countDown();
    }
  }
}
