package fun.fengwk.kkstudio.web.daemon;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.mux.MuxTransport;
import fun.fengwk.kkstudio.platform.cluster.ClusterInternalAuthentication;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.Function;

/** Opens one authenticated WebSocket hop to the READY owner and exposes it as a byte transport. */
@Component
public final class RelayNodeClient {
  // Base64URL plus the route path remains below the cluster authentication path limit.
  static final int MAX_PARAMETERS = 5376;
  static final String RTC_QUERY_SUFFIX = "&rtc=1";
  static final int MAX_SDP_BYTES = 16 * 1024;
  private static final int MAX_RECEIVE_BYTES = 16 * 1024;
  private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
  private static final Duration WRITE_TIMEOUT = Duration.ofSeconds(10);

  private final ClusterInternalAuthentication authentication;
  private final HttpClient client;

  public RelayNodeClient(
      ClusterInternalAuthentication authentication,
      @Qualifier("clusterInternalHttpClient") HttpClient client) {
    this.authentication = Objects.requireNonNull(authentication, "authentication");
    this.client = Objects.requireNonNull(client, "client");
  }

  /**
   * Opens one signed, opaque byte-stream hop. Returns {@code null} only for an explicit 409
   * NOT_OWNER response; all other handshake, transport, and protocol failures are IO failures.
   */
  public MuxTransport open(ClusterOwnerRoute route, RelayTickets.Daemon target, byte[] params)
      throws IOException {
    return open(route, target, params, false);
  }

  Hop open(ClusterOwnerRoute route, RelayTickets.Daemon target, byte[] params, boolean rtc)
      throws IOException {
    Objects.requireNonNull(route, "route");
    Objects.requireNonNull(target, "target");
    Objects.requireNonNull(params, "params");
    if (route.local()) {
      throw new IllegalArgumentException("A local owner route cannot be relayed");
    }
    if (params.length > MAX_PARAMETERS) {
      throw new IllegalArgumentException("Relay parameters exceed the metadata limit");
    }
    String path = requestPath(target, params) + (rtc ? RTC_QUERY_SUFFIX : "");
    URI endpoint = endpoint(route.internalUrl(), path);
    Hop listener = new Hop(rtc);
    WebSocket.Builder builder = client.newWebSocketBuilder().connectTimeout(CONNECT_TIMEOUT);
    try {
      authentication.sign("GET", path, route.nodeInstanceId()).forEach(builder::header);
    } catch (RuntimeException failure) {
      throw new IOException("Unable to authenticate relay hop", failure);
    }
    CompletableFuture<WebSocket> opening = builder.buildAsync(endpoint, listener);
    try {
      WebSocket socket = opening.get(CONNECT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
      listener.attach(socket);
      return listener;
    } catch (InterruptedException interrupted) {
      opening.cancel(true);
      Thread.currentThread().interrupt();
      throw new InterruptedIOException("Interrupted opening relay hop");
    } catch (TimeoutException timeout) {
      opening.cancel(true);
      throw new IOException("Timed out opening relay hop", timeout);
    } catch (ExecutionException failure) {
      Throwable cause = failure.getCause();
      if (cause instanceof WebSocketHandshakeException handshake
          && handshake.getResponse().statusCode() == 409
          && handshake
              .getResponse()
              .headers()
              .firstValue("X-KK-Relay-Result")
              .filter("NOT_OWNER"::equals)
              .isPresent()) {
        return null;
      }
      throw new IOException("Relay hop handshake failed", cause);
    }
  }

  private static String requestPath(RelayTickets.Daemon target, byte[] params) {
    return "/internal/relay/"
        + target.environmentId()
        + "/"
        + target.generation()
        + "/"
        + target.instanceId()
        + "/"
        + target.publicKey()
        + "?metadata="
        + RelayTickets.encode(params);
  }

  private static URI endpoint(URI origin, String path) throws IOException {
    if (origin == null || origin.getHost() == null || origin.getRawUserInfo() != null) {
      throw new IOException("Invalid relay owner origin");
    }
    String scheme;
    if ("https".equalsIgnoreCase(origin.getScheme())) {
      scheme = "wss";
    } else {
      throw new IOException("Unsupported relay owner origin scheme");
    }
    try {
      int queryStart = path.indexOf('?');
      String rawPath = queryStart < 0 ? path : path.substring(0, queryStart);
      String rawQuery = queryStart < 0 ? null : path.substring(queryStart + 1);
      return new URI(scheme, null, origin.getHost(), origin.getPort(), rawPath, rawQuery, null);
    } catch (URISyntaxException invalid) {
      throw new IOException("Invalid relay owner origin", invalid);
    }
  }

  /** JDK callbacks are demand-driven and queue only a fixed amount of data. */
  static final class Hop implements WebSocket.Listener, MuxTransport {
    private final boolean rtc;
    private final Object writeLock = new Object();
    private final StringBuilder text = new StringBuilder();
    private Consumer<String> answer;
    private boolean answered;
    private boolean binaryStarted;
    private int selection = -1;
    private long bytesSent;
    private ByteBuffer pending;
    private boolean closed;
    private WebSocket socket;
    private CompletableFuture<WebSocket> writing;

    Hop(boolean rtc) {
      this.rtc = rtc;
    }

    void offer(String sdp, Consumer<String> reply) {
      Thread.startVirtualThread(
          () -> {
            synchronized (writeLock) {
              synchronized (this) {
                if (!rtc || closed || binaryStarted) {
                  return;
                }
                answer = reply;
              }
              try {
                send(ws -> ws.sendText(sdp, true));
              } catch (IOException failure) {
                close();
              }
            }
          });
    }

    @Override
    public void onOpen(WebSocket webSocket) {
      synchronized (this) {
        socket = webSocket;
      }
      webSocket.request(1);
    }

    void attach(WebSocket webSocket) {
      synchronized (this) {
        if (socket == null) {
          socket = webSocket;
        }
      }
    }

    @Override
    public CompletionStage<?> onBinary(WebSocket webSocket, ByteBuffer data, boolean last) {
      boolean invalid;
      synchronized (this) {
        int count = data.remaining();
        invalid = closed || pending != null || count > MAX_RECEIVE_BYTES;
        if (!invalid && count > 0) {
          pending = ByteBuffer.allocate(count);
          pending.put(data.duplicate()).flip();
          notifyAll();
        } else if (!invalid) {
          webSocket.request(1);
        }
      }
      if (invalid) {
        closeSocket(WebSocket.NORMAL_CLOSURE, "Invalid relay chunk");
      }
      return CompletableFuture.completedFuture(null);
    }

    @Override
    public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
      Consumer<String> reply = null;
      String sdp = null;
      boolean invalid;
      synchronized (this) {
        invalid =
            !rtc || answered || answer == null || data.length() > MAX_SDP_BYTES - text.length();
        if (!invalid) {
          text.append(data);
          if (last) {
            sdp = text.toString();
            text.setLength(0);
            invalid = sdp.isEmpty() || sdp.getBytes(StandardCharsets.UTF_8).length > MAX_SDP_BYTES;
            answered = true;
            reply = binaryStarted || closed ? null : answer;
            answer = null;
          }
        }
      }
      if (invalid) {
        closeSocket(WebSocket.NORMAL_CLOSURE, "Unexpected relay text frame");
      } else {
        webSocket.request(1);
        if (reply != null) {
          var callback = reply;
          var description = sdp;
          Thread.startVirtualThread(() -> callback.accept(description));
        }
      }
      return CompletableFuture.completedFuture(null);
    }

    @Override
    public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
      synchronized (this) {
        closed = true;
        notifyAll();
        if (writing != null) {
          writing.completeExceptionally(new IOException("Relay WebSocket closed"));
        }
      }
      return CompletableFuture.completedFuture(null);
    }

