package fun.fengwk.kkstudio.platform.environment.update;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.platform.daemon.DaemonArchitecture;
import fun.fengwk.kkstudio.platform.daemon.DaemonOperatingSystem;
import fun.fengwk.kkstudio.platform.daemon.DaemonUpdateArtifact;
import fun.fengwk.kkstudio.platform.daemon.OfficialReleaseHttp;
import fun.fengwk.kkstudio.platform.environment.PlatformBuildInfo;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 生产用官方发布解析器：目标版本取运行中 Platform 的打包版本，只接受官方 GitHub tag Release，且必须是完整、非草稿的发布。
 *
 * <p>完整性来自官方 tag 元数据（{@code api.github.com/repos/fengwk/kk-studio/releases/tags/<tag>}）：草稿、tag
 * 不匹配或五件套资产（本机 os/arch 归档、其校验文件、该平台元数据、LICENSE 与 THIRD_PARTY_NOTICES）缺一都判定为不可用。制品下载地址只取自该元数据并与官方
 * URL 逐字比对，官方校验文件必须可读且能解析出摘要，摘要只用于判定发布可用，绝不接受任意版本、任意 URL 或 "latest"。
 *
 * <p>没有可用打包版本或目标平台不在官方发布矩阵内时同样判定为不可用；Platform 升级时只需重新打包，无需在代码里重复维护版本号。
 */
public class OfficialDaemonReleaseProvider implements DaemonReleaseProvider {

  private static final Pattern DIGEST_IN_TEXT = Pattern.compile("[0-9a-fA-F]{64}");

  /** 官方 Release 必须完整包含的固定资产名（与 {@code scripts/daemon/prepare-release.sh} 一致）。 */
  private static final List<String> FIXED_ASSETS = List.of("LICENSE", "THIRD_PARTY_NOTICES");

  static final Duration POSITIVE_CACHE_TTL = Duration.ofMinutes(5);
  static final Duration NEGATIVE_CACHE_TTL = Duration.ofSeconds(30);

  private final OfficialReleaseFeed feed;

  private final String targetVersion;

  private final Clock clock;

  private final ObjectMapper mapper = JsonMapper.builder().build();

  private final ConcurrentHashMap<CacheKey, CachedResolution> cache = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<CacheKey, ReentrantLock> locks = new ConcurrentHashMap<>();

  private record CacheKey(String osSegment, DaemonArchitecture architecture) {}

  private record CachedResolution(Optional<DaemonReleaseTarget> target, Instant expiresAt) {}

  public OfficialDaemonReleaseProvider(OfficialReleaseFeed feed) {
    this(feed, PlatformBuildInfo.version(), Clock.systemUTC());
  }

  public OfficialDaemonReleaseProvider(OfficialReleaseFeed feed, Clock clock) {
    this(feed, PlatformBuildInfo.version(), clock);
  }

  OfficialDaemonReleaseProvider(OfficialReleaseFeed feed, String targetVersion) {
    this(feed, targetVersion, Clock.systemUTC());
  }

