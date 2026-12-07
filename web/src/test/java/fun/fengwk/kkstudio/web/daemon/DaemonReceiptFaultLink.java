package fun.fengwk.kkstudio.web.daemon;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;

/** Forwards an actual daemon connection while allowing a reply to be lost before reconnect. */
final class DaemonReceiptFaultLink implements AutoCloseable {
  private final ServerSocket listener;
  private Link current;

  DaemonReceiptFaultLink(int studioPort) throws IOException {
    listener = new ServerSocket(0, 0, InetAddress.getByName("127.0.0.1"));
    Thread.startVirtualThread(() -> accept(studioPort));
  }

  String origin() {
    return "http://127.0.0.1:" + listener.getLocalPort();
  }

  synchronized void holdDaemonReplies() {
    if (current == null) {
      throw new IllegalStateException("Daemon has no connection to interrupt");
    }
    current.hold();
  }

  synchronized void disconnect() throws IOException {
    if (current != null) {
      current.close();
      current = null;
    }
  }

  private void accept(int studioPort) {
    try {
      while (!listener.isClosed()) {
        Socket daemon = listener.accept();
        synchronized (this) {
          disconnect();
          if (listener.isClosed()) {
            daemon.close();
            return;
          }
          try {
            current = new Link(daemon, new Socket("127.0.0.1", studioPort));
          } catch (IOException failure) {
            daemon.close();
            throw failure;
          }
        }
      }
    } catch (SocketException closed) {
      if (!listener.isClosed()) {
        throw new IllegalStateException("Daemon test relay failed", closed);
      }
    } catch (IOException failure) {
      throw new IllegalStateException("Daemon test relay failed", failure);
    }
  }

  @Override
  public synchronized void close() throws IOException {
    listener.close();
    disconnect();
  }

  private static final class Link implements AutoCloseable {
    private final Socket daemon;
    private final Socket studio;
    private boolean held;

    Link(Socket daemon, Socket studio) {
      this.daemon = daemon;
      this.studio = studio;
      Thread.startVirtualThread(() -> forward(daemon, studio, true));
      Thread.startVirtualThread(() -> forward(studio, daemon, false));
    }

    synchronized void hold() {
      held = true;
    }

    private void forward(Socket from, Socket to, boolean reply) {
      try (this) {
        var input = from.getInputStream();
        var output = to.getOutputStream();
        byte[] bytes = new byte[16384];
        int size;
        while ((size = input.read(bytes)) != -1) {
          if (reply) {
            synchronized (this) {
              if (!held) {
                output.write(bytes, 0, size);
              }
            }
          } else {
            output.write(bytes, 0, size);
          }
        }
      } catch (IOException disconnected) {
        // Either socket may be closed first during the controlled reconnect.
      }
    }

    @Override
    public void close() throws IOException {
      try {
        daemon.close();
      } finally {
        studio.close();
      }
    }
  }
}
