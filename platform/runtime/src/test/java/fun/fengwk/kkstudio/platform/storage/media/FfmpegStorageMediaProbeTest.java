package fun.fengwk.kkstudio.platform.storage.media;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.platform.harness.model.TestImages;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsSnapshot;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsTestFixture;
import fun.fengwk.kkstudio.platform.storage.ReadDeadline;
import fun.fengwk.kkstudio.platform.storage.error.StorageReadTimeoutException;
import fun.fengwk.kkstudio.platform.storage.s3.S3ObjectMetadata;
import fun.fengwk.kkstudio.platform.storage.s3.S3ObjectStream;
import fun.fengwk.kkstudio.platform.storage.s3.S3StorageService;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageMediaFacts;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.Objects;

class FfmpegStorageMediaProbeTest {

  // VP8X 的 24-bit canvas width-minus-one 从偏移 24 开始。
  private static final int CANVAS_WIDTH_OFFSET = 24;

  @TempDir Path tempDir;

  /** 测试意图：媒体临时目录缺失是部署错配，探针必须回退 HEAD 元数据而不是让整条上传确认失败。 */
  @Test
  void missingTempDirectoryFallsBackToHeadMetadata() {
    StorageMediaProperties properties = new StorageMediaProperties();
    properties.setTempDir(tempDir.resolve("absent-media-temp"));
    // 不存在的二进制：即使临时目录可用，探测也会在内层 try 内失败并走回退分支。
    properties.setFfprobeBinary("kk-studio-absent-ffprobe");
    byte[] content = "plain-text-payload".getBytes(StandardCharsets.UTF_8);
    S3ObjectMetadata head = new S3ObjectMetadata(content.length, "text/plain", "etag");
    S3StorageService storageService = mock(S3StorageService.class);
    when(storageService.readObject(eq("blobs/probe.txt"), any(ReadDeadline.class)))
        .thenReturn(new S3ObjectStream(new ByteArrayInputStream(content), head));
    FfmpegStorageMediaProbe probe =
        new FfmpegStorageMediaProbe(
            properties,
            new SystemSettingsSnapshot(SystemSettingsTestFixture.DEFAULT),
            storageService,
            JsonMapper.builder().build());

    StorageMediaFacts facts =
        probe.probe("blobs/probe.txt", head, ReadDeadline.after(Duration.ofSeconds(10)));

    assertEquals(
        "text/plain", facts.mediaType(), "probe failure must fall back to HEAD media type");
    assertNull(facts.width(), "HEAD fallback carries no pixel width");
    assertNull(facts.height(), "HEAD fallback carries no pixel height");
    assertNull(facts.durationMs(), "HEAD fallback carries no duration");
  }

  /** 同样的 JPEG 编码宽高，只有实际 EXIF 方向要求时才交换显示宽高。 */
  @ParameterizedTest
  @CsvSource({"1,16,12", "6,12,16"})
  void jpegDimensionsFollowExifOrientation(int orientation, long width, long height) {
    StorageMediaFacts facts = probe(TestImages.jpeg(16, 12, orientation), "ffprobe");
    assertEquals(new StorageMediaFacts("image/jpeg", width, height, null), facts);
  }

  /** 从真实容器确认 MIME 和主图显示尺寸；rotated.heif 只替换了 HEIC 夹具的 ftyp 主品牌。 */
  @ParameterizedTest
  @CsvSource({
    "primary-second.heic,image/heic,80,40",
    "rotated.heic,image/heic,40,80",
    "rotated.heif,image/heif,40,80"
  })
  void heifUsesPrimaryDisplayDimensions(String fixture, String mime, long width, long height)
      throws IOException {
    assertEquals(
        new StorageMediaFacts(mime, width, height, null),
        probe(readFixture(fixture), "absent-ffprobe-for-heif", "image/png"));
  }

  /** 只将 libheif 可核验为静态 HEIC / 通用 HEIF 的主品牌交给 heif-info。 */
  @ParameterizedTest
  @CsvSource({"heim,true", "heis,true", "hevc,false", "hevx,false", "msf1,false"})
  void heifDispatchUsesStaticImageMajorBrands(String brand, boolean candidate) throws IOException {
    byte[] content = readFixture("rotated.heic");
    System.arraycopy(brand.getBytes(StandardCharsets.US_ASCII), 0, content, 8, 4);
    Path original = Files.write(tempDir.resolve("original"), content);
    assertEquals(candidate, HeifMediaProbe.isCandidate(original));
  }

  /** 即使 HEAD 声明 HEIC，合法的 ftyp 也只是候选，不能替代主图验证。 */
  @Test
  void heicFtypWithoutImageProvidesNoDimensions() throws IOException {
    byte[] content = Arrays.copyOf(readFixture("primary-second.heic"), 28);
    assertEquals(
        new StorageMediaFacts("image/heic", null, null, null),
        probe(content, "absent-ffprobe-for-heic", "image/heic"));
  }

