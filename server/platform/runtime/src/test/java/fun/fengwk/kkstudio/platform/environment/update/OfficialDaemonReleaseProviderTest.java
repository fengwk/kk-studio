package fun.fengwk.kkstudio.platform.environment.update;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.platform.daemon.DaemonArchitecture;
import fun.fengwk.kkstudio.platform.daemon.DaemonOperatingSystem;
import fun.fengwk.kkstudio.platform.daemon.DaemonUpdateArtifact;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 意图：官方发布解析必须只接受「非草稿、tag 匹配、目标 os/arch 五件套资产齐全、制品地址就是官方地址」的完整发布，且官方校验文件必须可读并能解析出摘要（摘要不对外输出）；
 * 任何不完整、平台不匹配或可疑的元数据都收敛为不可用，绝不回退到任意版本、任意 URL 或其他平台归档。
 */
class OfficialDaemonReleaseProviderTest {

  private static final String VERSION = "1.0.9";
  private static final String TAG = "v1.0.9";
  private static final String SHA = "a".repeat(64);
  private static final DaemonOperatingSystem OS = DaemonOperatingSystem.LINUX;
  private static final DaemonArchitecture ARCH = DaemonArchitecture.AMD64;
  private static final String ARTIFACT = "kk-cli-v1.0.9-linux-amd64.tar.gz";
  private static final String ARTIFACT_URL = DaemonUpdateArtifact.artifactUrl(VERSION, OS, ARCH);
  private static final String DOWNLOAD_BASE =
      "https://github.com/fengwk/kk-studio/releases/download/v1.0.9/";

  private static final List<String> COMPLETE_ASSETS =
      List.of(
          ARTIFACT,
          ARTIFACT + ".sha256",
          "kk-cli-v1.0.9-linux-amd64.json",
          "LICENSE",
          "THIRD_PARTY_NOTICES");

  @Test
  void resolvesCompleteNonDraftRelease() {
    FakeFeed feed =
        new FakeFeed(release(false, TAG, COMPLETE_ASSETS, ARTIFACT_URL), SHA + "  " + ARTIFACT);

    Optional<DaemonReleaseTarget> target =
        new OfficialDaemonReleaseProvider(feed, VERSION).resolveTarget(OS, ARCH);

    assertTrue(target.isPresent());
    assertEquals(VERSION, target.get().targetVersion());
    assertEquals(TAG, feed.requestedTag);
  }

  @Test
  void coalescesConcurrentRequestsForSamePlatform() throws Exception {
    var feed = mock(OfficialDaemonReleaseProvider.OfficialReleaseFeed.class);
    var fetching = new CountDownLatch(1);
    var resume = new CountDownLatch(1);
    when(feed.readTagRelease(TAG))
        .thenAnswer(
            invocation -> {
              fetching.countDown();
              assertTrue(resume.await(10, TimeUnit.SECONDS));
              return Optional.of(release(false, TAG, COMPLETE_ASSETS, ARTIFACT_URL));
            });
    String checksum = DaemonUpdateArtifact.checksumUrl(VERSION, OS, ARCH);
    when(feed.readAsset(checksum)).thenReturn(Optional.of(SHA));
    var provider = new OfficialDaemonReleaseProvider(feed, VERSION);
    var first = new FutureTask<>(() -> provider.resolveTarget(OS, ARCH));
    var second = new FutureTask<>(() -> provider.resolveTarget(DaemonOperatingSystem.WSL, ARCH));
    Thread.startVirtualThread(first);
    try {
      assertTrue(fetching.await(5, TimeUnit.SECONDS));
      Thread waiter = Thread.startVirtualThread(second);
      // 确认第二个请求已等待首个请求，而非直接命中完成后的缓存。
      await()
          .atMost(5, TimeUnit.SECONDS)
          .until(
              () ->
                  waiter.getState() == Thread.State.WAITING
                      || waiter.getState() == Thread.State.BLOCKED);
    } finally {
      resume.countDown();
    }
    assertEquals(VERSION, first.get(5, TimeUnit.SECONDS).orElseThrow().targetVersion());
    assertEquals(VERSION, second.get(5, TimeUnit.SECONDS).orElseThrow().targetVersion());
    verify(feed).readTagRelease(TAG);
    verify(feed).readAsset(checksum);
  }

