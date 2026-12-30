package fun.fengwk.kkstudio.platform.harness.model;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.github.benmanes.caffeine.cache.Ticker;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.apache.ApacheHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;

import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.builtin.port.ModelGateway;
import fun.fengwk.kkstudio.harness.model.ImageInputTier;
import fun.fengwk.kkstudio.harness.model.ModelDescriptor;
import fun.fengwk.kkstudio.harness.model.ModelInputModality;
import fun.fengwk.kkstudio.harness.model.ModelVariant;
import fun.fengwk.kkstudio.harness.model.cache.PromptCacheRetention;
import fun.fengwk.kkstudio.harness.model.cache.ProviderCacheControl;
import fun.fengwk.kkstudio.harness.model.provider.ModelCallTimeoutPolicy;
import fun.fengwk.kkstudio.harness.model.provider.ProviderContentBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderImageBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderMediaCapabilities;
import fun.fengwk.kkstudio.harness.model.provider.ProviderMessage;
import fun.fengwk.kkstudio.harness.model.provider.ProviderMessageRole;
import fun.fengwk.kkstudio.harness.model.provider.ProviderRequest;
import fun.fengwk.kkstudio.harness.model.provider.ProviderResourceBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderTextBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.platform.harness.admission.ConcurrencyAdmission;
import fun.fengwk.kkstudio.platform.storage.StorageObjectKeys;
import fun.fengwk.kkstudio.platform.storage.persistence.StorageBlobRepository;
import fun.fengwk.kkstudio.platform.storage.s3.S3StorageProperties;
import fun.fengwk.kkstudio.platform.storage.s3.S3StorageService;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobContentService;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageFileGrants;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlob;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

@Timeout(20)
class ProviderImageModelViewServiceDownloadTest {

  private static final String MEDIA_TYPE = "image/png";
  private static final String BUCKET = "blob-tests";
  private static final UUID TOKEN = new UUID(1, 1);
  private static final Long SOURCE = 1L;
  private static final Long CANDIDATE = 11L;
  private static final Long UPLOAD = 12L;
  private static final Set<ModelInputModality> IMAGES = Set.of(ModelInputModality.IMAGE);

  private final Map<String, byte[]> objects = new ConcurrentHashMap<>();
  private final byte[] png = TestImages.png(32, 20);
  private final AtomicInteger gets = new AtomicInteger();
  private final CountDownLatch firstTwoGets = new CountDownLatch(2);
  private final CountDownLatch respond = new CountDownLatch(1);
  private HttpServer server;
  private ExecutorService handlers;
  private S3Client client;
  private StorageBlobContentService content;
  private ProviderImageModelViewService views;
  private StorageBlobManager blobs;
  private StorageBlobRepository repository;
  private StorageUploadService uploads;
  private StorageFileGrants grants;

