package fun.fengwk.kkstudio.platform.catalog.skill;

import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.common.error.DomainException;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

/**
 * 单次读取专用的 Git 子进程边界。
 *
 * <p>子进程不经 shell，环境从空白重建，因此用户与系统配置、代理、凭据助手和 hook 都不生效。令牌只进入访问远端的子进程环境，stderr 只用于分类，从不外传。
 */
@Slf4j
final class SkillSourceGit {

  private static final String REMOTE_REF = "refs/kk-studio/source";
  private static final int MAX_STDERR_BYTES = 64 * 1024;
  private static final int MAX_REMOTE_REF_BYTES = 1024 * 1024;
  private static final int MAX_LINE_BYTES = 4096;
  private static final long POLL_MILLIS = 25;
  private static final long TERMINATION_SECONDS = 5;

  private final Path workspace;
  private final Path repository;
  private final Path home;
  private final long deadline;
  private final long maxDownloadBytes;
  private final @Nullable Path trustedCertificates;

  SkillSourceGit(
      Path workspace, long deadline, long maxDownloadBytes, @Nullable Path trustedCertificates) {
    this.workspace = workspace;
    this.repository = workspace.resolve("source.git");
    this.home = workspace.resolve("home");
    this.deadline = deadline;
    this.maxDownloadBytes = maxDownloadBytes;
    this.trustedCertificates = trustedCertificates;
  }

  /** 远端访问坐标；故意不是 record，避免令牌进入生成的 toString。 */
  static final class Remote {

    private final SkillSourceAddress address;
    private final InetAddress[] addresses;
    private final @Nullable String token;

    Remote(SkillSourceAddress address, InetAddress[] addresses, @Nullable String token) {
      this.address = address;
      this.addresses = addresses.clone();
      this.token = token;
    }
  }

  @FunctionalInterface
  interface Exchange<T> {
    T run(OutputStream stdin, InputStream stdout) throws IOException;
  }

  void initialize() throws IOException {
    Files.createDirectory(home);
    // Git silently ignores unknown configuration. Refuse remote access if pinning is unavailable.
    requireAddressPinning(
        execute(null, List.of("help", "--config"), (stdin, stdout) -> bounded(stdout, 128 * 1024)));
    text(List.of("init", "--quiet", "--bare", "--template=", "--object-format=sha1"));
  }

  static void requireAddressPinning(String settings) {
    if (settings.lines().noneMatch("http.curloptResolve"::equalsIgnoreCase)) {
      throw DomainException.unavailable(
          "SKILL_SOURCE_GIT_UNAVAILABLE", "Studio requires Git with http.curloptResolve support");
    }
  }

  /** 返回远端确实存在的分支短名；{@code branch} 为空时取远端 HEAD 指向的分支。 */
  String resolveBranch(Remote remote, @Nullable String branch) {
    String wanted = branch == null ? "HEAD" : "refs/heads/" + branch;
    String output =
        execute(
            remote,
            List.of("ls-remote", "--symref", "--quiet", "--", remote.address.url(), wanted),
            (stdin, stdout) -> bounded(stdout, MAX_REMOTE_REF_BYTES));
    String target = null;
    boolean exists = false;
    for (String line : output.split("\n")) {
      if (line.endsWith("\t" + wanted)) {
        if (line.startsWith("ref: refs/heads/")) {
          target = line.substring("ref: refs/heads/".length(), line.length() - wanted.length() - 1);
        } else {
          exists |= !line.startsWith("ref: ");
        }
      }
    }
    if (branch != null && exists) {
      return branch;
    }
    if (branch == null && exists && target != null) {
      return SkillSourceAddress.requireBranch(target);
    }
    throw DomainException.notFoundReason(
        "SKILL_BRANCH_NOT_FOUND",
        branch == null
            ? "skill repository has no default branch; specify a branch"
            : "branch does not exist in the skill repository");
  }

  /** 浅拉取一个分支的末端，返回提交 ID。 */
  String fetch(Remote remote, String branch) {
    execute(
        remote,
        List.of(
            "fetch",
            "--quiet",
            "--no-progress",
            "--depth=1",
            "--no-tags",
            "--no-recurse-submodules",
            "--no-auto-maintenance",
            "--no-write-fetch-head",
            "--",
            remote.address.url(),
            "+refs/heads/" + branch + ":" + REMOTE_REF),
        (stdin, stdout) -> bounded(stdout, MAX_LINE_BYTES));
    return text(List.of("rev-parse", "--verify", "--end-of-options", REMOTE_REF + "^{commit}"));
  }

  SkillSourceTree tree(String commit) {
    return execute(
        null,
        List.of("ls-tree", "-r", "-t", "-l", "-z", "--full-tree", commit),
        (stdin, stdout) -> SkillSourceTree.read(stdout));
  }

  <T> T readObjects(Exchange<T> exchange) {
    return execute(null, List.of("cat-file", "--batch"), exchange);
  }

  private String text(List<String> arguments) {
    return execute(null, arguments, (stdin, stdout) -> bounded(stdout, MAX_LINE_BYTES)).strip();
  }

