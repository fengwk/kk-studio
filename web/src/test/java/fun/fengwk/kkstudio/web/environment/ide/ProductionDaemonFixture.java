package fun.fengwk.kkstudio.web.environment.ide;

import fun.fengwk.kkstudio.web.environment.DaemonBinary;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 生产 Daemon 子进程夹具：私有临时发行根 + 临时构建的真实 Go 二进制。
 *
 * <p>Daemon 从可执行文件的父目录解析发行根。临时发行根包含 daemon 二进制、IDE 扩展副本，以及指向只读 code-server 产物的 {@code
 * runtime/code-server} 软链。
 *
 * <p>Environment 卡片和注册凭据只写进私有临时 home 下的卡片目录（目录 0700、文件 0600）；运行配置单独位于私有发行数据目录。进程 stdout/stderr
 * 落在工作区 {@code records} 目录（0700）内的 0600 文件里；夹具从不把凭据写进命令行、环境或异常消息。
 */
final class ProductionDaemonFixture implements AutoCloseable {

  private static final Set<PosixFilePermission> OWNER_ONLY_DIRECTORY =
      PosixFilePermissions.fromString("rwx------");

  private static final Set<PosixFilePermission> OWNER_ONLY_FILE =
      PosixFilePermissions.fromString("rw-------");

  /** 停止宽限：先 SIGTERM 让 Daemon 自己收敛，再强制结束残留进程。 */
  private static final long STOP_GRACE_SECONDS = 20;

  private final Path workspace;

  private final Path distributionDir;

  private final Path dataDir;

  private final Path stdoutLog;

  private final Path stderrLog;

  private final Process process;

  /** 崩溃前捕获的受管 code-server 后代句柄。 */
  private final List<ProcessHandle> retainedDescendants = new ArrayList<>();

  /** 外部清理没能确认全部自有进程退出时置位：{@link #close()} 据此保留工作目录并如实报告。 */
  private boolean preserveWorkspace;

  private ProductionDaemonFixture(
      Path workspace,
      Path distributionDir,
      Path dataDir,
      Path stdoutLog,
      Path stderrLog,
      Process process) {
    this.workspace = workspace;
    this.distributionDir = distributionDir;
    this.dataDir = dataDir;
    this.stdoutLog = stdoutLog;
    this.stderrLog = stderrLog;
    this.process = process;
  }

