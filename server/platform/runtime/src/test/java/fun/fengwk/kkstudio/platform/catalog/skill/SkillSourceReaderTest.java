package fun.fengwk.kkstudio.platform.catalog.skill;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.catalog.skill.SkillSource.Candidate;
import fun.fengwk.kkstudio.platform.catalog.skill.SkillSource.Snapshot;
import fun.fengwk.kkstudio.platform.settings.OutboundDestinationPolicy;
import fun.fengwk.kkstudio.platform.settings.OutboundDestinationResolver;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 通过本机 HTTPS 服务与 git http-backend 走完整的生产传输路径。
 *
 * <p>仓库主机名在任何 DNS 中都不存在，读取成功即证明 Git 只使用了注入的固定地址。
 */
class SkillSourceReaderTest {

  private static final String HOST = "skills.kk-studio.invalid";
  private static final String TOKEN = "test-token-value";
  private static final String PASSWORD = "changeit";
  private static final long DOWNLOAD_LIMIT = 8L << 20;
  private static final Duration TIMEOUT = Duration.ofSeconds(60);

  @TempDir static Path identity;
  @TempDir Path directory;

  private static SSLContext tls;
  private static Path certificate;
  private static Path httpBackend;

  private final List<Throwable> serverFailures = Collections.synchronizedList(new ArrayList<>());
  private ExecutorService executor;
  private HttpsServer server;
  private volatile HttpHandler handler;
  private Path work;
  private Path workspaces;

  @BeforeAll
  static void createIdentity() throws Exception {
    Path keyStore = identity.resolve("identity.p12");
    certificate = identity.resolve("certificate.pem");
    String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
    command(
        identity,
        keytool,
        "-genkeypair",
        "-alias",
        "git",
        "-keyalg",
        "RSA",
        "-keysize",
        "2048",
        "-validity",
        "1",
        "-dname",
        "CN=" + HOST,
        "-ext",
        "SAN=dns:" + HOST,
        "-keystore",
        keyStore.toString(),
        "-storetype",
        "PKCS12",
        "-storepass",
        PASSWORD);
    command(
        identity,
        keytool,
        "-exportcert",
        "-rfc",
        "-alias",
        "git",
        "-keystore",
        keyStore.toString(),
        "-storepass",
        PASSWORD,
        "-file",
        certificate.toString());
    KeyStore store = KeyStore.getInstance("PKCS12");
    try (InputStream input = Files.newInputStream(keyStore)) {
      store.load(input, PASSWORD.toCharArray());
    }
    KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
    keys.init(store, PASSWORD.toCharArray());
    tls = SSLContext.getInstance("TLS");
    tls.init(keys.getKeyManagers(), null, null);
    httpBackend =
        Path.of(command(identity, "git", "--exec-path").strip()).resolve("git-http-backend");
  }

  @BeforeEach
  void start() throws Exception {
    work = Files.createDirectory(directory.resolve("work"));
    workspaces = Files.createDirectory(directory.resolve("workspaces"));
    git("init", "--quiet", "--initial-branch=trunk");
    handler = this::serveRepository;
    executor = Executors.newVirtualThreadPerTaskExecutor();
    server = HttpsServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
    server.setHttpsConfigurator(new HttpsConfigurator(tls));
    server.setExecutor(executor);
    server.createContext(
        "/",
        exchange -> {
          try (exchange) {
            handler.handle(exchange);
          } catch (IOException | RuntimeException | Error error) {
            serverFailures.add(error);
          }
        });
    server.start();
  }

  @AfterEach
  void stop() throws IOException {
    server.stop(0);
    executor.shutdownNow();
    try (Stream<Path> remaining = Files.list(workspaces)) {
      assertEquals(List.of(), remaining.toList(), "temporary workspaces must be removed");
    }
  }