    @Override
    public void onError(WebSocket webSocket, Throwable error) {
      synchronized (this) {
        closed = true;
        notifyAll();
        if (writing != null) {
          writing.completeExceptionally(error);
        }
      }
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
        public int read(byte[] bytes, int offset, int length) throws IOException {
          Objects.checkFromIndexSize(offset, length, bytes.length);
          synchronized (Hop.this) {
            if (length == 0) {
              return 0;
            }
            while (pending == null && !closed) {
              try {
                Hop.this.wait();
              } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("Interrupted waiting for relay bytes");
              }
            }
            // A remote close/error preserves the already received chunk; local close discards it.
            if (pending == null) {
              return -1;
            }
            int count = Math.min(length, pending.remaining());
            pending.get(bytes, offset, count);
            if (!pending.hasRemaining()) {
              pending = null;
              if (!closed) {
                socket.request(1);
              }
            }
            return count;
          }
        }
      };
    }

    @Override
    public OutputStream output() {
      return new OutputStream() {
        @Override
        public void write(int value) throws IOException {
          byte[] one = {(byte) value};
          write(one, 0, 1);
        }

        @Override
        public void write(byte[] bytes, int offset, int length) throws IOException {
          Objects.checkFromIndexSize(offset, length, bytes.length);
          if (length == 0) {
            return;
          }
          synchronized (writeLock) {
            synchronized (Hop.this) {
              binaryStarted = true;
            }
            send(ws -> ws.sendBinary(ByteBuffer.wrap(bytes, offset, length), true));
            if (rtc && bytesSent == 0) {
              selection = Byte.toUnsignedInt(bytes[offset]);
            }
            bytesSent += length;
          }
        }
      };
    }

    // Read after the bridge has finished both pumps. Never include SDP or ticket data.
    synchronized String carrierSummary() {
      return "selection=" + selection + " relayBytes=" + bytesSent + " answered=" + answered;
    }

    private void send(Function<WebSocket, CompletableFuture<WebSocket>> write) throws IOException {
      WebSocket current;
      CompletableFuture<WebSocket> sent = new CompletableFuture<>();
      synchronized (this) {
        if (closed || socket == null) {
          throw new IOException("Relay WebSocket closed");
        }
        current = socket;
        writing = sent;
      }
      try {
        write
            .apply(current)
            .whenComplete(
                (webSocket, failure) -> {
                  if (failure == null) {
                    sent.complete(webSocket);
                  } else {
                    sent.completeExceptionally(failure);
                  }
                });
        sent.get(WRITE_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new InterruptedIOException("Interrupted sending relay bytes");
      } catch (ExecutionException | TimeoutException failure) {
        throw new IOException("Relay WebSocket write failed", failure);
      } finally {
        synchronized (this) {
          writing = null;
        }
      }
    }

    @Override
    public void close() {
      closeSocket(WebSocket.NORMAL_CLOSURE, "Relay ended");
    }

    private void closeSocket(int status, String reason) {
      WebSocket current;
      synchronized (this) {
        pending = null;
        if (closed) {
          return;
        }
        closed = true;
        notifyAll();
        if (writing != null) {
          writing.completeExceptionally(new IOException("Relay WebSocket closed"));
        }
        current = socket;
      }
      if (current != null) {
        current
            .sendClose(status, reason)
            .orTimeout(1, TimeUnit.SECONDS)
            .whenComplete((ignored, failure) -> current.abort());
      }
    }
  }
}