  /**
   * 启动生产 Daemon。
   *
   * @param repoRoot 仓库根（提供 Go 源码与 {@code daemon/ide-extension}）
   * @param codeServerRelease 只读的已构建 code-server 发行目录
   * @param environmentId 创建环境后由服务端返回的 canonical UUID
   * @param environmentName 创建环境后由服务端返回的名称
   * @param studioOrigin trusted Studio origin returned by the test server
   * @param studioPublicKey trust anchor returned by binding-code redemption
   * @param configVersion 创建环境后由服务端返回的配置 CAS 版本
   * @param daemonConfigJson 创建环境后由服务端返回的完整 daemonConfig JSON
   * @param daemonToken one-time binding redemption credential, stored in the private card
   * @param recordsDir 私有日志目录（0700）
   */
  static ProductionDaemonFixture start(
      Path repoRoot,
      Path codeServerRelease,
      String environmentId,
      String environmentName,
      String studioOrigin,
      String studioPublicKey,
      long configVersion,
      String daemonConfigJson,
      String daemonToken,
      Path recordsDir)
      throws IOException {
    Path workspace = Files.createTempDirectory("kk-ide-acceptance-");
    List<Path> logs = new ArrayList<>();
    Process started = null;
    try {
      restrictDirectory(workspace);
      Path distributionDir = workspace.resolve("distribution");
      Files.createDirectories(distributionDir);
      restrictDirectory(distributionDir);

      String binaryName =
          System.getProperty("os.name").toLowerCase().contains("win")
              ? "kk-studio-daemon.exe"
              : "kk-studio-daemon";
      Path daemonBinary = DaemonBinary.build(repoRoot, distributionDir.resolve(binaryName));
      copyTree(
          repoRoot.resolve("daemon").resolve("ide-extension"),
          distributionDir.resolve("ide-extension"));

      Path runtimeDir = distributionDir.resolve("runtime");
      Files.createDirectories(runtimeDir);
      restrictDirectory(runtimeDir);
      Files.createSymbolicLink(runtimeDir.resolve("code-server"), codeServerRelease);

      Path homeDir = Files.createDirectory(workspace.resolve("home"));
      restrictDirectory(homeDir);
      Path cardState = homeDir.resolve(".kk-studio");
      Path cardRoot = cardState.resolve("environments");
      Files.createDirectories(cardRoot);
      restrictDirectory(cardState);
      restrictDirectory(cardRoot);
      Path cardDir = cardRoot.resolve(environmentId);
      Files.createDirectory(cardDir);
      restrictDirectory(cardDir);
      writePrivate(
          cardDir.resolve("daemon.json"),
          "{\"studioOrigin\":\""
              + studioOrigin
              + "\",\"environmentId\":\""
              + environmentId
              + "\",\"environmentName\":\""
              + environmentName
              + "\",\"studioPublicKey\":\""
              + studioPublicKey
              + "\"}\n");
      writePrivate(cardDir.resolve("daemon.token"), daemonToken);
      Path dataDir = distributionDir.resolve("data");
      Files.createDirectories(dataDir);
      restrictDirectory(dataDir);
      Path configFile = dataDir.resolve("daemon.json");
      writePrivate(
          configFile,
          "{\"environmentId\":\""
              + environmentId
              + "\",\"version\":\""
              + configVersion
              + "\",\"daemonConfig\":"
              + daemonConfigJson
              + "}\n");

      Files.createDirectories(recordsDir);
      restrictDirectory(recordsDir);
      Path stdoutLog = Files.createTempFile(recordsDir, "ide-acceptance-daemon-", ".log");
      logs.add(stdoutLog);
      Path stderrLog = Files.createTempFile(recordsDir, "ide-acceptance-daemon-", ".err.log");
      logs.add(stderrLog);
      restrictFile(stdoutLog);
      restrictFile(stderrLog);

      ProcessBuilder builder =
          new ProcessBuilder(daemonBinary.toString(), "--config", configFile.toString());
      builder.directory(distributionDir.toFile());
      builder.redirectOutput(stdoutLog.toFile());
      builder.redirectError(stderrLog.toFile());
      builder.environment().put("HOME", homeDir.toString());
      builder.environment().put("XDG_CONFIG_HOME", homeDir.toString());
      builder.environment().put("XDG_CACHE_HOME", homeDir.toString());
      builder.environment().put("XDG_DATA_HOME", homeDir.toString());
      builder.environment().put("TMPDIR", homeDir.toString());
      builder.environment().remove("GODEBUG");
      builder.environment().put("TZ", "Etc/UTC");
      builder.environment().put("no_proxy", "127.0.0.1,localhost,::1");
      builder.environment().put("NO_PROXY", "127.0.0.1,localhost,::1");
      started = builder.start();
      return new ProductionDaemonFixture(
          workspace, distributionDir, dataDir, stdoutLog, stderrLog, started);
    } catch (IOException | RuntimeException failure) {
      throw reclaimFailedStart(workspace, logs, started, failure);
    }
  }

  private static RuntimeException reclaimFailedStart(
      Path workspace, List<Path> logs, Process started, Exception failure) {
    List<String> preserved = new ArrayList<>();
    boolean processesExited = true;
    if (started != null) {
      List<ProcessHandle> owned = List.of();
      try {
        owned = started.toHandle().descendants().toList();
      } catch (RuntimeException error) {
        processesExited = false;
        preserved.add("daemon descendant snapshot failed");
      }
      ExitOutcome daemonOutcome = stopProcess(started);
      if (daemonOutcome != ExitOutcome.EXITED) {
        processesExited = false;
        preserved.add(
            "the daemon process started before the failure did not exit (pid="
                + started.pid()
                + ")");
      }
      List<String> survivors = terminateOwnedDescendants(owned);
      processesExited &= survivors.isEmpty();
      preserved.addAll(survivors);
    } else {
      for (Path log : logs) {
        try {
          Files.deleteIfExists(log);
        } catch (IOException error) {
          preserved.add("kept log " + log);
        }
      }
    }
    RuntimeException deleteFailure = null;
    if (!processesExited) {
      preserved.add("kept workspace " + workspace);
    } else {
      try {
        deleteTree(workspace);
      } catch (RuntimeException error) {
        deleteFailure = error;
        preserved.add("kept workspace " + workspace);
      }
    }
    if (preserved.isEmpty()) {
      if (failure instanceof IOException ioFailure) {
        return new UncheckedIOException(ioFailure);
      }
      return (RuntimeException) failure;
    }
    IllegalStateException reported =
        new IllegalStateException(
            "the daemon fixture failed to start and could not reclaim everything ("
                + String.join("; ", preserved)
                + ")",
            failure);
    if (deleteFailure != null) {
      reported.addSuppressed(deleteFailure);
    }
    return reported;
  }

  Path workspaceDirectory() throws IOException {
    Path directory = workspace.resolve("files");
    if (!Files.isDirectory(directory)) {
      Files.createDirectories(directory);
      restrictDirectory(directory);
    }
    return directory;
  }

