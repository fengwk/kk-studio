package fun.fengwk.kkstudio.web;

import fun.fengwk.kkstudio.mux.Frame;
import fun.fengwk.kkstudio.mux.MuxSession;
import fun.fengwk.kkstudio.mux.MuxStream;
import fun.fengwk.kkstudio.mux.MuxTransport;
import fun.fengwk.kkstudio.platform.cluster.NodeMuxConnections;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/** Real Java WebSocket client for the authenticated plaintext Mux browser endpoint. */
public final class MuxWebSocketTestClient implements AutoCloseable {

  public record SocketClose(int code, String reason) {}

  private static final long TIMEOUT_SECONDS = 10;
  private static final int MAX_EVENT_BYTES = 64 * 1024 * 1024;

  private final WebSocket socket;
  private final Carrier carrier;
  private final MuxSession session;
  private final MuxStream events;
  private final BlockingQueue<String> messages = new LinkedBlockingQueue<>();
  private final AtomicReference<IOException> streamFailure = new AtomicReference<>();
  private final CountDownLatch streamEnded = new CountDownLatch(1);

  private MuxWebSocketTestClient(
      WebSocket socket, Carrier carrier, MuxSession session, MuxStream events) {
    this.socket = socket;
    this.carrier = carrier;
    this.session = session;
    this.events = events;
    Thread.ofVirtual().name("ws-test-events-reader").start(this::readEvents);
  }

  public static MuxWebSocketTestClient connect(
      HttpClient client, URI endpoint, String cookie, String origin) throws Exception {
    return connect(client, endpoint, cookie, origin, null);
  }

  /** Optionally observes inbound wire frames without changing how Mux receives carrier bytes. */
  public static MuxWebSocketTestClient connect(
      HttpClient client, URI endpoint, String cookie, String origin, Consumer<Frame> observer)
      throws Exception {
    endpoint = withCurrentBuild(endpoint);
    Carrier carrier = new Carrier(observer);
    var builder = client.newWebSocketBuilder().header("Origin", origin);
    if (cookie != null) {
      builder.header("Cookie", cookie);
    }
    WebSocket socket = builder.buildAsync(endpoint, carrier).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
    MuxSession session = MuxSession.plaintext(carrier, true);
    try {
      session.awaitReady();
      MuxStream events = session.open("events", 1, new byte[0]);
      events.awaitAcknowledgment();
      return new MuxWebSocketTestClient(socket, carrier, session, events);
    } catch (IOException | RuntimeException failure) {
      session.close();
      throw failure;
    }
  }

  /** Add the generated release build parameter required by the client WebSocket endpoint. */
  public static URI withCurrentBuild(URI endpoint) throws IOException {
    String version;
    try (var resource = NodeMuxConnections.class.getResourceAsStream("release-version.txt")) {
      if (resource == null) {
        throw new IOException("Missing generated Studio release version for WebSocket test");
      }
      version = new String(resource.readAllBytes(), StandardCharsets.UTF_8).strip();
    }
    if (version.isEmpty() || version.equals("${project.version}")) {
      throw new IOException("Invalid generated Studio release version for WebSocket test");
    }
    String query = endpoint.getRawQuery();
    if (query != null) {
      for (String item : query.split("&")) {
        if (item.equals("build") || item.startsWith("build=")) {
          throw new IllegalArgumentException("Test WebSocket endpoint must not provide build");
        }
      }
    }
    String uri = endpoint.toString();
    return URI.create(uri + (query == null ? "?" : "&") + "build=" + version);
  }

  public static MuxSession connectNoise(
      HttpClient client, URI endpoint, PrivateKey localKey, byte[] remoteKey, byte[] auth)
      throws Exception {
    Carrier carrier = new Carrier(null);
    WebSocket socket =
        client
            .newWebSocketBuilder()
            .buildAsync(endpoint, carrier)
            .get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
    try {
      return MuxSession.initiateNoise(carrier, localKey, remoteKey, auth);
    } catch (RuntimeException failure) {
      socket.abort();
      throw failure;
    }
  }

