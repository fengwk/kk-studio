package fun.fengwk.kkstudio.platform.daemon.relay;

import fun.fengwk.kkstudio.mux.MuxTransport;

import java.io.IOException;

/** The two pumps own one small transfer buffer each; neither waits on the Mux reader thread. */
public final class RelayBridge {
  private static final int CHUNK = 16 * 1024;

  private RelayBridge() {}

  public static void run(MuxTransport first, MuxTransport second) {
    Thread reverse = Thread.startVirtualThread(() -> pump(second, first));
    pump(first, second);
    try {
      reverse.join();
    } catch (InterruptedException interrupted) {
      // 调用方被要求退出：关闭两端，反向泵才会结束并释放其流。
      close(first);
      close(second);
      Thread.currentThread().interrupt();
    }
  }

  private static void pump(MuxTransport from, MuxTransport to) {
    boolean finished = false;
    try {
      byte[] bytes = new byte[CHUNK];
      var in = from.input();
      var out = to.output();
      int count;
      while ((count = in.read(bytes)) != -1) {
        out.write(bytes, 0, count);
      }
      // A finished direction must not reset the peer: that would discard the final records it has
      // not read yet. The opposite direction continues until its own end or failure.
      out.close();
      finished = true;
    } catch (IOException ended) {
      // A reset, disconnected carrier, or failed write ends both directions.
    } finally {
      if (!finished) {
        close(from);
        close(to);
      }
    }
  }

  public static void close(MuxTransport transport) {
    try {
      transport.close();
    } catch (IOException alreadyClosed) {
      // Closure may race the other pump.
    }
  }
}
