package fun.fengwk.kkstudio.web;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.chatspace.ChatSpaceService;
import fun.fengwk.kkstudio.chatspace.ChatSpaceSessionCreation;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceSessionCreateDTO;
import fun.fengwk.kkstudio.common.hash.Sha256;
import fun.fengwk.kkstudio.common.resource.ResourceRef;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.settings.StudioNoiseKeys;
import fun.fengwk.kkstudio.platform.storage.service.SessionBlobRefManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageFileGrants;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceipt.Binding;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceiptRepository;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;

/** Uses real storage metadata and file grants; only the backing object store is in-memory. */
final class RealResourceDownloadScenario {
  private static final String MEDIA_TYPE = "text/plain";
  private static final String FILENAME = "resource.txt";

  private final StudioAccountService accounts;
  private final ChatSpaceService spaces;
  private final ChatSpaceSessionCreation sessions;
  private final StorageUploadService uploads;
  private final SessionBlobRefManager refs;
  private final StorageFileGrants grants;
  private final TransactionTemplate transactions;
  private final StudioNoiseKeys studioIdentity;
  private final TempUploadReceiptRepository receipts;
  private final JdbcTemplate jdbc;

  RealResourceDownloadScenario(
      StudioAccountService accounts,
      ChatSpaceService spaces,
      ChatSpaceSessionCreation sessions,
      StorageUploadService uploads,
      SessionBlobRefManager refs,
      StorageFileGrants grants,
      PlatformTransactionManager transactionManager,
      StudioNoiseKeys studioIdentity,
      TempUploadReceiptRepository receipts,
      JdbcTemplate jdbc) {
    this.accounts = accounts;
    this.spaces = spaces;
    this.sessions = sessions;
    this.uploads = uploads;
    this.refs = refs;
    this.grants = grants;
    this.transactions = new TransactionTemplate(transactionManager);
    this.studioIdentity = studioIdentity;
    this.receipts = receipts;
    this.jdbc = jdbc;
  }