  OfficialDaemonReleaseProvider(OfficialReleaseFeed feed, String targetVersion, Clock clock) {
    this.feed = Objects.requireNonNull(feed, "feed");
    this.targetVersion = targetVersion == null ? "" : targetVersion.trim();
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  @Override
  public Optional<DaemonReleaseTarget> resolveTarget(
      DaemonOperatingSystem operatingSystem, DaemonArchitecture architecture) {
    Objects.requireNonNull(operatingSystem, "operatingSystem");
    Objects.requireNonNull(architecture, "architecture");
    if (targetVersion.isEmpty()
        || !DaemonUpdateArtifact.isSupported(operatingSystem, architecture)) {
      return Optional.empty();
    }
    CacheKey key = new CacheKey(DaemonUpdateArtifact.osSegment(operatingSystem), architecture);
    Instant now = clock.instant();
    CachedResolution cached = cache.get(key);
    if (cached != null && now.isBefore(cached.expiresAt())) {
      return cached.target();
    }
    ReentrantLock lock = locks.computeIfAbsent(key, ignored -> new ReentrantLock());
    lock.lock();
    try {
      Instant refreshedNow = clock.instant();
      CachedResolution existing = cache.get(key);
      if (existing != null && refreshedNow.isBefore(existing.expiresAt())) {
        return existing.target();
      }
      Optional<DaemonReleaseTarget> resolved = fetchTarget(operatingSystem, architecture);
      Duration ttl = resolved.isPresent() ? POSITIVE_CACHE_TTL : NEGATIVE_CACHE_TTL;
      cache.put(key, new CachedResolution(resolved, refreshedNow.plus(ttl)));
      return resolved;
    } finally {
      lock.unlock();
    }
  }

  private Optional<DaemonReleaseTarget> fetchTarget(
      DaemonOperatingSystem operatingSystem, DaemonArchitecture architecture) {
    String tag = DaemonUpdateArtifact.tag(targetVersion);
    Optional<String> metadata = feed.readTagRelease(tag);
    if (metadata.isEmpty()) {
      return Optional.empty();
    }
    JsonNode release = parse(metadata.get());
    if (release == null
        || release.path("draft").asBoolean(true)
        || !tag.equals(text(release, "tag_name"))) {
      return Optional.empty();
    }
    String artifactUrl =
        DaemonUpdateArtifact.artifactUrl(targetVersion, operatingSystem, architecture);
    if (!requiredAssetsPresent(release, targetVersion, operatingSystem, architecture)
        || !artifactAssetMatches(release, artifactUrl)) {
      return Optional.empty();
    }
    // 校验文件是发布完整性的固定资产之一：可读取且能解析出摘要才认为版本可下发。
    Optional<String> checksumText =
        feed.readAsset(
            DaemonUpdateArtifact.checksumUrl(targetVersion, operatingSystem, architecture));
    if (checksumText.flatMap(OfficialDaemonReleaseProvider::parseDigest).isEmpty()) {
      return Optional.empty();
    }
    return Optional.of(new DaemonReleaseTarget(targetVersion));
  }

  /** 五件套资产必须齐全：本机 os/arch 归档、其校验文件、该平台元数据、LICENSE 与 THIRD_PARTY_NOTICES。 */
  private static boolean requiredAssetsPresent(
      JsonNode release,
      String version,
      DaemonOperatingSystem operatingSystem,
      DaemonArchitecture architecture) {
    Set<String> names = new HashSet<>();
    for (JsonNode asset : release.path("assets")) {
      names.add(asset.path("name").asText(""));
    }
    if (!names.containsAll(FIXED_ASSETS)) {
      return false;
    }
    names.removeAll(FIXED_ASSETS);
    String artifact = DaemonUpdateArtifact.artifactName(version, operatingSystem, architecture);
    return names.contains(artifact)
        && names.contains(artifact + ".sha256")
        && names.contains(
            DaemonUpdateArtifact.metadataName(version, operatingSystem, architecture));
  }

  /** 制品资产的官方下载地址必须与本地构造的官方 URL 完全一致，防止元数据把下载指向别处。 */
  private static boolean artifactAssetMatches(JsonNode release, String expectedArtifactUrl) {
    for (JsonNode asset : release.path("assets")) {
      if (expectedArtifactUrl.endsWith("/" + asset.path("name").asText(""))) {
        return expectedArtifactUrl.equals(asset.path("browser_download_url").asText(""));
      }
    }
    return false;
  }

  private JsonNode parse(String json) {
    try {
      return mapper.readTree(json);
    } catch (RuntimeException error) {
      return null;
    }
  }

  private static String text(JsonNode node, String field) {
    JsonNode value = node.get(field);
    return value != null && value.isTextual() ? value.textValue() : null;
  }

  /** 从官方校验文件文本中提取 SHA256（容忍 {@code "<digest> <file>"} 与纯摘要两种写法）。 */
  static Optional<String> parseDigest(String text) {
    Matcher matcher = DIGEST_IN_TEXT.matcher(text);
    if (!matcher.find()) {
      return Optional.empty();
    }
    return Optional.of(matcher.group().toLowerCase(Locale.ROOT));
  }

  /** 官方发布只读探测端口：读取 tag 元数据与资产正文。 */
  public interface OfficialReleaseFeed {
    /** 读取指定 tag 的官方 Release 元数据（有界 JSON 文本）。 */
    Optional<String> readTagRelease(String tag);

    /** 读取一个官方资产 URL 的正文（有界文本）。 */
    Optional<String> readAsset(String url);
  }

  /** 基于受限官方 HTTPS 传输的实现：只读、无凭据、有限重定向。 */
  public static final class HttpOfficialReleaseFeed implements OfficialReleaseFeed {

    private static final String TAG_RELEASE_URL =
        "https://api.github.com/repos/fengwk/kk-studio/releases/tags/";

    private final OfficialReleaseHttp http;

    public HttpOfficialReleaseFeed(Duration timeout) {
      this.http = new OfficialReleaseHttp(timeout);
    }

    @Override
    public Optional<String> readTagRelease(String tag) {
      return http.get(TAG_RELEASE_URL + tag, OfficialReleaseHttp.MAX_TEXT_BODY_BYTES)
          .map(bytes -> new String(bytes, StandardCharsets.UTF_8));
    }

    @Override
    public Optional<String> readAsset(String url) {
      return http.get(url, OfficialReleaseHttp.MAX_TEXT_BODY_BYTES)
          .map(bytes -> new String(bytes, StandardCharsets.UTF_8));
    }
  }
}
