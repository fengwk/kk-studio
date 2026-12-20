package fun.fengwk.kkstudio.platform.storage.media;

import fun.fengwk.kkstudio.platform.storage.ReadDeadline;
import fun.fengwk.kkstudio.platform.storage.error.StorageReadTimeoutException;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageMediaFacts;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.io.UncheckedIOException;
import java.nio.file.Path;

/** ffprobe 仅报告 webp_pipe 且未给出画布尺寸时，从有界 WebP 文件的 VP8X 块读取画布尺寸，不解码像素。 */
final class WebpAnimationCanvas {

  private WebpAnimationCanvas() {}

  static StorageMediaFacts probe(Path original, ReadDeadline deadline) {
    try (RandomAccessFile input = new RandomAccessFile(original.toFile(), "r")) {
      if (input.readInt() != 0x52494646 /* RIFF */) {
        throw new IllegalArgumentException("WebP is missing the RIFF header");
      }
      long riffEnd = 8 + readUint32LE(input);
      if (riffEnd < 30
          || riffEnd > input.length()
          || input.readInt() != 0x57454250 /* WEBP */
          || input.readInt() != 0x56503858 /* VP8X */
          || readUint32LE(input) != 10
          || (input.readInt() & 0x02000000) == 0) {
        throw new IllegalArgumentException("WebP is missing a valid animation canvas header");
      }
      long width = 1L + readUint24LE(input);
      long height = 1L + readUint24LE(input);
      // 至少存在一个有界动画帧，不能仅凭带动画标志的 VP8X 头产出事实。
      boolean foundAnimationHeader = false;
      while (input.getFilePointer() + 8 <= riffEnd) {
        if (deadline.isExpired()) {
          throw new StorageReadTimeoutException("media probe deadline exceeded reading WebP");
        }
        int chunk = input.readInt();
        long size = readUint32LE(input);
        long next = input.getFilePointer() + size + (size & 1);
        if (next > riffEnd) {
          break;
        }
        if (chunk == 0x414E494D /* ANIM */ && size == 6) {
          foundAnimationHeader = true;
        } else if (chunk == 0x414E4D46 /* ANMF */ && foundAnimationHeader && size > 24) {
          int x = 2 * readUint24LE(input);
          int y = 2 * readUint24LE(input);
          if (x + 1 + readUint24LE(input) > width || y + 1 + readUint24LE(input) > height) {
            throw new IllegalArgumentException("WebP animation frame exceeds the canvas");
          }
          input.skipBytes(4); // duration 和标志位
          if (hasWebpFrameBitstream(input, next - (size & 1))) {
            return new StorageMediaFacts("image/webp", width, height, null);
          }
          break;
        }
        input.seek(next);
      }
      throw new IllegalArgumentException("WebP is missing a bounded animation frame");
    } catch (IOException error) {
      throw new UncheckedIOException("failed to read WebP animation header", error);
    }
  }

  private static boolean hasWebpFrameBitstream(RandomAccessFile input, long frameEnd)
      throws IOException {
    int chunk = input.readInt();
    long size = readUint32LE(input);
    if (chunk == 0x414C5048 /* ALPH */) {
      long bitstream = input.getFilePointer() + size + (size & 1);
      if (bitstream + 8 > frameEnd) {
        return false;
      }
      input.seek(bitstream);
      chunk = input.readInt();
      size = readUint32LE(input);
    }
    if (input.getFilePointer() + size + (size & 1) > frameEnd) {
      return false;
    }
    if (chunk == 0x56503820 /* VP8 */ && size >= 10) {
      input.skipBytes(3); // frame tag
      return readUint24LE(input) == 0x2A019D; // key-frame start code
    }
    return chunk == 0x5650384C /* VP8L */ && size >= 5 && input.readUnsignedByte() == 0x2F;
  }

  private static long readUint32LE(RandomAccessFile input) throws IOException {
    return Integer.toUnsignedLong(Integer.reverseBytes(input.readInt()));
  }

  private static int readUint24LE(RandomAccessFile input) throws IOException {
    return input.readUnsignedByte()
        | (input.readUnsignedByte() << 8)
        | (input.readUnsignedByte() << 16);
  }
}
