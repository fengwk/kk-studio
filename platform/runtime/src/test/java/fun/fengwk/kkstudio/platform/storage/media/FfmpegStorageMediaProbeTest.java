package fun.fengwk.kkstudio.platform.storage.media;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.platform.settings.SystemSettingsSnapshot;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsTestFixture;
import fun.fengwk.kkstudio.platform.storage.ReadDeadline;
import fun.fengwk.kkstudio.platform.storage.error.StorageReadTimeoutException;
import fun.fengwk.kkstudio.platform.storage.s3.S3ObjectMetadata;
import fun.fengwk.kkstudio.platform.storage.s3.S3ObjectStream;
import fun.fengwk.kkstudio.platform.storage.s3.S3StorageService;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageMediaFacts;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;

class FfmpegStorageMediaProbeTest {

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