  @BeforeEach
  void setUp() throws IOException {
    putObject(SOURCE, png);
    putObject(2L, png);
    putObject(3L, png);
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    handlers = Executors.newVirtualThreadPerTaskExecutor();
    server.setExecutor(handlers);
    server.createContext(
        "/",
        exchange -> {
          try (exchange) {
            if (!"GET".equals(exchange.getRequestMethod())) {
              exchange.sendResponseHeaders(405, -1);
              return;
            }
            gets.incrementAndGet();
            firstTwoGets.countDown();
            try {
              if (!respond.await(8, TimeUnit.SECONDS)) {
                exchange.sendResponseHeaders(500, -1);
                return;
              }
            } catch (InterruptedException error) {
              Thread.currentThread().interrupt();
              return;
            }
            byte[] bytes = objects.get(exchange.getRequestURI().getPath());
            if (bytes == null) {
              exchange.sendResponseHeaders(404, -1);
              return;
            }
            exchange.getResponseHeaders().set("Content-Type", MEDIA_TYPE);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
          }
        });
    server.start();
    client =
        S3Client.builder()
            .endpointOverride(URI.create("http://127.0.0.1:" + server.getAddress().getPort()))
            .region(Region.US_EAST_1)
            .credentialsProvider(
                StaticCredentialsProvider.create(
                    AwsBasicCredentials.create("test-access-key", "test-secret-key")))
            .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
            .httpClientBuilder(ApacheHttpClient.builder().socketTimeout(Duration.ofSeconds(10)))
            .build();
    S3StorageProperties properties = new S3StorageProperties();
    properties.setBucket(BUCKET);
    var transactions = mock(PlatformTransactionManager.class);
    when(transactions.getTransaction(any()))
        .thenAnswer(invocation -> new SimpleTransactionStatus());
    blobs = mock(StorageBlobManager.class);
    when(blobs.retain(any())).thenAnswer(invocation -> blob(invocation.getArgument(0)));
    when(blobs.getBlob(any())).thenAnswer(invocation -> blob(invocation.getArgument(0)));
    when(blobs.release(any())).thenReturn(true);
    repository = mock(StorageBlobRepository.class);
    uploads = mock(StorageUploadService.class);
    grants = mock(StorageFileGrants.class);
    when(grants.resolve(TOKEN)).thenReturn(Optional.of(SOURCE));
    content =
        new StorageBlobContentService(
            blobs, new S3StorageService(properties, client), transactions);
    views = new ProviderImageModelViewService(content, blobs, repository, uploads, transactions);
  }

  @AfterEach
  void tearDown() {
    respond.countDown();
    server.stop(0);
    handlers.close();
    if (client != null) {
      client.close();
    }
  }

  @Test
  void coldImageViewsShareInlineDownloadLimit() throws Exception {
    ProviderInlineBlobReader inline =
        new ProviderInlineBlobReader(
            content, ProviderInlineBlobReader.Limits.DEFAULT, Ticker.systemTicker());
    try (var workers = Executors.newFixedThreadPool(2)) {
      var inlineRead =
          workers.submit(() -> inline.readDataUri(1L, MEDIA_TYPE, png.length, 100_000L));
      var imageRead =
          workers.submit(() -> views.resolve(2L, MEDIA_TYPE, png.length, ImageInputTier.P720));
      FutureTask<ProviderImageModelViewService.ModelView> thirdRead =
          new FutureTask<>(() -> views.resolve(3L, MEDIA_TYPE, png.length, ImageInputTier.P720));
      Thread third = Thread.ofPlatform().daemon().unstarted(thirdRead);
      try {
        assertTrue(firstTwoGets.await(5, TimeUnit.SECONDS));
        third.start();
        await()
            .atMost(Duration.ofSeconds(4))
            .until(
                () ->
                    gets.get() > 2
                        || Arrays.stream(third.getStackTrace())
                            .anyMatch(
                                frame ->
                                    frame.getClassName().equals(Semaphore.class.getName())
                                        && frame.getMethodName().equals("acquire")));
        assertEquals(2, gets.get(), "third GET must wait for one of the two active downloads");
      } finally {
        respond.countDown();
        third.join(5_000L);
      }
      assertTrue(inlineRead.get(5, TimeUnit.SECONDS).startsWith("data:image/png;base64,"));
      assertEquals(2L, imageRead.get(5, TimeUnit.SECONDS).blobId());
      assertEquals(3L, thirdRead.get(5, TimeUnit.SECONDS).blobId());
      assertEquals(3, gets.get());
    }
  }

  @Test
  void knownInsufficientBudgetsRejectBeforeAnyGet() {
    respond.countDown();
    long chars = ProviderInlineBlobReader.estimatedDataUriChars(MEDIA_TYPE, png.length);
    assertThrows(
        IllegalArgumentException.class,
        () -> project(materializer(chars - 1), ImageInputTier.ORIGINAL));
    assertThrows(
        IllegalArgumentException.class, () -> project(materializer(1), ImageInputTier.P720));
    assertEquals(0, gets.get());
  }

