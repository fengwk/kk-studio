package fun.fengwk.kkstudio.platform.storage.media;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.platform.harness.model.TestImages;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsTestFixture;
import fun.fengwk.kkstudio.platform.storage.ReadDeadline;
import fun.fengwk.kkstudio.platform.storage.error.StorageReadInterruptedException;
import fun.fengwk.kkstudio.platform.storage.error.StorageReadTimeoutException;
import fun.fengwk.kkstudio.platform.storage.s3.S3ObjectMetadata;
import fun.fengwk.kkstudio.platform.storage.s3.S3ObjectStream;
import fun.fengwk.kkstudio.platform.storage.s3.S3StorageService;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageMediaFacts;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardWatchEventKinds;
import java.time.Duration;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

class FfmpegStorageMediaProbeTest {

  // VP8X 的 24-bit canvas width-minus-one 从偏移 24 开始。
  private static final int CANVAS_WIDTH_OFFSET = 24;

  @TempDir Path tempDir;

  @Test
  void blockedTempDirectoryFailsWithoutFallback() throws IOException {
    Files.createFile(tempDir.resolve("absent-media-temp"));
    var error = assertThrows(UncheckedIOException.class, () -> probeWithoutBinary(false));
    assertEquals("failed to read S3 object for media probe", error.getMessage());
    assertInstanceOf(FileAlreadyExistsException.class, error.getCause());
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void lazyWalkFailurePreservesProbeOutcome(boolean truncated) {
    AtomicBoolean closed = new AtomicBoolean();
    Logger logger = (Logger) LoggerFactory.getLogger(MediaScratchFiles.class);
    ListAppender<ILoggingEvent> logs = new ListAppender<>();
    logs.start();
    logger.addAppender(logs);
    try (var files =
        mockStatic(
            Files.class,
            call -> {
              if (!call.getMethod().getName().equals("walk")) {
                return call.callRealMethod();
              }
              Path root = call.getArgument(0);
              Stream<?> walk = (Stream<?>) call.callRealMethod();
              return walk.peek(
                      path -> {
                        if (!root.equals(path)) {
                          throw new UncheckedIOException(new IOException("directory read failed"));
                        }
                      })
                  .onClose(() -> closed.set(true));
            })) {
      if (truncated) {
        var error = assertThrows(IllegalArgumentException.class, () -> probeWithoutBinary(true));
        assertTrue(error.getMessage().startsWith("probe size mismatch:"));
      } else {
        assertEquals(
            new StorageMediaFacts("text/plain", null, null, null), probeWithoutBinary(false));
      }
    } finally {
      logger.detachAppender(logs);
      logs.stop();
    }
    assertTrue(closed.get());
    assertEquals(1, logs.list.size());
    assertEquals(Level.WARN, logs.list.getFirst().getLevel());
    assertTrue(
        logs.list.getFirst().getFormattedMessage().contains("failed to walk temp path " + tempDir));
  }

  private StorageMediaFacts probeWithoutBinary(boolean truncated) {
    StorageMediaProperties properties = new StorageMediaProperties();
    properties.setTempDir(tempDir.resolve("absent-media-temp"));
    properties.setFfprobeBinary(tempDir.resolve("absent-ffprobe").toString());
    byte[] content = "plain-text-payload".getBytes(StandardCharsets.UTF_8);
    S3ObjectMetadata head = new S3ObjectMetadata(content.length, "text/plain");
    S3StorageService storageService = mock(S3StorageService.class);
    when(storageService.readObject(eq("blobs/probe.txt"), any(ReadDeadline.class)))
        .thenReturn(
            new S3ObjectStream(new ByteArrayInputStream(truncated ? new byte[0] : content), head));
    FfmpegStorageMediaProbe probe =
        new FfmpegStorageMediaProbe(
            properties,
            SystemSettingsTestFixture.snapshot(SystemSettingsTestFixture.DEFAULT),
            storageService,
            JsonMapper.builder().build());

    return probe.probe("blobs/probe.txt", head, ReadDeadline.after(Duration.ofSeconds(10)));
  }

  @Test
  void missingProbeBinaryFallsBackToHeadMetadata() {
    StorageMediaFacts facts = probeWithoutBinary(false);
    assertTrue(Files.isDirectory(tempDir.resolve("absent-media-temp")));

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

  /** 只将 libheif 可核验为静态 HEIC / 通用 HEIF 的主品牌交给独立 HEIF 探针。 */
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

  /** 只接受单行主图事实，拒绝非正尺寸、溢出、额外输出或非静态 HEIF MIME。 */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "image/heic 0 80\n",
        "image/heif 40 -80\n",
        "image/heic 2147483648 80\n",
        "image/heic 40 80\nimage/heic 80 40\n",
        "image/heic-sequence 40 80\n",
        "image/avif 40 80\n"
      })
  void heifProbeRequiresOneExactPrimaryWithPositiveSizeAndHeifMime(String output) {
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

  /** 模拟 webp_pipe 容器没有尺寸的 ffprobe 输出：从原始字节读取可大于第一帧的画布尺寸。 */
  @Test
  void webpPipeWithoutDimensionsUsesAnimationCanvasAndRejectsHeaderWithoutFrames()
      throws IOException {
    Path script = tempDir.resolve("ffprobe-webp-pipe");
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
    return probe(content, ffprobe, headType, Duration.ofSeconds(10));
  }

  private StorageMediaFacts probe(
      byte[] content, String ffprobe, String headType, Duration budget) {
    StorageMediaProperties properties = new StorageMediaProperties();
    properties.setTempDir(tempDir);
    properties.setFfprobeBinary(ffprobe);
    S3ObjectMetadata head = new S3ObjectMetadata(content.length, headType);
    S3StorageService storageService = mock(S3StorageService.class);
    when(storageService.readObject(eq("blobs/probe"), any(ReadDeadline.class)))
        .thenReturn(new S3ObjectStream(new ByteArrayInputStream(content), head));
    FfmpegStorageMediaProbe probe =
        new FfmpegStorageMediaProbe(
            properties,
            SystemSettingsTestFixture.snapshot(SystemSettingsTestFixture.DEFAULT),
            storageService,
            JsonMapper.builder().build());
    return probe.probe("blobs/probe", head, ReadDeadline.after(budget));
  }

  @ParameterizedTest
  @ValueSource(longs = {0, 104857601})
  void unsupportedSizeUsesHeadWithoutGet(long size) {
    S3StorageService storage = mock(S3StorageService.class);
    S3ObjectMetadata head = new S3ObjectMetadata(size, "text/plain");
    assertEquals(
        new StorageMediaFacts("text/plain", null, null, null),
        probeFor(storage).probe("key", head, ReadDeadline.after(Duration.ofSeconds(10))));
    verify(storage, never()).readObject(any(), any());
  }

  @Test
  void inclusiveLimitReadsObjectAndPropagatesBodyFailure() throws IOException {
    S3StorageService storage = mock(S3StorageService.class);
    S3ObjectMetadata head = new S3ObjectMetadata(104857600, "application/octet-stream");
    InputStream body = mock(InputStream.class);
    when(body.read(any(byte[].class), anyInt(), anyInt())).thenThrow(new IOException("broken"));
    when(storage.readObject(eq("key"), any(ReadDeadline.class)))
        .thenReturn(new S3ObjectStream(body, head));
    FfmpegStorageMediaProbe probe = probeFor(storage);
    assertThrows(
        UncheckedIOException.class,
        () -> probe.probe("key", head, ReadDeadline.after(Duration.ofSeconds(10))));
    try (var files = Files.list(tempDir)) {
      assertTrue(files.findAny().isEmpty());
    }
  }

  private FfmpegStorageMediaProbe probeFor(S3StorageService storage) {
    StorageMediaProperties properties = new StorageMediaProperties();
    properties.setTempDir(tempDir);
    return new FfmpegStorageMediaProbe(
        properties,
        SystemSettingsTestFixture.snapshot(SystemSettingsTestFixture.DEFAULT),
        storage,
        JsonMapper.builder().build());
  }

  @Test
  void subprocessCannotFallBackAfterOverallDeadline() throws IOException {
    Path script = writeSlowProbe();
    StorageReadTimeoutException timeout =
        assertThrows(
            StorageReadTimeoutException.class,
            () -> probe(new byte[] {1}, script.toString(), "text/plain", Duration.ofSeconds(2)));
    assertTrue(
        assertInstanceOf(IllegalStateException.class, timeout.getCause())
            .getMessage()
            .contains("Media process timed out"));
  }

  @Test
  void interruptingSubprocessPreservesCancellationAndReapsChild() throws Exception {
    Path script = writeSlowProbe();
    try (var watcher = script.getFileSystem().newWatchService()) {
      script.resolveSibling("signal").register(watcher, StandardWatchEventKinds.ENTRY_CREATE);
      var task =
          new FutureTask<Void>(
              () -> {
                StorageReadInterruptedException interrupted =
                    assertThrows(
                        StorageReadInterruptedException.class,
                        () -> probe(new byte[] {1}, script.toString(), "text/plain"));
                assertInstanceOf(InterruptedException.class, interrupted.getCause());
                assertTrue(Thread.currentThread().isInterrupted());
                return null;
              });
      Thread worker = Thread.ofPlatform().daemon().start(task);
      try {
        assertNotNull(watcher.poll(5, TimeUnit.SECONDS), "probe subprocess did not start");
        worker.interrupt();
        task.get(5, TimeUnit.SECONDS);
        long pid = Long.parseLong(Files.readString(script.resolveSibling("probe.pid")).strip());
        assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false));
      } finally {
        worker.interrupt();
        worker.join(5_000L);
      }
    }
  }

  private Path writeSlowProbe() throws IOException {
    Path dir = Files.createDirectory(tempDir.resolve("slow"));
    Files.createDirectory(dir.resolve("signal"));
    Path script =
        Files.writeString(
            dir.resolve("probe"),
            """
        #!/bin/sh
        echo $$ > "$0.pid"
        : > "${0%/*}/signal/ready"
        exec sleep 20
        """);
    assertTrue(script.toFile().setExecutable(true));
    return script;
  }

  /** 测试意图：硬截止已过期时探针必须立即以超时失败且不发起 S3 GET。 */
  @Test
  void expiredDeadlineFailsFastWithoutReadingS3() throws InterruptedException {
    StorageMediaProperties properties = new StorageMediaProperties();
    properties.setTempDir(tempDir);
    S3ObjectMetadata head = new S3ObjectMetadata(10, "image/png");
    S3StorageService storageService = mock(S3StorageService.class);
    FfmpegStorageMediaProbe probe =
        new FfmpegStorageMediaProbe(
            properties,
            SystemSettingsTestFixture.snapshot(SystemSettingsTestFixture.DEFAULT),
            storageService,
            JsonMapper.builder().build());
    ReadDeadline expired = ReadDeadline.after(Duration.ofMillis(1));
    Thread.sleep(15L);

    assertThrows(
        StorageReadTimeoutException.class, () -> probe.probe("blobs/late.png", head, expired));
    verify(storageService, never()).readObject(any(), any());
  }
}