  void run(
      Path temp, EnvironmentExecProcessIntegrationTest fixture, Function<Long, Long> createAgent)
      throws Exception {
    String username = "cli-resource-user";
    String password = UUID.randomUUID().toString();
    accounts.create(username, password, StudioRole.USER);
    var login = accounts.login(username, password);
    Long actor = login.user().id();
    Long space = spaces.create(actor, "Resource download target").id();
    Long sourceSpace = spaces.create(actor, "Resource download source").id();
    Long agent = createAgent.apply(actor);
    byte[] bytes =
        "Synthetic original file: café\r\nSecond line\n".getBytes(StandardCharsets.UTF_8);
    Path sourceFile = Files.write(temp.resolve("source.txt"), bytes);

    try (var cli = fixture.openRealCli(temp, login, space, agent, "resource-host", "work", null)) {
      Long sourceSession =
          sessions
              .create(
                  actor,
                  sourceSpace,
                  UUID.randomUUID(),
                  new ChatSpaceSessionCreateDTO(
                      "Original resource",
                      null,
                      cli.environment().value(),
                      cli.workdir().toString(),
                      WorkspaceMode.EXISTING,
                      agent,
                      null))
              .sessionId();
      StorageUploadService.StagedUpload upload;
      try (var stream = Files.newInputStream(sourceFile)) {
        upload = uploads.stage("source.txt", MEDIA_TYPE, stream, bytes.length);
      }
      UUID token =
          transactions.execute(
              ignored -> {
                Long blob = uploads.lockReady(upload.uploadId()).blobId();
                refs.retainRef(sourceSession, blob);
                UUID issued = grants.issue(blob);
                uploads.delete(upload.uploadId());
                return issued;
              });

      // A formal link held in another space is readable, but the Temp belongs to this execution.
      String uri = ResourceRef.sessionResourceUri(token);
      var success = cli.run("resource", "download", uri);
      assertFalse(success.error(), "download with a live formal grant failed");
      var result = parse(cli, checkedOutput(success.text(), token));
      assertEquals(MEDIA_TYPE, result.path("mediaType").asText());
      JsonNode size = result.path("sizeBytes");
      assertTrue(size.isIntegralNumber(), "sizeBytes must be a JSON integer for the CLI renderer");
      assertEquals(bytes.length, size.longValue());
      Path file = Path.of(result.path("path").asText());
      Path tempRoot = cli.workdir().resolve(".kk-studio/temp");
      Path scopedRoot =
          tempRoot
              .resolve(studioIdentity.deploymentId().toString())
              .resolve(cli.environment().toString());
      assertTrue(file.isAbsolute() && file.normalize().equals(file));
      assertEquals(scopedRoot, file.getParent().getParent());
      assertEquals(FILENAME, file.getFileName().toString());
      assertTrue(Files.isRegularFile(file));
      assertArrayEquals(bytes, Files.readAllBytes(file));
      var receipt =
          receipts
              .findActiveByEntry(
                  cli.environment().value(),
                  UUID.fromString(file.getParent().getFileName().toString()))
              .orElseThrow();
      assertEquals(
          new Binding(
              actor,
              space,
              cli.sessionId(),
              cli.threadId(),
              null,
              cli.environment().value(),
              cli.workdir().toString()),
          receipt.registration().binding());
      assertEquals(FILENAME, receipt.registration().filename());
      assertEquals(MEDIA_TYPE, receipt.registration().mediaType());
      assertEquals(bytes.length, receipt.registration().sizeBytes());
      assertEquals(Sha256.hex(bytes), receipt.registration().sha256());
      assertFalse(receipt.consumed());
      assertFalse(
          refs.contains(cli.sessionId(), upload.blobId()), "download must not add a formal hold");

      assertEquals(1L, receiptCount());
      var plain = cli.text("resource", "download", uri);
      assertFalse(plain.error(), "default resource download output failed");
      var lines = checkedOutput(plain.text(), token).lines().toList();
      assertEquals(2, lines.size());
      Path second = Path.of(lines.getFirst());
      assertEquals(scopedRoot, second.getParent().getParent());
      assertEquals(FILENAME, second.getFileName().toString());
      assertArrayEquals(bytes, Files.readAllBytes(second));
      assertEquals(MEDIA_TYPE + "  " + bytes.length + " bytes", lines.getLast());
      assertEquals(2L, receiptCount());
      var publishedPaths = tempPaths(tempRoot);
      assertDenied(cli, UUID.randomUUID());
      transactions.executeWithoutResult(ignored -> refs.releaseRef(sourceSession, upload.blobId()));
      assertTrue(grants.resolve(token).isEmpty(), "last formal hold must revoke the file grant");
      assertDenied(cli, token);
      assertEquals(2L, receiptCount(), "denied downloads must not register Temp receipts");
      assertEquals(publishedPaths, tempPaths(tempRoot), "denied downloads must not alter Temp");
      assertArrayEquals(bytes, Files.readAllBytes(file));
      assertArrayEquals(bytes, Files.readAllBytes(second));
    }
  }

  private static List<Path> tempPaths(Path tempRoot) throws IOException {
    try (var paths = Files.walk(tempRoot)) {
      return paths.sorted().toList();
    }
  }

  private long receiptCount() {
    return jdbc.queryForObject("select count(*) from temp_upload", Long.class);
  }

  private static void assertDenied(RealExecutionCli cli, UUID token) throws Exception {
    var failure = cli.run("resource", "download", ResourceRef.sessionResourceUri(token));
    assertTrue(failure.error(), "download without a live formal grant succeeded");
    failure.assertCapabilityFailure();
    String output = checkedOutput(failure.text(), token).strip();
    String exit = "[Command exited with code 1.]";
    assertTrue(output.endsWith(exit), "expected the real CLI to exit with status 1");
    var diagnostic = parse(cli, output.substring(0, output.length() - exit.length()));
    assertEquals("FORBIDDEN", diagnostic.path("code").asText());
    assertEquals("NOT_STARTED", diagnostic.path("outcome").asText());
    assertFalse(diagnostic.has("path"), "a denied download must not return a path");
  }

  private static String checkedOutput(String output, UUID token) {
    assertFalse(output.contains(token.toString()), "CLI output must not disclose the file grant");
    return output;
  }

  private static JsonNode parse(RealExecutionCli cli, String output) {
    try {
      return cli.json().readTree(output);
    } catch (JacksonException malformed) {
      return fail("expected a resource download JSON response");
    }
  }
}