  private <T> T execute(@Nullable Remote remote, List<String> arguments, Exchange<T> exchange) {
    requireTime();
    List<String> command = new ArrayList<>();
    command.add("git");
    command.addAll(arguments);
    ProcessBuilder builder = new ProcessBuilder(command).directory(workspace.toFile());
    builder.environment().clear();
    builder.environment().putAll(environment(remote));
    Process process;
    try {
      process = builder.start();
    } catch (IOException error) {
      throw DomainException.unavailable(
          "SKILL_SOURCE_GIT_UNAVAILABLE",
          "Git could not be started on the Studio server; make sure git is installed");
    }
    try {
      FutureTask<String> stderr =
          start("skill-git-stderr", () -> drain(process.getErrorStream(), MAX_STDERR_BYTES));
      FutureTask<T> result =
          start(
              "skill-git-stdout",
              () -> {
                try (OutputStream stdin = process.getOutputStream()) {
                  return exchange.run(stdin, process.getInputStream());
                }
              });
      T value = null;
      boolean broken = false;
      try {
        value = await(result, remote != null);
      } catch (IOException error) {
        // 子进程提前退出也表现为读写失败；以退出状态与 stderr 的分类为准。
        broken = true;
      }
      if (broken) {
        process.getInputStream().close();
      }
      String diagnostics = await(stderr, remote != null);
      if (!process.waitFor(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)) {
        throw timeout();
      }
      if (remote != null) {
        requireDownloadWithinLimit();
      }
      if (process.exitValue() != 0) {
        throw remote == null ? localFailure() : remoteFailure(diagnostics);
      }
      if (broken) {
        throw localFailure();
      }
      return value;
    } catch (InterruptedException error) {
      Thread.currentThread().interrupt();
      throw cancelled();
    } catch (IOException error) {
      throw localFailure();
    } finally {
      terminate(process);
    }
  }

  private Map<String, String> environment(@Nullable Remote remote) {
    Map<String, String> environment = new LinkedHashMap<>();
    String path = System.getenv("PATH");
    environment.put("PATH", path == null ? "/usr/local/bin:/usr/bin:/bin" : path);
    environment.put("HOME", home.toString());
    environment.put("XDG_CONFIG_HOME", home.toString());
    environment.put("TMPDIR", workspace.toString());
    environment.put("LC_ALL", "C");
    environment.put("GIT_DIR", repository.toString());
    environment.put("GIT_CONFIG_NOSYSTEM", "1");
    environment.put("GIT_CONFIG_SYSTEM", "/dev/null");
    environment.put("GIT_CONFIG_GLOBAL", "/dev/null");
    environment.put("GIT_ATTR_NOSYSTEM", "1");
    environment.put("GIT_TERMINAL_PROMPT", "0");
    environment.put("GIT_ASKPASS", "");
    environment.put("GIT_NO_REPLACE_OBJECTS", "1");
    environment.put("GIT_NO_LAZY_FETCH", "1");
    // 只允许 HTTPS 传输；优先级高于任何 protocol.* 配置。
    environment.put("GIT_ALLOW_PROTOCOL", "https");
    // 限制恶意响应诱导的单次内存分配；文件本身另受展开大小限制。
    environment.put("GIT_ALLOC_LIMIT", "160m");

    Map<String, String> config = new LinkedHashMap<>();
    config.put("core.hooksPath", "/dev/null");
    config.put("core.attributesFile", "/dev/null");
    config.put("core.fsmonitor", "false");
    config.put("core.bigFileThreshold", "1m");
    config.put("gc.auto", "0");
    config.put("maintenance.auto", "false");
    config.put("pack.threads", "1");
    // 始终保留单个压缩包，避免把对象解包成大量散落文件。
    config.put("fetch.unpackLimit", "1");
    config.put("transfer.unpackLimit", "1");
    config.put("transfer.bundleURI", "false");
    config.put("credential.helper", "");
    if (remote != null) {
      config.put("http.proxy", "");
      config.put("http.followRedirects", "false");
      config.put("http.sslVerify", "true");
      config.put("http.sslVersion", "tlsv1.2");
      config.put("http.lowSpeedLimit", "1");
      config.put("http.lowSpeedTime", "30");
      config.put(
          "http.curloptResolve",
          remote.address.host()
              + ":"
              + remote.address.port()
              + ":"
              + Arrays.stream(remote.addresses)
                  .map(SkillSourceGit::literal)
                  .collect(Collectors.joining(",")));
      if (trustedCertificates != null) {
        config.put("http.sslCAInfo", trustedCertificates.toString());
      }
      if (remote.token != null) {
        String credentials = "x-access-token:" + remote.token;
        config.put(
            "http.extraHeader",
            "Authorization: Basic "
                + Base64.getEncoder().encodeToString(credentials.getBytes(StandardCharsets.UTF_8)));
      }
    }
    int index = 0;
    for (Map.Entry<String, String> entry : config.entrySet()) {
      environment.put("GIT_CONFIG_KEY_" + index, entry.getKey());
      environment.put("GIT_CONFIG_VALUE_" + index, entry.getValue());
      index++;
    }
    environment.put("GIT_CONFIG_COUNT", Integer.toString(index));
    return environment;
  }