  @Test
  void rejectsDraft() {
    FakeFeed feed = new FakeFeed(release(true, TAG, COMPLETE_ASSETS, ARTIFACT_URL), SHA);
    assertTrue(new OfficialDaemonReleaseProvider(feed, VERSION).resolveTarget(OS, ARCH).isEmpty());
  }

  @Test
  void rejectsTagMismatch() {
    FakeFeed feed = new FakeFeed(release(false, "v9.9.9", COMPLETE_ASSETS, ARTIFACT_URL), SHA);
    assertTrue(new OfficialDaemonReleaseProvider(feed, VERSION).resolveTarget(OS, ARCH).isEmpty());
  }

  @Test
  void rejectsIncompleteAssetSet() {
    List<String> missingNotices = new ArrayList<>(COMPLETE_ASSETS);
    missingNotices.remove("THIRD_PARTY_NOTICES");
    FakeFeed feed = new FakeFeed(release(false, TAG, missingNotices, ARTIFACT_URL), SHA);
    assertTrue(new OfficialDaemonReleaseProvider(feed, VERSION).resolveTarget(OS, ARCH).isEmpty());
  }

  @Test
  void rejectsArtifactUrlThatIsNotTheOfficialUrl() {
    FakeFeed feed =
        new FakeFeed(
            release(false, TAG, COMPLETE_ASSETS, "https://evil.example/daemon.tar.gz"), SHA);
    assertTrue(new OfficialDaemonReleaseProvider(feed, VERSION).resolveTarget(OS, ARCH).isEmpty());
  }

  @Test
  void rejectsMalformedChecksum() {
    FakeFeed feed =
        new FakeFeed(release(false, TAG, COMPLETE_ASSETS, ARTIFACT_URL), "not-a-digest");
    assertTrue(new OfficialDaemonReleaseProvider(feed, VERSION).resolveTarget(OS, ARCH).isEmpty());
  }

  @Test
  void unavailableWhenPackagedVersionIsMissing() {
    FakeFeed feed = new FakeFeed(release(false, TAG, COMPLETE_ASSETS, ARTIFACT_URL), SHA);
    assertTrue(new OfficialDaemonReleaseProvider(feed, "").resolveTarget(OS, ARCH).isEmpty());
  }

  @Test
  void unavailableWhenMetadataIsMissing() {
    FakeFeed feed = new FakeFeed(null, SHA);
    assertTrue(new OfficialDaemonReleaseProvider(feed, VERSION).resolveTarget(OS, ARCH).isEmpty());
  }

  /** 目标平台不在官方发布矩阵（windows-arm64）时不可用，且绝不回退到其他平台归档。 */
  @Test
  void unavailableForUnsupportedPlatform() {
    FakeFeed feed = new FakeFeed(release(false, TAG, COMPLETE_ASSETS, ARTIFACT_URL), SHA);
    assertTrue(
        new OfficialDaemonReleaseProvider(feed, VERSION)
            .resolveTarget(DaemonOperatingSystem.WINDOWS, DaemonArchitecture.ARM64)
            .isEmpty());
    assertEquals(0, feed.tagReads);
    assertEquals(0, feed.assetReads);
  }

  /** 元数据只提供别的平台归档时不可用：必须严格按目标 os/arch 匹配。 */
  @Test
  void unavailableWhenOnlyAnotherPlatformArtifactIsPublished() {
    FakeFeed feed = new FakeFeed(release(false, TAG, COMPLETE_ASSETS, ARTIFACT_URL), SHA);
    assertTrue(
        new OfficialDaemonReleaseProvider(feed, VERSION)
            .resolveTarget(DaemonOperatingSystem.MACOS, DaemonArchitecture.ARM64)
            .isEmpty());
  }