  /** 缩略图、非正尺寸、重复主图或其它 MIME 都不能提供 HEIF 事实。 */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "MIME type: image/heic\n  image: 40x80 (id=1), primary\nimage: 32x24 (id=2)",
        "MIME type: image/heic\nimage: 0x80 (id=1), primary",
        "MIME type: image/heic\nimage: 40x80 (id=1), primary\nimage: 80x40 (id=2), primary",
        "MIME type: image/avif\nimage: 40x80 (id=1), primary"
      })
  void heifInfoRequiresOneExactPrimaryWithPositiveSizeAndHeifMime(String output) {
    assertThrows(IllegalArgumentException.class, () -> HeifMediaProbe.parse(output));
  }

  private byte[] readFixture(String filename) throws IOException {
    try (InputStream input = Objects.requireNonNull(getClass().getResourceAsStream(filename))) {
      return input.readAllBytes();
    }
  }

  /** 真实 ffprobe 路径报告整图画布，即使它比首帧大、HEAD 也未声明图片 MIME。 */
  @Test
  void ffprobeRecognizesAnimatedWebp() throws IOException {
    byte[] content = animatedWebp();
    assertEquals(
        new StorageMediaFacts("image/webp", 2000L, 1000L, null), probe(content, "ffprobe"));
    content[CANVAS_WIDTH_OFFSET]++;
    assertEquals(
        new StorageMediaFacts("image/webp", 2001L, 1000L, null), probe(content, "ffprobe"));
  }

  /** 模拟旧版本只识别容器的输出；画布可大于第一帧，且尺寸必须来自原始字节。 */
  @Test
  void legacyFfprobeUsesAnimationCanvasAndRejectsHeaderWithoutFrames() throws IOException {
    Path script = tempDir.resolve("ffprobe-legacy");
    Files.writeString(
        script,
        """
        #!/bin/sh
        printf '%s\\n' '{"streams":[{"codec_type":"video","codec_name":"webp","width":0,"height":0}],"format":{"format_name":"webp_pipe"}}'
        """);
    assertTrue(script.toFile().setExecutable(true));
    byte[] content = animatedWebp();
    // 仅增大画布，不改帧矩形。
    content[CANVAS_WIDTH_OFFSET]++;
    assertEquals(
        new StorageMediaFacts("image/webp", 2001L, 1000L, null), probe(content, script.toString()));

    // 伪造带同样尺寸的 VP8X，保留完整 RIFF/VP8X 头但移除所有帧。
    byte[] headerOnly = Arrays.copyOf(content, 30);
    headerOnly[4] = 22;
    headerOnly[5] = 0;
    StorageMediaFacts fallback =
        new StorageMediaFacts("application/octet-stream", null, null, null);
    assertEquals(fallback, probe(headerOnly, script.toString()));

    // 假报一个装不下首帧的画布，也不能得到尺寸。
    content[CANVAS_WIDTH_OFFSET] -= 2;
    assertEquals(fallback, probe(content, script.toString()));
    content[CANVAS_WIDTH_OFFSET] += 2;

    // 保留容器与帧头，破坏第一个 VP8 关键帧的起始码，也不能得到尺寸。
    content[79] = 0;
    assertEquals(fallback, probe(content, script.toString()));
  }

  private byte[] animatedWebp() throws IOException {
    try (InputStream input =
        Objects.requireNonNull(
            getClass()
                .getResourceAsStream(
                    "/fun/fengwk/kkstudio/platform/harness/model/images/animated-2000x1000.webp"))) {
      return input.readAllBytes();
    }
  }

  private StorageMediaFacts probe(byte[] content, String ffprobe) {
    return probe(content, ffprobe, "application/octet-stream");
  }

  private StorageMediaFacts probe(byte[] content, String ffprobe, String headType) {
    StorageMediaProperties properties = new StorageMediaProperties();
    properties.setTempDir(tempDir);
    properties.setFfprobeBinary(ffprobe);
    S3ObjectMetadata head = new S3ObjectMetadata(content.length, headType, "etag");
    S3StorageService storageService = mock(S3StorageService.class);
    when(storageService.readObject(eq("blobs/probe"), any(ReadDeadline.class)))
        .thenReturn(new S3ObjectStream(new ByteArrayInputStream(content), head));
    FfmpegStorageMediaProbe probe =
        new FfmpegStorageMediaProbe(
            properties,
            new SystemSettingsSnapshot(SystemSettingsTestFixture.DEFAULT),
            storageService,
            JsonMapper.builder().build());
    return probe.probe("blobs/probe", head, ReadDeadline.after(Duration.ofSeconds(10)));
  }

  /** 测试意图：硬截止已过期时探针必须立即以超时失败且不发起 S3 GET。 */
  @Test
  void expiredDeadlineFailsFastWithoutReadingS3() throws InterruptedException {
    StorageMediaProperties properties = new StorageMediaProperties();
    properties.setTempDir(tempDir);
    S3ObjectMetadata head = new S3ObjectMetadata(10, "image/png", "etag");
    S3StorageService storageService = mock(S3StorageService.class);
    FfmpegStorageMediaProbe probe =
        new FfmpegStorageMediaProbe(
            properties,
            new SystemSettingsSnapshot(SystemSettingsTestFixture.DEFAULT),
            storageService,
            JsonMapper.builder().build());
    ReadDeadline expired = ReadDeadline.after(Duration.ofMillis(1));
    Thread.sleep(15L);

    assertThrows(
        StorageReadTimeoutException.class, () -> probe.probe("blobs/late.png", head, expired));
    verify(storageService, never()).readObject(any(), any());
  }
}