  private static String literal(InetAddress address) {
    String text = address.getHostAddress();
    return address instanceof Inet6Address ? "[" + text + "]" : text;
  }

  private <T> T await(FutureTask<T> task, boolean limitDownload)
      throws InterruptedException, IOException {
    while (true) {
      long remaining = requireTime();
      try {
        return task.get(
            Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(POLL_MILLIS)), TimeUnit.NANOSECONDS);
      } catch (TimeoutException waiting) {
        if (limitDownload) {
          requireDownloadWithinLimit();
        }
      } catch (ExecutionException error) {
        if (error.getCause() instanceof IOException failure) {
          throw failure;
        }
        if (error.getCause() instanceof RuntimeException failure) {
          throw failure;
        }
        if (error.getCause() instanceof Error failure) {
          throw failure;
        }
        throw localFailure();
      }
    }
  }

  private long requireTime() {
    long remaining = deadline - System.nanoTime();
    if (remaining <= 0) {
      throw timeout();
    }
    return remaining;
  }

  private void requireDownloadWithinLimit() throws IOException {
    long[] bytes = {0};
    Files.walkFileTree(
        workspace,
        new SimpleFileVisitor<>() {
          @Override
          public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
            bytes[0] += attributes.size();
            return FileVisitResult.CONTINUE;
          }

          @Override
          public FileVisitResult visitFileFailed(Path file, IOException error) {
            // Git 会在遍历期间改名或删除自己的临时文件。
            return FileVisitResult.CONTINUE;
          }

          @Override
          public FileVisitResult postVisitDirectory(Path directory, @Nullable IOException error) {
            return FileVisitResult.CONTINUE;
          }
        });
    if (bytes[0] > maxDownloadBytes) {
      throw DomainException.validationReason(
          "SKILL_SOURCE_LIMIT_EXCEEDED",
          "skill repository download exceeds " + maxDownloadBytes + " bytes");
    }
  }

  private static <T> FutureTask<T> start(String name, Callable<T> task) {
    FutureTask<T> future = new FutureTask<>(task);
    Thread.ofVirtual().name(name).start(future);
    return future;
  }

  private static String bounded(InputStream input, int limit) throws IOException {
    byte[] data = input.readNBytes(limit + 1);
    if (data.length > limit) {
      throw DomainException.validationReason(
          "SKILL_SOURCE_LIMIT_EXCEEDED", "skill repository returned too much metadata");
    }
    return new String(data, StandardCharsets.UTF_8);
  }

  private static String drain(InputStream input, int keep) throws IOException {
    byte[] head = input.readNBytes(keep);
    input.transferTo(OutputStream.nullOutputStream());
    return new String(head, StandardCharsets.UTF_8);
  }

  /** 连同 git 派生的传输与解包进程一起结束，返回后临时目录不再被写入。 */
  private static void terminate(Process process) {
    boolean interrupted = Thread.interrupted();
    try {
      // 先结束子孙：父进程先退出会让它们脱离进程树而无法再被找到。
      Set<ProcessHandle> killed = new LinkedHashSet<>();
      boolean found = true;
      while (found) {
        found = false;
        for (ProcessHandle child : process.descendants().toList()) {
          found |= killed.add(child);
          child.destroyForcibly();
        }
      }
      process.destroyForcibly();
      killed.add(process.toHandle());
      long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(TERMINATION_SECONDS);
      for (ProcessHandle handle : killed) {
        try {
          handle.onExit().get(Math.max(0, limit - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (InterruptedException error) {
          interrupted = true;
        } catch (ExecutionException | TimeoutException error) {
          log.warn("skill source git process did not exit in time, pid={}", handle.pid());
        }
      }
    } finally {
      closeQuietly(process.getOutputStream());
      closeQuietly(process.getInputStream());
      closeQuietly(process.getErrorStream());
      if (interrupted) {
        Thread.currentThread().interrupt();
      }
    }
  }

  private static void closeQuietly(Closeable stream) {
    try {
      stream.close();
    } catch (IOException ignored) {
      // 进程已经结束，关闭只用于释放描述符。
    }
  }

  static DomainException cancelled() {
    return DomainException.unavailable(
        "SKILL_SOURCE_CANCELLED", "reading the skill repository was cancelled");
  }

  static DomainException timeout() {
    return DomainException.unavailable(
        "SKILL_SOURCE_TIMEOUT", "reading the skill repository timed out");
  }

  private static DomainException localFailure() {
    return DomainException.unavailable(
        "SKILL_SOURCE_FAILED", "the fetched skill repository could not be read");
  }

  private static DomainException remoteFailure(String diagnostics) {
    if (diagnostics.contains("returned error: 30")) {
      return DomainException.unavailable(
          "SKILL_SOURCE_REDIRECTED",
          "skill repository redirects to another address; use its final HTTPS clone address,"
              + " usually ending in .git");
    }
    return DomainException.unavailable(
        "SKILL_SOURCE_UNAVAILABLE",
        "skill repository could not be read; check the address, branch and access token");
  }
}
