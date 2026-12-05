// The Go reader accepts individual JSON lines below 8 MiB. OAR's synchronous
// observers cannot wait for stdout, so hold a bounded FIFO behind that stream.
export function frameWriter(stdout, onFailure, maxBytes = 8 << 20) {
  const queue = [];
  let queuedBytes = 0;
  let blocked = false;
  let failed = false;
  let flushing;

  function fail(error) {
    if (failed) return;
    failed = true;
    queue.length = 0;
    queuedBytes = 0;
    flushing?.resolve();
    onFailure(error);
    stdout.destroy();
  }

  stdout.on('error', fail);
  stdout.on('drain', () => {
    if (failed) return;
    blocked = false;
    while (queue.length && !blocked) {
      const frame = queue.shift();
      queuedBytes -= frame.length;
      blocked = !stdout.write(frame);
    }
    if (!blocked) {
      flushing?.resolve();
      flushing = undefined;
    }
  });

  return {
    write(line) {
      if (failed) return;
      const size = Buffer.byteLength(line);
      if (size >= maxBytes || queuedBytes + stdout.writableLength + size > maxBytes || queue.length >= 1024) {
        fail(new Error('bridge stdout buffer limit exceeded'));
        return;
      }
      if (blocked) {
        queue.push(Buffer.from(line));
        queuedBytes += size;
      } else {
        blocked = !stdout.write(line);
      }
    },
    flush() {
      if (!blocked || failed) return;
      flushing ??= Promise.withResolvers();
      return flushing.promise;
    },
  };
}
