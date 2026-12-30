package fun.fengwk.kkstudio.web.environment.ide;

import fun.fengwk.kkstudio.web.environment.DaemonBinary;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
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
 * 和仅含非敏感 ID 的归属元数据落在 {@code records} 目录（0700）内的 0600 文件里；夹具从不把凭据写进命令行、环境或异常消息。
 */
final class ProductionDaemonFixture implements AutoCloseable {

  private static final Set<PosixFilePermission> OWNER_ONLY_DIRECTORY =
      PosixFilePermissions.fromString("rwx------");

  private static final Set<PosixFilePermission> OWNER_ONLY_FILE =
      PosixFilePermissions.fromString("rw-------");

  /** 停止宽限：先 SIGTERM 让 Daemon 自己收敛，再强制结束残留进程。 */
  private static final long STOP_GRACE_SECONDS = 20;

  private final Path workspace;

  private final Path dataDir;

  private final Path stdoutLog;

  private final Path stderrLog;

  private final Path metadataFile;

  private final Path recordsDir;

  private final String environmentId;

  private final String fixtureId;

  private final ProcessBuilder launch;

  private Process process;

  /** 崩溃前捕获的受管 code-server 后代句柄。 */
  private final List<ProcessHandle> retainedDescendants = new ArrayList<>();

  /** 外部清理没能确认全部自有进程退出时置位：{@link #close()} 据此保留工作目录并如实报告。 */
  private boolean preserveWorkspace;

  private ProductionDaemonFixture(
      Path workspace,
      Path dataDir,
      Path stdoutLog,
      Path stderrLog,
      Path metadataFile,
      Path recordsDir,
      String environmentId,
      String fixtureId,
      ProcessBuilder launch,
      Process process) {
    this.workspace = workspace;
    this.dataDir = dataDir;
    this.stdoutLog = stdoutLog;
    this.stderrLog = stderrLog;
    this.metadataFile = metadataFile;
    this.recordsDir = recordsDir;
    this.environmentId = environmentId;
    this.fixtureId = fixtureId;
    this.launch = launch;
    this.process = process;
  }

  /**
   * 启动生产 Daemon。
   *
   * @param repoRoot 仓库根（提供 Go 源码与 {@code environment/ide-extension}）
   * @param codeServerRelease 只读的已构建 code-server 发行目录
   * @param card 由 Studio 所有者绑定码兑换得到的本机卡片身份与凭据
   * @param recordsDir 私有日志目录（0700）
   */
  static ProductionDaemonFixture start(
      Path repoRoot, Path codeServerRelease, DaemonBinary.BoundCard card, Path recordsDir)
      throws IOException {
    return start(repoRoot, codeServerRelease, card, recordsDir, null);
  }

  static ProductionDaemonFixture startWithRecovery(
      Path repoRoot, DaemonBinary.BoundCard card, Path recordsDir, Path recovery)
      throws IOException {
    return start(repoRoot, null, card, recordsDir, recovery);
  }