  @Test
  void readsDefaultBranchIntoDeterministicArchives() throws Exception {
    write("README.md", "outside\n");
    // 检出转换与归档替换都不得影响读到的内容。
    write(".gitattributes", "* text eol=crlf ident export-subst\n");
    skill("skills/beta", "beta");
    skill("skills/alpha", "alpha");
    write("skills/alpha/scripts/run.sh", "#!/bin/sh\necho $Id$ $Format:%H$\n");
    write("skills/alpha/资料.md", "text\n");
    assertTrue(work.resolve("skills/alpha/scripts/run.sh").toFile().setExecutable(true));
    String first = commit();

    Snapshot snapshot = reader().read(url(), null, null);

    assertEquals(url(), snapshot.repository());
    assertEquals("trunk", snapshot.branch());
    assertEquals(first, snapshot.commit());
    assertEquals(
        List.of("skills/alpha", "skills/beta"),
        snapshot.skills().stream().map(Candidate::path).toList());
    Candidate alpha = snapshot.skills().getFirst();
    assertEquals("alpha", alpha.name());
    assertEquals("About alpha", alpha.description());
    byte[] bytes = SkillPackageArchive.build("tools", "about", snapshot.skills());
    Path archive = Files.write(directory.resolve("tools.zip"), bytes);
    try (ZipFile zip = new ZipFile(archive.toFile())) {
      assertEquals(
          List.of(
              "manifest.json",
              "skills/0/SKILL.md",
              "skills/0/scripts/run.sh",
              "skills/0/资料.md",
              "skills/1/SKILL.md"),
          zip.stream().map(ZipEntry::getName).toList());
      assertNull(zip.getEntry("skills/0/SKILL.md").getComment());
      String manifest =
          new String(
              zip.getInputStream(zip.getEntry("manifest.json")).readAllBytes(),
              StandardCharsets.UTF_8);
      assertTrue(manifest.contains("\"path\":\"skills/1/SKILL.md\""));
      ZipEntry script = zip.getEntry("skills/0/scripts/run.sh");
      assertEquals("x", script.getComment());
      assertEquals(
          "#!/bin/sh\necho $Id$ $Format:%H$\n",
          new String(zip.getInputStream(script).readAllBytes(), StandardCharsets.UTF_8));
    }

    write("README.md", "changed outside the skills\n");
    git("checkout", "--quiet", "-b", "feature/next");
    String second = commit();
    Snapshot next = reader().read(url(), "feature/next", null);
    assertEquals("feature/next", next.branch());
    assertEquals(second, next.commit());
    assertNotEquals(first, second);
    assertArrayEquals(bytes, SkillPackageArchive.build("tools", "about", next.skills()));
  }

  @Test
  void readsOnlyBranches() throws Exception {
    skill(".", "root");
    commit();
    git("tag", "v1");
    git("tag", "refs/heads/shadow");

    assertEquals(".", reader().read(url(), "trunk", "").skills().getFirst().path());
    assertReason("SKILL_BRANCH_NOT_FOUND", () -> reader().read(url(), "v1", null));
    assertReason("SKILL_BRANCH_NOT_FOUND", () -> reader().read(url(), "shadow", null));
  }

  @Test
  void reportsRepositoryWithoutCommits() {
    assertReason("SKILL_BRANCH_NOT_FOUND", () -> reader().read(url(), null, null));
  }

  @Test
  void tokenReachesOnlyTheRequestHeader() throws Exception {
    skill("a", "private");
    commit();
    String expected =
        "Basic "
            + Base64.getEncoder()
                .encodeToString(("x-access-token:" + TOKEN).getBytes(StandardCharsets.UTF_8));
    handler =
        exchange -> {
          if (!expected.equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
            exchange.getResponseHeaders().set("WWW-Authenticate", "Basic realm=\"" + TOKEN + "\"");
            respond(exchange, 401, TOKEN);
            return;
          }
          assertNoTokenOutsideProcessEnvironment(expected.substring("Basic ".length()));
          serveRepository(exchange);
        };

    Snapshot snapshot = reader().read(url(), null, TOKEN);

    assertEquals("private", snapshot.skills().getFirst().name());
    assertFalse(snapshot.toString().contains(TOKEN));
    assertEquals(List.of(), serverFailures);

    // 服务端把令牌写进响应正文与质询，错误链也不得带出。
    assertReason("SKILL_SOURCE_UNAVAILABLE", () -> reader().read(url(), null, null));
    assertReason("SKILL_SOURCE_UNAVAILABLE", () -> reader().read(url(), null, TOKEN + "-wrong"));
    assertReason("SKILL_TOKEN_INVALID", () -> reader().read(url(), null, TOKEN + "\r\nX: y"));
  }

  private void assertNoTokenOutsideProcessEnvironment(String encoded) throws IOException {
    List<String> commands =
        ProcessHandle.current()
            .descendants()
            .map(process -> String.join(" ", process.info().arguments().orElse(new String[0])))
            .toList();
    assertTrue(commands.stream().anyMatch(command -> command.contains(url())));
    assertTrue(commands.stream().noneMatch(line -> line.contains(TOKEN) || line.contains(encoded)));
    try (Stream<Path> files = Files.walk(workspaces)) {
      for (Path file : files.filter(Files::isRegularFile).toList()) {
        String content = Files.readString(file, StandardCharsets.ISO_8859_1);
        assertFalse(content.contains(TOKEN) || content.contains(encoded));
      }
    }
  }

