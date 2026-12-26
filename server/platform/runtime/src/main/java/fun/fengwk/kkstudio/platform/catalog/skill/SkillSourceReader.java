package fun.fengwk.kkstudio.platform.catalog.skill;

import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.util.FileSystemUtils;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.plugin.support.PluginHttpClient.DestinationException;
import fun.fengwk.kkstudio.platform.settings.OutboundDestinationPolicy;
import fun.fengwk.kkstudio.platform.settings.OutboundDestinationResolver;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** 用隔离的 Git 子进程读取技能仓库；只连接公网地址，不使用部署的私网放行名单。 */
@Component
public class SkillSourceReader implements SkillSource {

  private static final long MAX_DOWNLOAD_BYTES = 64L << 20;
  private static final Duration TIMEOUT = Duration.ofSeconds(120);
  private static final int MAX_TOKEN_LENGTH = 4096;
  private static final int MAX_CONCURRENT_READS = 4;

  private final OutboundDestinationResolver destinations;
  private final Path temporaryRoot;
  private final long maxDownloadBytes;
  private final Duration timeout;
  private final @Nullable Path trustedCertificates;
  private final Semaphore permits = new Semaphore(MAX_CONCURRENT_READS);

  @Autowired
  public SkillSourceReader() {
    this(
        new OutboundDestinationResolver(
            () -> new OutboundDestinationPolicy(""), InetAddress::getAllByName),
        Path.of(System.getProperty("java.io.tmpdir")),
        MAX_DOWNLOAD_BYTES,
        TIMEOUT,
        null);
  }

  /** 测试装配：替换 DNS、临时根目录、预算，以及只信任本地测试服务器的证书。 */
  SkillSourceReader(
      OutboundDestinationResolver destinations,
      Path temporaryRoot,
      long maxDownloadBytes,
      Duration timeout,
      @Nullable Path trustedCertificates) {
    this.destinations = destinations;
    this.temporaryRoot = temporaryRoot;
    this.maxDownloadBytes = maxDownloadBytes;
    this.timeout = timeout;
    this.trustedCertificates = trustedCertificates;
  }

  @Override
  public Snapshot read(String repository, @Nullable String branch, @Nullable String token) {
    if (!permits.tryAcquire()) {
      throw DomainException.unavailable(
          "SKILL_SOURCE_BUSY", "too many skill repositories are being read at the same time");
    }
    CompletableFuture<InetAddress[]> lookup = null;
    try {
      SkillSourceAddress address = SkillSourceAddress.parse(repository);
      String wantedBranch =
          branch == null || branch.isEmpty() ? null : SkillSourceAddress.requireBranch(branch);
      String accessToken = token == null || token.isEmpty() ? null : requireToken(token);
      long deadline = System.nanoTime() + timeout.toNanos();
      lookup =
          CompletableFuture.supplyAsync(
              () -> resolve(address), Thread.ofVirtual().name("skill-source-dns")::start);
      SkillSourceGit.Remote remote =
          new SkillSourceGit.Remote(address, awaitLookup(lookup, deadline), accessToken);

      Path workspace;
      try {
        workspace = Files.createTempDirectory(temporaryRoot, "kk-skill-source-");
      } catch (IOException error) {
        throw workspaceFailure();
      }
      Snapshot snapshot;
      try {
        snapshot = read(workspace, deadline, remote, address.url(), wantedBranch);
      } catch (IOException error) {
        DomainException failure = workspaceFailure();
        cleanUpAfter(workspace, failure);
        throw failure;
      } catch (RuntimeException | Error error) {
        cleanUpAfter(workspace, error);
        throw error;
      }
      try {
        FileSystemUtils.deleteRecursively(workspace);
      } catch (IOException error) {
        throw workspaceFailure();
      }
      return snapshot;
    } finally {
      if (lookup == null) {
        permits.release();
      } else {
        // 调用方超时或被中断时，系统 DNS 查询可能仍在运行。
        lookup.whenComplete((addresses, error) -> permits.release());
      }
    }
  }

  private Snapshot read(
      Path workspace,
      long deadline,
      SkillSourceGit.Remote remote,
      String repository,
      @Nullable String wantedBranch)
      throws IOException {
    SkillSourceGit git =
        new SkillSourceGit(workspace, deadline, maxDownloadBytes, trustedCertificates);
    git.initialize();
    String branch = git.resolveBranch(remote, wantedBranch);
    String commit = git.fetch(remote, branch);
    SkillSourceTree tree = git.tree(commit);
    List<Candidate> skills =
        git.readObjects((stdin, stdout) -> new SkillSourcePackager(stdin, stdout).pack(tree));
    return new Snapshot(repository, branch, commit, skills);
  }

  private InetAddress[] resolve(SkillSourceAddress address) {
    try {
      return destinations.resolve(URI.create(address.url()));
    } catch (DestinationException | CompletionException error) {
      throw new CompletionException(error);
    }
  }

  private static InetAddress[] awaitLookup(CompletableFuture<InetAddress[]> lookup, long deadline) {
    try {
      return lookup.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
    } catch (InterruptedException error) {
      Thread.currentThread().interrupt();
      throw SkillSourceGit.cancelled();
    } catch (TimeoutException error) {
      throw SkillSourceGit.timeout();
    } catch (ExecutionException error) {
      if (error.getCause() instanceof DestinationException) {
        throw DomainException.unavailable(
            "SKILL_SOURCE_HOST_UNAVAILABLE",
            "skill repository host cannot be resolved to a public address");
      }
      throw new IllegalStateException("skill repository host lookup failed", error.getCause());
    }
  }

  /** 令牌只允许可见 ASCII，避免向请求头注入换行；失败信息不回显内容。 */
  private static String requireToken(String token) {
    if (token.length() > MAX_TOKEN_LENGTH || token.chars().anyMatch(c -> c <= ' ' || c > '~')) {
      throw DomainException.validationReason(
          "SKILL_TOKEN_INVALID",
          "access token must be visible ASCII characters without spaces or line breaks");
    }
    return token;
  }

  private static void cleanUpAfter(Path workspace, Throwable failure) {
    try {
      FileSystemUtils.deleteRecursively(workspace);
    } catch (IOException error) {
      failure.addSuppressed(error);
    }
  }

  private static DomainException workspaceFailure() {
    return DomainException.unavailable(
        "SKILL_SOURCE_WORKSPACE_FAILED",
        "temporary storage for reading the skill repository is unavailable or could not be"
            + " removed");
  }
}