  private static ProductionDaemonFixture start(
      Path repoRoot,
      Path codeServerRelease,
      DaemonBinary.BoundCard card,
      Path recordsDir,
      Path recovery)
      throws IOException {
    Path workspace = Files.createTempDirectory("kk-ide-acceptance-");
    String environmentId = card.environmentId();
    String fixtureId = UUID.randomUUID().toString();
    List<Path> logs = new ArrayList<>();
    Process started = null;
    try {
      restrictDirectory(workspace);
      Path distributionDir = workspace.resolve("distribution");
      Files.createDirectories(distributionDir);
      restrictDirectory(distributionDir);

      String binaryName =
          System.getProperty("os.name").toLowerCase().contains("win") ? "kk-cli.exe" : "kk-cli";
      Path daemonBinary = DaemonBinary.build(repoRoot, distributionDir.resolve(binaryName));
      copyTree(
          repoRoot.resolve("environment").resolve("ide-extension"),
          distributionDir.resolve("ide-extension"));

      Path runtimeDir = distributionDir.resolve("runtime");
      Files.createDirectories(runtimeDir);
      restrictDirectory(runtimeDir);
      if (recovery == null) {
        Files.createSymbolicLink(runtimeDir.resolve("code-server"), codeServerRelease);
      }

      Path homeDir = Files.createDirectory(workspace.resolve("home"));
      restrictDirectory(homeDir);
      Path installRoot = Files.createDirectory(homeDir.resolve(".kk-studio"));
      restrictDirectory(installRoot);
      Path cardRoot = installRoot.resolve("environments");
      Path dataDir = DaemonBinary.provisionCard(cardRoot, card);
      if (recovery != null) {
        Path ide = ensureOwnerOnlyDirectory(dataDir.resolve("ide"));
        Files.move(recovery, ide.resolve("recovery"));
      }

      Files.createDirectories(recordsDir);
      restrictDirectory(recordsDir);
      Path stdoutLog =
          Files.createFile(
              recordsDir.resolve(
                  "ide-acceptance-daemon-" + environmentId + "-" + fixtureId + ".log"));
      logs.add(stdoutLog);
      Path stderrLog =
          Files.createFile(
              recordsDir.resolve(
                  "ide-acceptance-daemon-" + environmentId + "-" + fixtureId + ".err.log"));
      logs.add(stderrLog);
      restrictFile(stdoutLog);
      restrictFile(stderrLog);
      Path metadataFile =
          recordsDir.resolve("ide-acceptance-daemon-" + environmentId + "-" + fixtureId + ".meta");
      logs.add(metadataFile);
      writePrivate(
          metadataFile, "fixtureId=" + fixtureId + "\nenvironmentId=" + environmentId + "\n");

      ProcessBuilder builder =
          new ProcessBuilder(
              daemonBinary.toString(),
              "daemon",
              "start",
              card.selector(),
              "--card-root",
              cardRoot.toAbsolutePath().toString(),
              "--runtime-dir",
              distributionDir.toAbsolutePath().toString());
      builder.directory(distributionDir.toFile());
      builder.redirectOutput(ProcessBuilder.Redirect.appendTo(stdoutLog.toFile()));
      builder.redirectError(ProcessBuilder.Redirect.appendTo(stderrLog.toFile()));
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
      ProductionDaemonFixture fixture =
          new ProductionDaemonFixture(
              workspace,
              dataDir,
              stdoutLog,
              stderrLog,
              metadataFile,
              recordsDir,
              environmentId,
              fixtureId,
              builder,
              started);
      fixture.recordDaemonProcess(started.pid());
      return fixture;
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
    // 与终端工作目录和 Daemon 的文档路径一致，即使临时目录本身是符号链接。
    return directory.toRealPath();
  }

  /** code-server 私有 extensions 目录；可在首个视图打开前预置只读测试扩展，Daemon 启动时只收紧权限、不删除其他扩展。 */
  Path ideExtensionsDirectory() throws IOException {
    return ensureOwnerOnlyDirectory(privateCodeServerDirectory().resolve("extensions"));
  }

  /** code-server 私有 user-data 目录；显式用户设置写入其 {@code User/settings.json}。 */
  Path ideUserDataDirectory() throws IOException {
    return ensureOwnerOnlyDirectory(privateCodeServerDirectory().resolve("user-data"));
  }

  Path ideRecoveryBackup(UUID viewId) {
    return dataDir.resolve("ide/recovery").resolve(viewId + ".json");
  }

  Path ideDocumentStoreState() {
    return dataDir.resolve("ide/documents/drafts.v1");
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
            .resolve("server/web/src/test/resources")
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

  /** Restarts the real process with the already provisioned synthetic card and unchanged data. */
  void restartPreservingData() throws IOException {
    List<ProcessHandle> previous = ownedHandles();
    retainedDescendants.addAll(previous);
    if (!stopGracefully(Duration.ofSeconds(STOP_GRACE_SECONDS)) || process.exitValue() != 0) {
      throw new IllegalStateException("the previous daemon did not shut down cleanly");
    }
    for (ProcessHandle child : previous) {
      if (awaitExit(child) != ExitOutcome.EXITED) {
        throw new IllegalStateException("a previous daemon descendant is still running");
      }
    }
    retainedDescendants.clear();
    process = launch.start();
    recordDaemonProcess(process.pid());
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

  // The daemon records attachment after registering the stream. Ignore other views and epochs.
  boolean bridgeAttached(UUID viewId, long epoch) throws IOException {
    String binding = " viewId=" + viewId + " bindingEpoch=" + epoch + " ";
    boolean attached = false;
    try (var reader = Files.newBufferedReader(stderrLog)) {
      String line;
      while ((line = reader.readLine()) != null) {
        if (line.contains("IDE bridge host attached" + binding)) {
          attached = true;
        } else if (line.contains("IDE bridge host detached" + binding)) {
          attached = false;
        }
      }
    }
    return attached;
  }

  Path metadataFile() {
    return metadataFile;
  }

  /** Records only public non-secret identities needed to attribute retained logs to an IDE view. */
  synchronized void recordView(UUID viewId, String daemonInstanceId) throws IOException {
    UUID instanceId = UUID.fromString(daemonInstanceId);
    Files.writeString(
        metadataFile,
        "viewId=" + viewId + " daemonInstanceId=" + instanceId + "\n",
        StandardCharsets.UTF_8,
        StandardOpenOption.APPEND);
    restrictFile(metadataFile);
  }

  private void recordDaemonProcess(long pid) throws IOException {
    Files.writeString(
        metadataFile, "daemonPid=" + pid + "\n", StandardCharsets.UTF_8, StandardOpenOption.APPEND);
    restrictFile(metadataFile);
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
    collectCodeServerLogs();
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

  /** Copies only managed code-server agent/extension-host logs into the private Studio records. */
  private void collectCodeServerLogs() {
    Path logsRoot = dataDir.resolve("ide/code-server/user-data/logs");
    if (!isDirectoryChainWithoutFollowingLinks(dataDir, logsRoot)) {
      return;
    }
    Path destinationRoot =
        recordsDir.resolve("ide-acceptance-code-server-logs-" + environmentId + "-" + fixtureId);
    boolean destinationCreated = false;
    try {
      Files.createDirectory(destinationRoot);
      destinationCreated = true;
      restrictDirectory(destinationRoot);
      Files.walkFileTree(
          logsRoot,
          new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes)
                throws IOException {
              if (attributes.isSymbolicLink() || !attributes.isDirectory()) {
                return FileVisitResult.SKIP_SUBTREE;
              }
              return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path source, BasicFileAttributes attributes)
                throws IOException {
              String name = source.getFileName().toString();
              if (!attributes.isRegularFile()
                  || attributes.isSymbolicLink()
                  || !(name.equals("remoteagent.log") || name.equals("remoteexthost.log"))) {
                return FileVisitResult.CONTINUE;
              }
              Path relative = logsRoot.relativize(source);
              Path destination = destinationRoot.resolve(relative);
              Path parent = destination.getParent();
              Files.createDirectories(parent);
              for (Path current = parent;
                  current != null && current.startsWith(destinationRoot);
                  current = current.getParent()) {
                restrictDirectory(current);
              }
              copyLogWithoutFollowingLinks(source, destination);
              return FileVisitResult.CONTINUE;
            }
          });
    } catch (IOException failure) {
      // Log collection is diagnostic-only and must not change fixture shutdown behavior.
      if (destinationCreated) {
        try {
          deleteTree(destinationRoot);
        } catch (RuntimeException ignored) {
          // A partial diagnostic artifact must not keep the fixture alive.
        }
      }
    }
  }

  private static boolean isDirectoryChainWithoutFollowingLinks(Path root, Path directory) {
    try {
      if (!Files.readAttributes(root, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS)
          .isDirectory()) {
        return false;
      }
      Path current = root;
      for (Path component : root.relativize(directory)) {
        current = current.resolve(component);
        if (!Files.readAttributes(current, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS)
            .isDirectory()) {
          return false;
        }
      }
      return true;
    } catch (IOException failure) {
      return false;
    }
  }

  private static void copyLogWithoutFollowingLinks(Path source, Path destination)
      throws IOException {
    BasicFileAttributes attributes =
        Files.readAttributes(source, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    if (!attributes.isRegularFile() || attributes.isSymbolicLink()) {
      return;
    }
    Files.createFile(destination, PosixFilePermissions.asFileAttribute(OWNER_ONLY_FILE));
    try (SeekableByteChannel input =
            Files.newByteChannel(
                source, Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS));
        SeekableByteChannel output =
            Files.newByteChannel(destination, Set.of(StandardOpenOption.WRITE))) {
      ByteBuffer buffer = ByteBuffer.allocate(8192);
      while (input.read(buffer) >= 0) {
        buffer.flip();
        while (buffer.hasRemaining()) {
          output.write(buffer);
        }
        buffer.clear();
      }
    }
    restrictFile(destination);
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