  /** code-server 私有 extensions 目录；可在首个视图打开前预置只读测试扩展，Daemon 启动时只收紧权限、不删除其他扩展。 */
  Path ideExtensionsDirectory() throws IOException {
    return ensureOwnerOnlyDirectory(privateCodeServerDirectory().resolve("extensions"));
  }

  /** code-server 私有 user-data 目录；显式用户设置写入其 {@code User/settings.json}。 */
  Path ideUserDataDirectory() throws IOException {
    return ensureOwnerOnlyDirectory(privateCodeServerDirectory().resolve("user-data"));
  }

  private Path privateCodeServerDirectory() throws IOException {
    Path codeServer = dataDir.resolve("ide").resolve("code-server");
    ensureOwnerOnlyDirectory(dataDir.resolve("ide"));
    ensureOwnerOnlyDirectory(codeServer);
    return codeServer;
  }

  /** 复制工作台配置探针扩展；探针只在真实 code-server 扩展宿主内读取 settings，不修改任何配置。 */
  void installConfigurationProbe(Path repoRoot) throws IOException {
    Path source =
        repoRoot
            .resolve("web/src/test/resources")
            .resolve("fun/fengwk/kkstudio/web/environment/ide/configuration-probe");
    if (!Files.isDirectory(source)) {
      throw new IOException("the configuration probe extension is missing: " + source);
    }
    copyTree(source, ideExtensionsDirectory().resolve("kk-studio-acceptance-configuration-probe"));
  }

  /** 写入显式用户设置；code-server 启动后它必须是 globalValue 而不是默认值。 */
  void writeUserSettings(String json) throws IOException {
    Path settings = ensureOwnerOnlyDirectory(ideUserDataDirectory().resolve("User"));
    writePrivate(settings.resolve("settings.json"), json + "\n");
  }

  List<ProcessHandle> descendants() {
    return process.toHandle().descendants().toList();
  }

  /** 当前受 Daemon 管理的 code-server 进程。 */
  List<ProcessHandle> codeServerProcesses() {
    return descendants().stream().filter(ProductionDaemonFixture::isCodeServer).toList();
  }

