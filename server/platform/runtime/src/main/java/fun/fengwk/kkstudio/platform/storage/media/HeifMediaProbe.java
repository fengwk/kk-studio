package fun.fengwk.kkstudio.platform.storage.media;

import fun.fengwk.kkstudio.platform.storage.service.model.StorageMediaFacts;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 用 libheif 读取主图应用裁剪和方向后的显示尺寸，不解码像素。 */
final class HeifMediaProbe {

  private static final int FTYP = 0x66747970;
  // libheif 分别将这些主品牌映射为静态 HEIC 或通用 HEIF，不包含图像序列。
  private static final Set<String> HEIF_BRANDS = Set.of("heic", "heix", "heim", "heis", "mif1");
  private static final String BINARY = "kk-studio-heif-probe";
  private static final int MAX_OUTPUT_BYTES = 64;
  private static final Pattern PRIMARY_IMAGE =
      Pattern.compile("(image/hei[cf]) ([1-9][0-9]{0,9}) ([1-9][0-9]{0,9})\n");

  private HeifMediaProbe() {}

  /** 只读取起始 ftyp 的固定前缀；brand 仅用于选择探针，不是 MIME 事实。 */
  static boolean isCandidate(Path original) {
    try (InputStream input = Files.newInputStream(original)) {
      byte[] prefix = input.readNBytes(12);
      if (prefix.length != 12) {
        return false;
      }
      ByteBuffer header = ByteBuffer.wrap(prefix);
      long boxSize = Integer.toUnsignedLong(header.getInt());
      return header.getInt() == FTYP
          && boxSize >= 16
          && boxSize % 4 == 0
          && HEIF_BRANDS.contains(new String(prefix, 8, 4, StandardCharsets.US_ASCII))
          && boxSize <= Files.size(original);
    } catch (IOException error) {
      throw new UncheckedIOException("failed to read HEIF candidate header", error);
    }
  }

  static StorageMediaFacts probe(
      MediaProcessRunner runner, Path original, Path workDir, Duration timeout) {
    Path stdout = workDir.resolve("heif-probe.txt");
    runner.run(
        List.of(BINARY, original.toAbsolutePath().toString()),
        stdout,
        workDir.resolve("heif-probe.err"),
        timeout);
    try (InputStream input = Files.newInputStream(stdout)) {
      byte[] bytes = input.readNBytes(MAX_OUTPUT_BYTES + 1);
      if (bytes.length > MAX_OUTPUT_BYTES) {
        throw new IllegalArgumentException("HEIF probe output exceeds the probe limit");
      }
      return parse(new String(bytes, StandardCharsets.UTF_8));
    } catch (IOException error) {
      throw new UncheckedIOException("failed to read HEIF probe output", error);
    }
  }

  static StorageMediaFacts parse(String output) {
    Matcher match = PRIMARY_IMAGE.matcher(output);
    if (!match.matches()) {
      throw new IllegalArgumentException("invalid HEIF primary image facts");
    }
    long width = Integer.parseInt(match.group(2));
    long height = Integer.parseInt(match.group(3));
    return new StorageMediaFacts(match.group(1), width, height, null);
  }
}