  @Test
  void coldUnscaledImageUsesOneGetAndWarmCacheStillRequiresAValidGrant() {
    respond.countDown();
    var materializer = materializer(100_000);
    String expected = dataUri(png);
    assertEquals(expected, image(materializer, ImageInputTier.P720).source());
    assertEquals(1, gets.get(), "cold unscaled image must reuse its source bytes");
    assertEquals(expected, image(materializer, ImageInputTier.P720).source());
    when(grants.resolve(TOKEN)).thenReturn(Optional.empty());
    var revoked = project(materializer, ImageInputTier.P720);
    assertEquals(1, revoked.size(), "a revoked grant must not expose the cached image");
    assertInstanceOf(ProviderTextBlock.class, revoked.getFirst());
    assertEquals(1, gets.get(), "warm attempt and revoked grant must not fetch the object");
  }

  @Test
  void busyAdmissionSkipsColdPreparationAndAdmittedRetryUsesCache() {
    respond.countDown();
    putObject(SOURCE, TestImages.png(2000, 1000));
    stageCandidate();
    when(repository.insertImageModelView(any())).thenReturn(true);
    var materializer = materializer(100_000);
    var capacity = new ConcurrencyAdmission(1);
    var delay = Duration.ofSeconds(1);
    var gateway =
        new PlatformModelGateway(
            (identity, type, request) -> {
              return new ProviderResolutionService.ResolvedExecution(
                  () ->
                      new ProviderRequest(
                          request.model(),
                          request.variant(),
                          request.outputTokens(),
                          request.systemInstruction(),
                          materializer.materialize(
                              request.messages(), IMAGES, type.mediaCapabilities()),
                          request.tools(),
                          request.cacheControl()),
                  new ModelCallTimeoutPolicy(Duration.ofSeconds(30), Duration.ofSeconds(5)),
                  policy -> fail("capacity rejection must never open a model provider"));
            },
            () -> delay,
            capacity);
    var request =
        new ProviderRequest(
            new ModelDescriptor(91L, 92L, "test-model", IMAGES, false, true, false, false),
            new ModelVariant("default", null, PromptCacheRetention.NONE, null),
            1024,
            "system",
            imageMessages(ImageInputTier.P720),
            List.of(),
            ProviderCacheControl.none());
    var identity =
        new TurnIdentity(
            41L, 21L, 40L, new TurnIdentity.AgentRef(43L, 21L, "builtin"), null, List.of(), 0L);
    var execution = new ModelGateway.Execution(42L, 1, ProviderType.OPENAI, request, identity);

    try (var held = capacity.tryAcquire().orElseThrow()) {
      var busy = assertInstanceOf(ModelGateway.Busy.class, gateway.admit(execution));
      assertEquals(delay, busy.retryAfter());
      assertEquals(0, gets.get());
      verifyNoInteractions(uploads, repository);
    }
    assertInstanceOf(ModelGateway.Admitted.class, gateway.admit(execution)).close();
    assertEquals(0, gets.get());
    verifyNoInteractions(uploads, repository);
    when(repository.getImageModelView(SOURCE, ImageInputTier.P720))
        .thenReturn(
            null,
            new StorageBlobRepository.ImageModelView(
                SOURCE, ImageInputTier.P720, CANDIDATE, 2000, 1000, 1280, 640));
    for (int attempt = 0; attempt < 2; attempt++) {
      try (var admitted = assertInstanceOf(ModelGateway.Admitted.class, gateway.admit(execution))) {
        admitted.prepare();
        assertEquals(1, gets.get(), "warm preparation must not repeat the cold GET");
      }
    }
  }