  public MuxStream openStream(String name) throws IOException {
    return openStream(name, new byte[0]);
  }

  public MuxStream openStream(String name, byte[] parameters) throws IOException {
    return session.open(name, 1, parameters);
  }

  public SocketClose awaitSocketClose(long timeout, TimeUnit unit) throws Exception {
    return carrier.socketClose.get(timeout, unit);
  }

  public void sendRawEventBytes(byte[] bytes) throws IOException {
    events.output().write(bytes);
  }

  public boolean awaitEventsEnd(long timeout, TimeUnit unit) throws InterruptedException {
    return streamEnded.await(timeout, unit);
  }

  public boolean awaitEventsFin(long timeout, TimeUnit unit)
      throws InterruptedException, IOException {
    if (!awaitEventsEnd(timeout, unit)) {
      return false;
    }
    IOException failure = streamFailure.get();
    if (failure != null) {
      throw failure;
    }
    return true;
  }

  public void sendText(String message) throws IOException {
    byte[] bytes = message.getBytes(StandardCharsets.UTF_8);
    events
        .output()
        .write(ByteBuffer.allocate(4 + bytes.length).putInt(bytes.length).put(bytes).array());
  }

  public CompletableFuture<Void> sendText(String message, boolean last) {
    if (!last) {
      return CompletableFuture.failedFuture(
          new IllegalArgumentException("an application event must be sent as one message"));
    }
    try {
      sendText(message);
      return CompletableFuture.completedFuture(null);
    } catch (IOException e) {
      return CompletableFuture.failedFuture(e);
    }
  }

  public String nextText() throws Exception {
    String message = messages.poll(TIMEOUT_SECONDS, TimeUnit.SECONDS);
    if (message != null) {
      return message;
    }
    IOException failure = streamFailure.get();
    if (failure != null) {
      throw failure;
    }
    throw new AssertionError("expected a server event within " + TIMEOUT_SECONDS + "s");
  }

  public String pollText(long timeoutMillis) throws InterruptedException {
    return messages.poll(timeoutMillis, TimeUnit.MILLISECONDS);
  }

  public void sendClose() throws Exception {
    socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
  }

  public CompletableFuture<WebSocket> sendClose(int statusCode, String reason) {
    return socket.sendClose(statusCode, reason);
  }

  public void abort() {
    socket.abort();
    session.close();
    carrier.finish(new EOFException("WebSocket aborted"));
  }

  @Override
  public void close() throws Exception {
    try {
      if (!socket.isOutputClosed()) {
        sendClose();
      }
    } finally {
      session.close();
      carrier.finish(new EOFException("WebSocket closed"));
    }
  }

  private void readEvents() {
    try {
      readEvents(events.input(), messages);
    } catch (IOException e) {
      streamFailure.set(e);
    } finally {
      streamEnded.countDown();
    }
  }

