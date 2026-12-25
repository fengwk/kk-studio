package fun.fengwk.kkstudio.mux;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;

/** Full-duplex carrier with kernel backpressure and close that unblocks both I/O directions. */
final class TestCarrier implements MuxTransport {
  private final Socket socket;
  private final InputStream input;
  private final OutputStream output;

  private TestCarrier(Socket socket) throws IOException {
    this.socket = socket;
    socket.setTcpNoDelay(true);
    socket.setSoTimeout(5000);
    input = socket.getInputStream();
    output = socket.getOutputStream();
  }

  static TestCarrier[] pair() throws IOException {
    InetAddress local = InetAddress.getLoopbackAddress();
    try (ServerSocket listener = new ServerSocket(0, 1, local)) {
      // Retain the connected endpoints, not the listening socket.
      Socket client = new Socket(local, listener.getLocalPort());
      try {
        Socket server = listener.accept();
        try {
          return new TestCarrier[] {new TestCarrier(client), new TestCarrier(server)};
        } catch (IOException e) {
          server.close();
          throw e;
        }
      } catch (IOException e) {
        client.close();
        throw e;
      }
    }
  }

  void setReadTimeout(int milliseconds) throws IOException {
    socket.setSoTimeout(milliseconds);
  }

  @Override
  public InputStream input() {
    return input;
  }

  @Override
  public OutputStream output() {
    return output;
  }

  /** Ends this side's output; the peer can still read every record sent before. */
  void endOutput() throws IOException {
    socket.shutdownOutput();
  }

  @Override
  public void close() throws IOException {
    socket.close();
  }
}