  @Test
  void coldScaledImageChecksActualSizeBeforeStageAndDoesNotGetTheResultAgain() {
    respond.countDown();
    byte[] original = TestImages.png(2000, 1000);
    putObject(SOURCE, original);
    byte[] expected =
        ProviderImageScaler.scale(
                MEDIA_TYPE,
                original,
                ImageInputTier.P720,
                ProviderResourceMaterializer.maxInlineBlobBytes())
            .bytes();
    String uri = dataUri(expected);
    assertTrue(uri.length() < dataUri(original).length());
    assertThrows(
        IllegalArgumentException.class,
        () -> project(materializer(uri.length() - 1), ImageInputTier.P720));
    assertEquals(
        1, gets.get(), "cold scaling must inspect the source before checking the exact output");
    verifyNoInteractions(uploads);

    stageCandidate();
    when(repository.insertImageModelView(any())).thenReturn(true);
    assertEquals(uri, image(materializer(uri.length()), ImageInputTier.P720).source());
    assertEquals(2, gets.get(), "the two attempts must each only fetch the source");
  }

  @Test
  void concurrentWinningViewUsesItsOwnBytesInsteadOfTheStagedCandidate() {
    respond.countDown();
    putObject(SOURCE, TestImages.png(2000, 1000));
    Long winner = 21L;
    byte[] winningBytes = TestImages.png(640, 320);
    putObject(winner, winningBytes);
    stageCandidate();
    when(repository.getImageModelView(SOURCE, ImageInputTier.P720))
        .thenReturn(
            null,
            new StorageBlobRepository.ImageModelView(
                SOURCE, ImageInputTier.P720, winner, 2000, 1000, 640, 320));
    assertEquals(dataUri(winningBytes), image(materializer(100_000), ImageInputTier.P720).source());
    assertEquals(
        2, gets.get(), "read the source and the durable winner, never the losing candidate");
  }

  private void stageCandidate() {
    when(uploads.stage(anyString(), eq(MEDIA_TYPE), any(InputStream.class), anyLong()))
        .thenAnswer(
            invocation -> {
              InputStream input = invocation.getArgument(2);
              byte[] bytes = input.readAllBytes();
              putObject(CANDIDATE, bytes);
              return new StorageUploadService.StagedUpload(
                  UPLOAD,
                  CANDIDATE,
                  invocation.getArgument(0),
                  MEDIA_TYPE,
                  bytes.length,
                  "0".repeat(64));
            });
    when(uploads.lockReady(UPLOAD))
        .thenReturn(new StorageUploadService.ReadyUpload(CANDIDATE, "view.png"));
  }

  private ProviderResourceMaterializer materializer(long budget) {
    return new ProviderResourceMaterializer(
        blobs,
        content,
        () -> ImageInputTier.P720,
        views,
        ProviderInlineBlobReader.Limits.DEFAULT,
        Ticker.systemTicker(),
        budget,
        grants);
  }

  private static List<ProviderContentBlock> project(
      ProviderResourceMaterializer materializer, ImageInputTier tier) {
    return materializer
        .materialize(imageMessages(tier), IMAGES, new ProviderMediaCapabilities(IMAGES, Set.of()))
        .getFirst()
        .contents();
  }

  private static List<ProviderMessage> imageMessages(ImageInputTier tier) {
    var resource =
        new ProviderResourceBlock(TOKEN, "photo.png", null, null, "", tier, null, null, null, null);
    return List.of(new ProviderMessage(ProviderMessageRole.USER, List.of(resource)));
  }

  private static ProviderImageBlock image(
      ProviderResourceMaterializer materializer, ImageInputTier tier) {
    return assertInstanceOf(ProviderImageBlock.class, project(materializer, tier).getLast());
  }

  private static String dataUri(byte[] bytes) {
    return "data:image/png;base64," + Base64.getEncoder().encodeToString(bytes);
  }

  private void putObject(Long id, byte[] bytes) {
    objects.put(blobPath(id), bytes);
  }

  private static String blobPath(Long id) {
    return "/" + BUCKET + "/" + StorageObjectKeys.blobOriginal(id);
  }

  private StorageBlob blob(Long id) {
    byte[] bytes = objects.get(blobPath(id));
    if (bytes == null) {
      return null;
    }
    StorageBlob blob = new StorageBlob();
    blob.setId(id);
    blob.setMediaType(MEDIA_TYPE);
    blob.setSizeBytes(bytes.length);
    blob.setRefCount(1L);
    return blob;
  }
}