  /** 成功解析结果在短期 TTL 内命中内存缓存（Linux 与 WSL 共享同一归档键），到期后重新探测。 */
  @Test
  void cachesPositiveResolutionWithinTtlAndRefreshesAfterExpiry() {
    MutableClock clock = new MutableClock(Instant.parse("2026-08-05T00:00:00Z"));
    FakeFeed feed =
        new FakeFeed(release(false, TAG, COMPLETE_ASSETS, ARTIFACT_URL), SHA + "  " + ARTIFACT);
    OfficialDaemonReleaseProvider provider =
        new OfficialDaemonReleaseProvider(feed, VERSION, clock);

    assertEquals(VERSION, provider.resolveTarget(OS, ARCH).orElseThrow().targetVersion());
    assertEquals(
        VERSION,
        provider.resolveTarget(DaemonOperatingSystem.WSL, ARCH).orElseThrow().targetVersion());
    assertEquals(1, feed.tagReads);
    assertEquals(1, feed.assetReads);

    clock.advanceSeconds(OfficialDaemonReleaseProvider.POSITIVE_CACHE_TTL.toSeconds() - 1);
    assertEquals(VERSION, provider.resolveTarget(OS, ARCH).orElseThrow().targetVersion());
    assertEquals(1, feed.tagReads);
    assertEquals(1, feed.assetReads);

    clock.advanceSeconds(1);
    assertEquals(VERSION, provider.resolveTarget(OS, ARCH).orElseThrow().targetVersion());
    assertEquals(2, feed.tagReads);
    assertEquals(2, feed.assetReads);
  }

  /** 未就绪或探测失败结果在更短的负缓存窗口内不重复打上游，窗口过期后可恢复为可用。 */
  @Test
  void cachesNegativeResolutionBrieflyAndRecoversAfterExpiry() {
    MutableClock clock = new MutableClock(Instant.parse("2026-08-05T00:00:00Z"));
    FakeFeed feed = new FakeFeed(release(true, TAG, COMPLETE_ASSETS, ARTIFACT_URL), SHA);
    OfficialDaemonReleaseProvider provider =
        new OfficialDaemonReleaseProvider(feed, VERSION, clock);

    assertTrue(provider.resolveTarget(OS, ARCH).isEmpty());
    feed.metadata = release(false, TAG, COMPLETE_ASSETS, ARTIFACT_URL);
    clock.advanceSeconds(OfficialDaemonReleaseProvider.NEGATIVE_CACHE_TTL.toSeconds() - 1);
    assertTrue(provider.resolveTarget(OS, ARCH).isEmpty());
    assertEquals(1, feed.tagReads);

    clock.advanceSeconds(1);
    assertEquals(VERSION, provider.resolveTarget(OS, ARCH).orElseThrow().targetVersion());
    assertEquals(2, feed.tagReads);
  }

  private static String release(
      boolean draft, String tag, List<String> assets, String artifactDownloadUrl) {
    StringBuilder builder = new StringBuilder();
    builder.append("{\"draft\":").append(draft).append(",\"tag_name\":\"").append(tag);
    builder.append("\",\"assets\":[");
    for (int i = 0; i < assets.size(); i++) {
      String name = assets.get(i);
      String url = name.equals(ARTIFACT) ? artifactDownloadUrl : DOWNLOAD_BASE + name;
      if (i > 0) {
        builder.append(',');
      }
      builder
          .append("{\"name\":\"")
          .append(name)
          .append("\",\"browser_download_url\":\"")
          .append(url)
          .append("\"}");
    }
    builder.append("]}");
    return builder.toString();
  }

  /** 只读 fake：按请求的 tag 返回元数据，按 URL 后缀返回校验文件。 */
  private static final class FakeFeed implements OfficialDaemonReleaseProvider.OfficialReleaseFeed {

    private String metadata;
    private final String checksum;
    private String requestedTag;
    private int tagReads;
    private int assetReads;

    private FakeFeed(String metadata, String checksum) {
      this.metadata = metadata;
      this.checksum = checksum;
    }

    @Override
    public Optional<String> readTagRelease(String tag) {
      tagReads++;
      requestedTag = tag;
      return Optional.ofNullable(metadata);
    }

    @Override
    public Optional<String> readAsset(String url) {
      assetReads++;
      return url.endsWith(".sha256") ? Optional.of(checksum) : Optional.empty();
    }
  }

  private static final class MutableClock extends Clock {
    private final AtomicReference<Instant> current;

    private MutableClock(Instant initial) {
      this.current = new AtomicReference<>(initial);
    }

    private void advanceSeconds(long seconds) {
      current.updateAndGet(instant -> instant.plusSeconds(seconds));
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return current.get();
    }
  }
}
