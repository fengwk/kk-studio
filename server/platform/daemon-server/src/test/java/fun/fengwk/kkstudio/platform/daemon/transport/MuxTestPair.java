package fun.fengwk.kkstudio.platform.daemon.transport;

import fun.fengwk.kkstudio.mux.MuxSession;
import fun.fengwk.kkstudio.mux.MuxTransport;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;

/** A local full-duplex carrier with the same close and backpressure semantics as a real socket. */
record MuxTestPair(MuxSession client, MuxSession peer) implements AutoCloseable {
  static MuxTestPair open() throws IOException {
    var address = InetAddress.getLoopbackAddress();
    try (var listener = new ServerSocket(0, 1, address)) {
      return new MuxTestPair(
          MuxSession.plaintext(carrier(new Socket(address, listener.getLocalPort())), true),
          MuxSession.plaintext(carrier(listener.accept()), false));
    }
  }

  static MuxTransport carrier(Socket socket) throws IOException {
    return new SocketCarrier(socket, socket.getInputStream(), socket.getOutputStream());
  }

  @Override
  public void close() {
    client.close();
    peer.close();
  }

  private record SocketCarrier(Socket socket, InputStream input, OutputStream output)
      implements MuxTransport {
    @Override
    public void close() throws IOException {
      socket.close();
    }
  }
}
