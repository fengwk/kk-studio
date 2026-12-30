package fun.fengwk.kkstudio.platform.harness.model;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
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

import fun.fengwk.kkstudio.harness.model.ImageInputTier;
import fun.fengwk.kkstudio.platform.storage.persistence.StorageBlobRepository;
import fun.fengwk.kkstudio.platform.storage.s3.S3StorageProperties;
import fun.fengwk.kkstudio.platform.storage.s3.S3StorageService;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobContentService;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlob;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.Arrays;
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
  private final byte[] png = TestImages.png(32, 20);
  private final AtomicInteger gets = new AtomicInteger();
  private final CountDownLatch firstTwoGets = new CountDownLatch(2);
  private final CountDownLatch respond = new CountDownLatch(1);
  private HttpServer server;
  private ExecutorService handlers;
  private S3Client client;
  private StorageBlobContentService content;
  private ProviderImageModelViewService views;

  @BeforeEach
  void setUp() throws IOException {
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
            exchange.getResponseHeaders().set("Content-Type", MEDIA_TYPE);
            exchange.sendResponseHeaders(200, png.length);
            exchange.getResponseBody().write(png);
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
    properties.setBucket("blob-tests");
    var transactions = mock(PlatformTransactionManager.class);
    when(transactions.getTransaction(any()))
        .thenAnswer(invocation -> new SimpleTransactionStatus());
    var blobs = mock(StorageBlobManager.class);
    when(blobs.retain(any())).thenAnswer(invocation -> blob(invocation.getArgument(0)));
    when(blobs.release(any())).thenReturn(true);
    content =
        new StorageBlobContentService(
            blobs, new S3StorageService(properties, client), transactions);
    views =
        new ProviderImageModelViewService(
            content,
            blobs,
            mock(StorageBlobRepository.class),
            mock(StorageUploadService.class),
            transactions);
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

  private StorageBlob blob(Long id) {
    StorageBlob blob = new StorageBlob();
    blob.setId(id);
    blob.setMediaType(MEDIA_TYPE);
    blob.setSizeBytes(png.length);
    return blob;
  }
}
