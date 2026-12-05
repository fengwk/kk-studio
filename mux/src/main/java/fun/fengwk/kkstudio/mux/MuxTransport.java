package fun.fengwk.kkstudio.mux;

import java.io.Closeable;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Ordered full-duplex byte carrier. One reader and one writer may operate concurrently; closing the
 * carrier must promptly unblock both, even if the peer stops reading or writing.
 */
public interface MuxTransport extends Closeable {
  InputStream input();

  OutputStream output();
}