  static void readEvents(InputStream source, BlockingQueue<String> messages) throws IOException {
    while (true) {
      byte[] header = source.readNBytes(Integer.BYTES);
      if (header.length == 0) {
        return;
      }
      if (header.length != Integer.BYTES) {
        throw new EOFException("truncated application event header");
      }
      int length = ByteBuffer.wrap(header).getInt();
      if (length < 0 || length > MAX_EVENT_BYTES) {
        throw new IOException(
            "invalid application event length: " + Integer.toUnsignedString(length));
      }
      byte[] payload = source.readNBytes(length);
      if (payload.length != length) {
        throw new EOFException("truncated application event");
      }
      messages.add(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(payload)).toString());
    }
  }

  private static final class Carrier implements WebSocket.Listener, MuxTransport {
    private final BlockingQueue<byte[]> inbound = new LinkedBlockingQueue<>();
    private final CompletableFuture<SocketClose> socketClose = new CompletableFuture<>();
    private final Consumer<Frame> observer;
    private final ByteArrayOutputStream observedRecord = new ByteArrayOutputStream();
    private volatile WebSocket socket;
    private volatile IOException terminal;
    private byte[] current;
    private int offset;

    private Carrier(Consumer<Frame> observer) {
      this.observer = observer;
    }

    @Override
    public void onOpen(WebSocket webSocket) {
      socket = webSocket;
      webSocket.request(1);
    }

    @Override
    public CompletionStage<?> onBinary(WebSocket webSocket, ByteBuffer data, boolean last) {
      byte[] bytes = new byte[data.remaining()];
      data.get(bytes);
      if (observer != null) {
        observedRecord.writeBytes(bytes);
        if (last) {
          ByteBuffer record = ByteBuffer.wrap(observedRecord.toByteArray());
          observedRecord.reset();
          try {
            if (record.remaining() < Short.BYTES
                || Short.toUnsignedInt(record.getShort()) != record.remaining()) {
              throw new IOException("expected one Mux record per WebSocket message");
            }
            byte[] body = new byte[record.remaining()];
            record.get(body);
            observer.accept(Frame.decode(body));
          } catch (IOException failure) {
            finish(failure);
          }
        }
      }
      inbound.add(bytes);
      webSocket.request(1);
      return CompletableFuture.completedFuture(null);
    }

    @Override
    public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
      finish(new IOException("unexpected text frame on Mux WebSocket"));
      webSocket.request(1);
      return CompletableFuture.completedFuture(null);
    }

    @Override
    public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
      finish(new EOFException("WebSocket closed: " + statusCode + " " + reason));
      socketClose.complete(new SocketClose(statusCode, reason));
      return CompletableFuture.completedFuture(null);
    }

    @Override
    public void onError(WebSocket webSocket, Throwable error) {
      finish(error instanceof IOException io ? io : new IOException(error));
      socketClose.completeExceptionally(error);
    }

    @Override
    public InputStream input() {
      return new InputStream() {
        @Override
        public int read() throws IOException {
          byte[] one = new byte[1];
          return read(one, 0, 1) < 0 ? -1 : Byte.toUnsignedInt(one[0]);
        }

        @Override
        public int read(byte[] bytes, int start, int length) throws IOException {
          if (length == 0) {
            return 0;
          }
          while (current == null || offset == current.length) {
            if (terminal != null && inbound.isEmpty()) {
              return -1;
            }
            try {
              current = inbound.poll(100, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
              throw new IOException("interrupted reading WebSocket", e);
            }
            offset = 0;
            if (current == null && terminal != null) {
              return -1;
            }
          }
          int count = Math.min(length, current.length - offset);
          System.arraycopy(current, offset, bytes, start, count);
          offset += count;
          return count;
        }
      };
    }

    @Override
    public OutputStream output() {
      return new OutputStream() {
        private final ByteArrayOutputStream record = new ByteArrayOutputStream();

        @Override
        public void write(int value) {
          record.write(value);
        }

        @Override
        public void write(byte[] bytes, int start, int length) {
          record.write(bytes, start, length);
        }

        @Override
        public void flush() throws IOException {
          WebSocket target = socket;
          if (target == null) {
            throw new IOException("WebSocket is not ready");
          }
          try {
            target
                .sendBinary(ByteBuffer.wrap(record.toByteArray()), true)
                .get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            record.reset();
          } catch (Exception e) {
            throw e instanceof IOException io
                ? io
                : new IOException("sending Mux record failed", e);
          }
        }

        @Override
        public void close() throws IOException {
          flush();
        }
      };
    }

    @Override
    public void close() {
      WebSocket target = socket;
      if (target != null) {
        target.abort();
      }
      finish(new EOFException("Mux carrier closed"));
    }

    private void finish(IOException failure) {
      if (terminal == null) {
        terminal = failure;
        inbound.add(new byte[0]);
      }
    }
  }
}