  /** 只发送 SIGTERM 并等待 Daemon 自行退出（不强制结束），用于验证关停收敛。 */
  boolean stopGracefully(Duration timeout) {
    try {
      ProcessHandle handle = process.toHandle();
      handle.destroy();
      return process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  void crashCodeServer() {
    ProcessHandle target =
        descendants().stream()
            .filter(ProductionDaemonFixture::isCodeServer)
            .findFirst()
            .orElseThrow(
                () ->
                    new IllegalStateException("the daemon started no managed code-server process"));
    retainedDescendants.add(target);
    retainedDescendants.addAll(target.descendants().toList());
    target.destroyForcibly();
    if (awaitExit(target) != ExitOutcome.EXITED) {
      throw new IllegalStateException(
          "the managed code-server did not exit after a forced crash; kept workspace " + workspace);
    }
  }

  boolean hasCodeServer() {
    return descendants().stream().anyMatch(ProductionDaemonFixture::isCodeServer);
  }

  private static boolean isCodeServer(ProcessHandle handle) {
    String commandLine = handle.info().commandLine().orElse("");
    if (commandLine.contains("entry.js")) {
      return true;
    }
    String[] args = handle.info().arguments().orElse(new String[0]);
    for (String arg : args) {
      if (arg.contains("entry.js")) {
        return true;
      }
    }
    return false;
  }

  Path stdoutLog() {
    return stdoutLog;
  }

  Path stderrLog() {
    return stderrLog;
  }

  boolean alive() {
    return process.isAlive();
  }

  void preserveWorkspace() {
    preserveWorkspace = true;
  }

  @Override
  public void close() {
    List<String> unresolved = new ArrayList<>();
    List<ProcessHandle> owned = new ArrayList<>(retainedDescendants);
    try {
      owned = ownedHandles();
    } catch (RuntimeException error) {
      unresolved.add("daemon descendant snapshot failed");
    }
    ExitOutcome daemonOutcome = stopProcess(process);
    if (daemonOutcome != ExitOutcome.EXITED) {
      unresolved.add(
          daemonOutcome == ExitOutcome.UNCONFIRMED
              ? "the owned daemon exit was not confirmed"
              : "the owned daemon did not exit");
    }
    unresolved.addAll(terminateOwnedDescendants(owned));
    List<String> reasons = new ArrayList<>(unresolved);
    if (preserveWorkspace) {
      reasons.add("the workspace was preserved on request");
    }
    if (!reasons.isEmpty()) {
      throw new IllegalStateException(
          "the fixture did not release everything it owns ("
              + String.join("; ", reasons)
              + "); kept workspace "
              + workspace);
    }
    deleteTree(workspace);
  }

  private List<ProcessHandle> ownedHandles() {
    List<ProcessHandle> owned = new ArrayList<>(process.toHandle().descendants().toList());
    owned.addAll(retainedDescendants);
    return owned;
  }

  static List<String> terminateOwnedDescendants(List<ProcessHandle> owned) {
    List<String> survivors = new ArrayList<>();
    for (ProcessHandle handle : owned) {
      try {
        if (!handle.isAlive()) {
          continue;
        }
        handle.destroy();
        if (awaitExit(handle) == ExitOutcome.EXITED) {
          continue;
        }
        handle.destroyForcibly();
        ExitOutcome outcome = awaitExit(handle);
        if (outcome != ExitOutcome.EXITED) {
          survivors.add(describe(handle, outcome));
        }
      } catch (RuntimeException error) {
        survivors.add("pid=" + handle.pid() + " (exit unconfirmed)");
      }
    }
    return survivors;
  }

  static ExitOutcome stopProcess(Process target) {
    try {
      ProcessHandle handle = target.toHandle();
      handle.destroy();
      ExitOutcome outcome = awaitExit(target);
      if (outcome == ExitOutcome.EXITED) {
        return outcome;
      }
      handle.destroyForcibly();
      return awaitExit(target);
    } catch (RuntimeException error) {
      return ExitOutcome.UNCONFIRMED;
    }
  }

  private static ExitOutcome awaitExit(Process target) {
    try {
      return target.waitFor(STOP_GRACE_SECONDS, TimeUnit.SECONDS)
          ? ExitOutcome.EXITED
          : ExitOutcome.ALIVE;
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return ExitOutcome.UNCONFIRMED;
    }
  }

  private static ExitOutcome awaitExit(ProcessHandle handle) {
    try {
      handle.onExit().get(STOP_GRACE_SECONDS, TimeUnit.SECONDS);
      return ExitOutcome.EXITED;
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return ExitOutcome.UNCONFIRMED;
    } catch (TimeoutException failure) {
      return ExitOutcome.ALIVE;
    } catch (ExecutionException failure) {
      return ExitOutcome.UNCONFIRMED;
    }
  }

  private static String describe(ProcessHandle handle, ExitOutcome outcome) {
    String command = handle.info().command().orElse("unknown");
    String suffix = outcome == ExitOutcome.UNCONFIRMED ? " (exit unconfirmed)" : "";
    return "pid=" + handle.pid() + " command=" + command + suffix;
  }

  enum ExitOutcome {
    EXITED,
    ALIVE,
    UNCONFIRMED
  }

  private static void copyTree(Path source, Path target) throws IOException {
    if (!Files.isDirectory(source)) {
      throw new IOException("required daemon artifact is missing: " + source);
    }
    Files.walkFileTree(
        source,
        new SimpleFileVisitor<>() {
          @Override
          public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes)
              throws IOException {
            Files.createDirectories(target.resolve(source.relativize(directory).toString()));
            restrictDirectory(target.resolve(source.relativize(directory).toString()));
            return FileVisitResult.CONTINUE;
          }

          @Override
          public FileVisitResult visitFile(Path file, BasicFileAttributes attributes)
              throws IOException {
            Path destination = target.resolve(source.relativize(file).toString());
            Files.copy(file, destination);
            return FileVisitResult.CONTINUE;
          }
        });
  }

  private static void deleteTree(Path root) {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try {
      Files.walkFileTree(
          root,
          new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes)
                throws IOException {
              Files.deleteIfExists(file);
              return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path directory, IOException failure)
                throws IOException {
              if (failure != null) {
                throw failure;
              }
              Files.deleteIfExists(directory);
              return FileVisitResult.CONTINUE;
            }
          });
    } catch (IOException error) {
      throw new UncheckedIOException("failed to remove test workspace " + root, error);
    }
  }

  private static void writePrivate(Path file, String content) throws IOException {
    Files.writeString(file, content, StandardCharsets.UTF_8);
    restrictFile(file);
  }

  private static void restrictDirectory(Path directory) throws IOException {
    Files.setPosixFilePermissions(directory, OWNER_ONLY_DIRECTORY);
  }

  private static Path ensureOwnerOnlyDirectory(Path directory) throws IOException {
    if (!Files.isDirectory(directory)) {
      Files.createDirectories(directory);
    }
    restrictDirectory(directory);
    return directory;
  }

  private static void restrictFile(Path file) throws IOException {
    Files.setPosixFilePermissions(file, OWNER_ONLY_FILE);
  }
}