  @Test
  void refusesGitWithoutAddressPinning() {
    var error =
        assertThrows(
            DomainException.class,
            () -> SkillSourceGit.requireAddressPinning("http.followRedirects\nhttp.proxy\n"));
    assertEquals("SKILL_SOURCE_GIT_UNAVAILABLE", error.reason());
  }

  @Test
  void neverFollowsRedirects() {
    List<String> requests = Collections.synchronizedList(new ArrayList<>());
    handler =
        exchange -> {
          requests.add(exchange.getRequestURI().getPath());
          exchange
              .getResponseHeaders()
              .set("Location", url().replace("/source", "/moved") + "/info/refs");
          respond(exchange, 302, "");
        };

    assertReason("SKILL_SOURCE_REDIRECTED", () -> reader().read(url(), null, TOKEN));
    assertEquals(List.of("/source/.git/info/refs"), requests);
  }

  @Test
  void refusesHostsWithAnyDisallowedAddress() throws Exception {
    List<String> requests = Collections.synchronizedList(new ArrayList<>());
    handler = exchange -> requests.add(exchange.getRequestURI().getPath());
    InetAddress[] mixed = {InetAddress.getByName("8.8.8.8"), InetAddress.getByName("127.0.0.1")};
    SkillSourceReader reader =
        new SkillSourceReader(
            new OutboundDestinationResolver(() -> new OutboundDestinationPolicy(""), host -> mixed),
            workspaces,
            DOWNLOAD_LIMIT,
            TIMEOUT,
            certificate);

    assertReason("SKILL_SOURCE_HOST_UNAVAILABLE", () -> reader.read(url(), null, TOKEN));
    assertEquals(List.of(), requests);
  }

  @Test
  void requiresATrustedCertificate() throws Exception {
    skill("a", "a");
    commit();
    SkillSourceReader reader =
        new SkillSourceReader(loopback(), workspaces, DOWNLOAD_LIMIT, TIMEOUT, null);
    assertReason("SKILL_SOURCE_UNAVAILABLE", () -> reader.read(url(), null, null));
  }

  @Test
  void rejectsUnsafeOrAmbiguousRepositories() throws Exception {
    skill("a", "same");
    skill("b", "same");
    commit();
    assertReason("SKILL_NAME_DUPLICATE", () -> reader().read(url(), null, null));

    write("b/SKILL.md", "no front matter\n");
    commit();
    assertReason("SKILL_INVALID", () -> reader().read(url(), null, null));

    skill("b", "other");
    Files.createSymbolicLink(work.resolve("b/link"), Path.of("/etc/passwd"));
    commit();
    assertReason("SKILL_SOURCE_UNSAFE", () -> reader().read(url(), null, null));

    Files.delete(work.resolve("b/link"));
    git("add", "--all");
    git(
        "update-index",
        "--add",
        "--cacheinfo",
        "160000," + git("rev-parse", "HEAD").strip() + ",m");
    git("commit", "--quiet", "-m", "submodule");
    assertReason("SKILL_SOURCE_UNSAFE", () -> reader().read(url(), null, null));
  }

  @Test
  void stopsDownloadsOverTheLimit() throws Exception {
    skill("a", "a");
    byte[] incompressible = new byte[(int) DOWNLOAD_LIMIT + 1];
    new Random(1).nextBytes(incompressible);
    Files.write(work.resolve("large.bin"), incompressible);
    commit();
    assertReason("SKILL_SOURCE_LIMIT_EXCEEDED", () -> reader().read(url(), null, null));
  }

  @Test
  void timeoutTerminatesTheTransfer() throws Exception {
    CountDownLatch release = new CountDownLatch(1);
    handler = exchange -> awaitQuietly(release);
    try {
      SkillSourceReader reader =
          new SkillSourceReader(
              loopback(), workspaces, DOWNLOAD_LIMIT, Duration.ofSeconds(2), certificate);
      assertReason("SKILL_SOURCE_TIMEOUT", () -> reader.read(url(), null, TOKEN));
      assertNoTransferProcess();
    } finally {
      release.countDown();
    }
  }

  @Test
  void rejectsConcurrentReadsBeyondFourUntilReleased() throws Exception {
    skill("a", "a");
    commit();
    SkillSourceReader reader = reader();

    assertFourConcurrentReads(reader);
    assertEquals("a", reader.read(url(), null, null).skills().getFirst().name());
  }

  @Test
  void releasesPermitAfterFailureAndCancellation() throws Exception {
    skill("a", "a");
    commit();
    SkillSourceReader reader = reader();

    assertReason("SKILL_TOKEN_INVALID", () -> reader.read(url(), null, TOKEN + "\r\n"));
    assertFourConcurrentReads(reader);

    CountDownLatch requested = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    handler =
        exchange -> {
          requested.countDown();
          awaitQuietly(release);
        };
    AtomicReference<Throwable> failure = new AtomicReference<>();
    Thread caller =
        new Thread(
            () -> {
              try {
                reader.read(url(), null, null);
              } catch (Throwable error) {
                failure.set(error);
              }
            });
    try {
      caller.start();
      assertTrue(requested.await(30, TimeUnit.SECONDS));
      caller.interrupt();
      caller.join(TimeUnit.SECONDS.toMillis(30));
      assertFalse(caller.isAlive());
      assertEquals("SKILL_SOURCE_CANCELLED", ((DomainException) failure.get()).reason());
    } finally {
      release.countDown();
    }
    assertFourConcurrentReads(reader);
  }

  private void assertFourConcurrentReads(SkillSourceReader reader) throws Exception {
    CountDownLatch entered = new CountDownLatch(4);
    CountDownLatch release = new CountDownLatch(1);
    handler =
        exchange -> {
          entered.countDown();
          awaitQuietly(release);
          serveRepository(exchange);
        };
    ExecutorService callers = Executors.newFixedThreadPool(4);
    try {
      List<Future<Snapshot>> reads = new ArrayList<>();
      for (int index = 0; index < 4; index++) {
        reads.add(callers.submit(() -> reader.read(url(), null, null)));
      }
      assertTrue(entered.await(30, TimeUnit.SECONDS));
      long start = System.nanoTime();
      assertReason("SKILL_SOURCE_BUSY", () -> reader.read(url(), null, null));
      assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(2));
      release.countDown();
      for (var read : reads) {
        assertEquals("a", read.get(30, TimeUnit.SECONDS).skills().getFirst().name());
      }
    } finally {
      release.countDown();
      callers.shutdownNow();
    }
  }

  @Test
  void interruptionTerminatesTheTransfer() throws Exception {
    CountDownLatch requested = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    handler =
        exchange -> {
          requested.countDown();
          awaitQuietly(release);
        };
    AtomicReference<Throwable> failure = new AtomicReference<>();
    AtomicReference<Boolean> interrupted = new AtomicReference<>();
    Thread caller =
        new Thread(
            () -> {
              try {
                reader().read(url(), null, TOKEN);
              } catch (RuntimeException | Error error) {
                failure.set(error);
                interrupted.set(Thread.currentThread().isInterrupted());
              }
            });
    try {
      caller.start();
      assertTrue(requested.await(30, TimeUnit.SECONDS));
      caller.interrupt();
      caller.join(TimeUnit.SECONDS.toMillis(30));
      assertFalse(caller.isAlive());
      assertEquals("SKILL_SOURCE_CANCELLED", ((DomainException) failure.get()).reason());
      assertTrue(interrupted.get());
      assertNoTransferProcess();
    } finally {
      release.countDown();
    }
  }

  private void assertNoTransferProcess() {
    assertTrue(
        ProcessHandle.allProcesses()
            .map(process -> String.join(" ", process.info().arguments().orElse(new String[0])))
            .noneMatch(command -> command.contains(url())));
  }

  private SkillSourceReader reader() {
    return new SkillSourceReader(loopback(), workspaces, DOWNLOAD_LIMIT, TIMEOUT, certificate);
  }

  private static OutboundDestinationResolver loopback() {
    return new OutboundDestinationResolver(
        () -> new OutboundDestinationPolicy("127.0.0.1/32"),
        host -> {
          assertEquals(HOST, host);
          return new InetAddress[] {InetAddress.getByName("127.0.0.1")};
        });
  }

  private String url() {
    return "https://" + HOST + ":" + server.getAddress().getPort() + "/source/.git";
  }

  private static void assertReason(String reason, Runnable action) {
    DomainException error = assertThrows(DomainException.class, action::run);
    StringWriter trace = new StringWriter();
    error.printStackTrace(new PrintWriter(trace));
    assertEquals(reason, error.reason(), trace::toString);
    assertFalse(trace.toString().contains(TOKEN));
  }

  private void skill(String path, String name) throws IOException {
    write(
        path + "/SKILL.md",
        "---\nname: " + name + "\ndescription: About " + name + "\n---\nBody\n");
  }

  private void write(String path, String content) throws IOException {
    Path file = work.resolve(path);
    Files.createDirectories(file.getParent());
    Files.writeString(file, content);
  }

  private String commit() throws Exception {
    git("add", "--all");
    git("commit", "--quiet", "-m", "change");
    return git("rev-parse", "HEAD").strip();
  }

  private String git(String... arguments) throws Exception {
    List<String> command = new ArrayList<>(List.of("git"));
    command.addAll(List.of(arguments));
    return command(work, command.toArray(String[]::new));
  }

  private static String command(Path directory, String... arguments) throws Exception {
    ProcessBuilder builder =
        new ProcessBuilder(arguments).directory(directory.toFile()).redirectErrorStream(true);
    isolateGit(builder.environment(), directory);
    Process process = builder.start();
    process.getOutputStream().close();
    String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    assertEquals(0, process.waitFor(), output);
    return output;
  }

  private static void isolateGit(Map<String, String> environment, Path home) {
    environment.keySet().removeIf(name -> name.startsWith("GIT_"));
    environment.put("HOME", home.toString());
    environment.put("GIT_CONFIG_NOSYSTEM", "1");
    environment.put("GIT_CONFIG_GLOBAL", "/dev/null");
    for (String role : List.of("AUTHOR", "COMMITTER")) {
      environment.put("GIT_" + role + "_NAME", "Test");
      environment.put("GIT_" + role + "_EMAIL", "test@example.invalid");
    }
  }

  /** 把请求按 CGI 约定转给 git http-backend。 */
  private void serveRepository(HttpExchange exchange) throws IOException {
    ProcessBuilder builder =
        new ProcessBuilder(httpBackend.toString()).redirectError(ProcessBuilder.Redirect.DISCARD);
    Map<String, String> environment = builder.environment();
    isolateGit(environment, directory);
    String path = exchange.getRequestURI().getPath();
    environment.put("GIT_HTTP_EXPORT_ALL", "1");
    environment.put("PATH_TRANSLATED", work + path.substring("/source".length()));
    environment.put("PATH_INFO", path);
    environment.put("REQUEST_METHOD", exchange.getRequestMethod());
    environment.put(
        "QUERY_STRING",
        exchange.getRequestURI().getQuery() == null ? "" : exchange.getRequestURI().getQuery());
    header(exchange, "Content-Type", environment, "CONTENT_TYPE");
    header(exchange, "Content-Encoding", environment, "HTTP_CONTENT_ENCODING");
    header(exchange, "Git-Protocol", environment, "GIT_PROTOCOL");
    byte[] request = exchange.getRequestBody().readAllBytes();
    environment.put("CONTENT_LENGTH", Integer.toString(request.length));
    Process process = builder.start();
    try (var stdin = process.getOutputStream()) {
      stdin.write(request);
    }
    try (InputStream stdout = process.getInputStream()) {
      int status = 200;
      for (String line = line(stdout); !line.isEmpty(); line = line(stdout)) {
        String[] parts = line.split(": ", 2);
        if (parts[0].equals("Status")) {
          status = Integer.parseInt(parts[1].substring(0, 3));
        } else {
          exchange.getResponseHeaders().set(parts[0], parts[1]);
        }
      }
      exchange.sendResponseHeaders(status, 0);
      try {
        stdout.transferTo(exchange.getResponseBody());
        exchange.getResponseBody().close();
      } catch (IOException disconnected) {
        // 超限与取消测试中客户端会主动断开。
      }
    } finally {
      process.destroyForcibly();
    }
  }

  private static void header(
      HttpExchange exchange, String header, Map<String, String> environment, String variable) {
    String value = exchange.getRequestHeaders().getFirst(header);
    if (value != null) {
      environment.put(variable, value);
    }
  }

  private static String line(InputStream input) throws IOException {
    StringBuilder line = new StringBuilder();
    for (int value = input.read(); value >= 0 && value != '\n'; value = input.read()) {
      line.append((char) value);
    }
    return line.toString().strip();
  }

  private static void respond(HttpExchange exchange, int status, String body) throws IOException {
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
    if (bytes.length > 0) {
      exchange.getResponseBody().write(bytes);
    }
  }

  private static void awaitQuietly(CountDownLatch latch) {
    try {
      latch.await(60, TimeUnit.SECONDS);
    } catch (InterruptedException error) {
      Thread.currentThread().interrupt();
    }
  }
}
