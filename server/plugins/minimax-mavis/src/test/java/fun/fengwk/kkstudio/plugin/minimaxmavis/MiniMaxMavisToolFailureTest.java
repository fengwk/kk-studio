package fun.fengwk.kkstudio.plugin.minimaxmavis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.common.resource.ResourceRef;
import fun.fengwk.kkstudio.common.result.JsonResultContent;
import fun.fengwk.kkstudio.common.result.ResourceResultContent;
import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialAccess;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialKind;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialSnapshot;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialUnavailableException;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialUnavailableReason;
import fun.fengwk.kkstudio.platform.plugin.PluginResourceGateway;
import fun.fengwk.kkstudio.platform.plugin.PluginResourceUnavailableException;
import fun.fengwk.kkstudio.platform.plugin.PluginTool;
import fun.fengwk.kkstudio.platform.plugin.resource.PluginMediaFamily;
import fun.fengwk.kkstudio.platform.plugin.support.PluginHttpClient;

import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** MiniMax Mavis tool failure semantics and security boundaries. */
class MiniMaxMavisToolFailureTest {

  private static final String SECRET = "super-secret-mavis-token-xyz-98765";
  private static final String CLIENT_UUID = "11111111-2222-3333-4444-555555555555";
  private static final String BLOB_UUID = CLIENT_UUID;
  private static final Long SESSION_ID = 701L;
  private static final ObjectMapper JSON = JsonMapper.builder().build();
  private static final String CATALOG =
      "{\"tools\":["
          + "{\"endpoint\":\"web_search\"},{\"endpoint\":\"image_reverse_search\"},"
          + "{\"endpoint\":\"images_search_and_download\"},{\"endpoint\":\"images_understand\"},"
          + "{\"endpoint\":\"synthesize_speech\"},{\"endpoint\":\"batch_text_to_audio\"},"
          + "{\"endpoint\":\"image_synthesize\"},{\"endpoint\":\"batch_text_to_music\"},"
          + "{\"endpoint\":\"query_video_generation\"}]}";

  private final Semaphore permits = new Semaphore(8);
  private FakeTransport transport;
  private FakeGateway gateway;

  @BeforeEach
  void setUp() {
    transport = new FakeTransport();
    gateway = new FakeGateway();
  }

  @ParameterizedTest
  @EnumSource(PluginCredentialUnavailableReason.class)
  void unavailableCredentialReasonsFailWithoutTransport(PluginCredentialUnavailableReason reason)
      throws InterruptedException {
    PluginTool tool = webSearchTool(new FailingCredentialAccess(reason), gateway, permits);

    PluginTool.Result result = execute(tool, "credential-failure", "{\"query\":\"test\"}", null);

    assertTrue(result.error());
    assertTrue(resultText(result).startsWith("MAVIS_CREDENTIAL_" + reason.name()));
    assertTrue(transport.requests().isEmpty());
  }

  @Test
  void missingCapabilityInCatalogDoesNotSendInvocation() throws InterruptedException {
    transport.setCatalogResponse("{\"tools\":[{\"endpoint\":\"synthesize_speech\"}]}");

    PluginTool.Result result =
        execute(
            webSearchTool(validCredentialAccess(), gateway, permits),
            "missing-capability",
            "{\"query\":\"test\"}",
            null);

    assertTrue(result.error());
    assertTrue(resultText(result).startsWith("MAVIS_CAPABILITY_UNAVAILABLE"));
    assertEquals(1, transport.requests().size());
    assertTrue(transport.requests().get(0).url().endsWith("/mavis/api/v1/mcp/tools"));
  }

  @Test
  void sessionResourceWithGatewayIsResolvedAndSessionIdIsPassed() throws InterruptedException {
    PluginTool tool =
        tool(MavisCapability.REVERSE_IMAGE, validCredentialAccess(), gateway, permits);

    PluginTool.Result result = execute(tool, "resource-resolved", resourceArguments(), SESSION_ID);

    assertFalse(result.error());
    assertEquals(List.of(SESSION_ID), gateway.resolvedSessionIds());
    assertEquals(List.of("resource://files/" + BLOB_UUID), gateway.resolvedUris());
    MavisHttpRequest invocation = invocationRequest();
    assertTrue(invocation.body().contains("https://resolved.files.local/" + BLOB_UUID));
    assertFalse(invocation.body().contains("resource://files/"));
  }

  @Test
  void missingSessionIdFailsWithoutGatewayOrTransport() throws InterruptedException {
    PluginTool tool =
        tool(MavisCapability.REVERSE_IMAGE, validCredentialAccess(), gateway, permits);

    PluginTool.Result result = execute(tool, "resource-no-session", resourceArguments(), null);

    assertTrue(result.error());
    assertTrue(resultText(result).startsWith("MAVIS_RESOURCE_UNAVAILABLE"));
    assertTrue(
        resultText(result).contains("session resource access requires an invocation session id"));
    assertEquals(0, gateway.resolveCallCount());
    assertTrue(transport.requests().isEmpty());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "resource://files/11111111-2222-3333-4444-55555555555A",
        "resource://files/11111111-2222-3333-4444-555555555555/extra",
        "resource://files/11111111-2222-3333-4444-555555555555.",
        "resource://files/11111111-2222-3333-4444-555555555555?q=1",
        "resource://other/11111111-2222-3333-4444-555555555555"
      })
  void malformedSessionResourceIsRejectedBeforeTransport(String uri) throws InterruptedException {
    PluginTool tool =
        tool(MavisCapability.REVERSE_IMAGE, validCredentialAccess(), gateway, permits);

    PluginTool.Result result =
        execute(tool, "malformed-resource", "{\"image_url\":\"" + uri + "\"}", SESSION_ID);

    assertTrue(result.error());
    assertTrue(resultText(result).startsWith("MAVIS_RESOURCE_UNAVAILABLE"));
    assertTrue(resultText(result).contains("unsupported session resource reference"));
    assertEquals(0, gateway.resolveCallCount());
    assertTrue(transport.requests().isEmpty());
  }

  @Test
  void unusableResolvedDownloadUriFailsBeforeInvocation() throws InterruptedException {
    PluginTool tool =
        tool(
            MavisCapability.REVERSE_IMAGE,
            validCredentialAccess(),
            new HttpDownloadGateway(),
            permits);

    PluginTool.Result result = execute(tool, "bad-download", resourceArguments(), SESSION_ID);

    assertTrue(result.error());
    assertTrue(resultText(result).startsWith("MAVIS_RESOURCE_UNAVAILABLE"));
    assertTrue(transport.requests().isEmpty());
  }

  @Test
  void transportFailureIsRedactedAndDoesNotInvalidateCredential() throws InterruptedException {
    transport.setInvokeFailure(new MavisTransportException("connect timeout; " + SECRET));
    RejectionTrackingCredentialAccess credentials =
        new RejectionTrackingCredentialAccess(snapshot());

    PluginTool.Result result = executeWebSearch(credentials);

    assertTrue(result.error());
    assertTrue(resultText(result).startsWith("MAVIS_CALL_FAILED"));
    assertFalse(resultText(result).contains(SECRET));
    assertTrue(credentials.rejected().isEmpty());
  }

  @Test
  void authenticatedRejectionInvalidatesExactlyTheUsedSnapshot() throws InterruptedException {
    transport.setInvokeResponse(new MavisHttpResponse(401, "{}"));
    PluginCredentialSnapshot snapshot = snapshot();
    RejectionTrackingCredentialAccess credentials = new RejectionTrackingCredentialAccess(snapshot);

    PluginTool.Result result = executeWebSearch(credentials);

    assertTrue(result.error());
    assertTrue(resultText(result).startsWith("MAVIS_CALL_FAILED"));
    assertFalse(resultText(result).contains(SECRET));
    assertEquals(List.of(snapshot), credentials.rejected());
  }

  @Test
  void forbiddenInvalidatesUsedCredentialEvenWithoutAuthBusinessCode() throws InterruptedException {
    transport.setInvokeResponse(
        new MavisHttpResponse(
            403, "{\"base_resp\":{\"status_code\":1006,\"status_msg\":\"denied\"}}"));
    PluginCredentialSnapshot snapshot = snapshot();
    RejectionTrackingCredentialAccess credentials = new RejectionTrackingCredentialAccess(snapshot);

    assertTrue(executeWebSearch(credentials).error());
    assertEquals(List.of(snapshot), credentials.rejected());
  }

  @Test
  void directoryCredentialIsNotPermitForPostAfterRevocation() throws InterruptedException {
    SequencedCredentialAccess credentials =
        new SequencedCredentialAccess(
            snapshot(),
            new PluginCredentialUnavailableException(
                PluginCredentialUnavailableReason.REAUTH_REQUIRED, "revoked"));

    PluginTool.Result result = executeWebSearch(credentials);

    assertTrue(result.error());
    assertTrue(resultText(result).startsWith("MAVIS_CREDENTIAL_REAUTH_REQUIRED"));
    assertEquals(2, credentials.resolveCount());
    assertEquals(1, transport.requests().size());
    assertEquals("GET", transport.requests().get(0).method());
  }

  @Test
  void postUsesFreshCredentialSnapshotAfterRefresh() throws InterruptedException {
    PluginCredentialSnapshot catalog = snapshot("token-catalog-generation", 7L);
    PluginCredentialSnapshot refreshed = snapshot("token-post-refresh", 8L);
    SequencedCredentialAccess credentials = new SequencedCredentialAccess(catalog, refreshed);

    PluginTool.Result result = executeWebSearch(credentials);

    assertFalse(result.error());
    assertEquals(
        "Bearer token-catalog-generation",
        transport.requests().get(0).headers().get("Authorization"));
    MavisHttpRequest post = invocationRequest();
    assertEquals("Bearer token-post-refresh", post.headers().get("Authorization"));
    assertEquals(8L, credentials.resolved().get(1).version());
  }

  @Test
  void postRejectionInvalidatesOnlyPostSnapshot() throws InterruptedException {
    PluginCredentialSnapshot catalog = snapshot("token-catalog-only", 7L);
    PluginCredentialSnapshot post = snapshot("token-post-only", 8L);
    transport.setInvokeResponse(new MavisHttpResponse(401, "{}"));
    SequencedCredentialAccess credentials = new SequencedCredentialAccess(catalog, post);

    PluginTool.Result result = executeWebSearch(credentials);

    assertTrue(result.error());
    assertTrue(resultText(result).startsWith("MAVIS_CALL_FAILED"));
    assertEquals(List.of(post), credentials.rejected());
  }

  @Test
  void catalogRejectionInvalidatesCatalogSnapshotWithoutPost() throws InterruptedException {
    PluginCredentialSnapshot catalog = snapshot("token-catalog-rejected", 7L);
    transport.setCatalogResponse(401, "{}");
    SequencedCredentialAccess credentials =
        new SequencedCredentialAccess(catalog, snapshot("token-post-unused", 8L));

    PluginTool.Result result = executeWebSearch(credentials);

    assertTrue(result.error());
    assertTrue(resultText(result).startsWith("MAVIS_CALL_FAILED"));
    assertEquals(1, transport.requests().size());
    assertEquals(List.of(catalog), credentials.rejected());
  }

  @Test
  void cachedCatalogStillRequiresCurrentAuthorization() throws InterruptedException {
    PluginCredentialSnapshot snapshot = snapshot();
    SequencedCredentialAccess credentials =
        new SequencedCredentialAccess(
            snapshot,
            snapshot,
            snapshot,
            new PluginCredentialUnavailableException(
                PluginCredentialUnavailableReason.EXPIRED, "expired"));
    PluginTool tool = webSearchTool(credentials, gateway, permits);

    assertFalse(execute(tool, "warm-cache", "{\"query\":\"test\"}", null).error());
    assertEquals(2, transport.requests().size());
    PluginTool.Result second = execute(tool, "cached-call", "{\"query\":\"test\"}", null);

    assertTrue(second.error());
    assertTrue(resultText(second).startsWith("MAVIS_CREDENTIAL_EXPIRED"));
    assertEquals(2, transport.requests().size());
  }

  @Test
  void catalogCredentialResolutionOccursAfterAcquiringCacheLock() throws Exception {
    ToggleableCredentialAccess credentials = new ToggleableCredentialAccess(snapshot());
    MavisClient client = new MavisClient(transport);
    MiniMaxMavisCapabilityCache cache = new MiniMaxMavisCapabilityCache(client);
    PluginTool tool =
        new MiniMaxMavisTool(
            MavisCapability.WEB_SEARCH,
            MavisToolDefinitions.load(MavisCapability.WEB_SEARCH),
            credentials,
            client,
            cache,
            new MiniMaxMavisResourceAccess(gateway),
            permits);
    AtomicReference<PluginTool.Result> result = new AtomicReference<>();
    Thread caller;

    cache.lock.lock();
    try {
      caller =
          Thread.ofVirtual()
              .start(
                  () -> {
                    try {
                      result.set(
                          tool.execute(
                              new PluginTool.Request("cache-lock", "{\"query\":\"test\"}", null)));
                    } catch (InterruptedException interrupted) {
                      Thread.currentThread().interrupt();
                    }
                  });
      awaitBlocked(cache, caller);
      credentials.revoke();
    } finally {
      cache.lock.unlock();
    }
    caller.join(10_000);

    assertTrue(result.get().error());
    assertTrue(resultText(result.get()).startsWith("MAVIS_CREDENTIAL_REAUTH_REQUIRED"));
    assertTrue(transport.requests().isEmpty());
  }

  @Test
  void cancelsWhileWaitingForCatalogBeforeResolvingCredentials() throws Exception {
    SequencedCredentialAccess credentials = new SequencedCredentialAccess(snapshot(), snapshot());
    MavisClient client = new MavisClient(transport);
    MiniMaxMavisCapabilityCache cache = new MiniMaxMavisCapabilityCache(client);
    Semaphore singlePermit = new Semaphore(1);
    PluginTool tool =
        new MiniMaxMavisTool(
            MavisCapability.WEB_SEARCH,
            MavisToolDefinitions.load(MavisCapability.WEB_SEARCH),
            credentials,
            client,
            cache,
            new MiniMaxMavisResourceAccess(gateway),
            singlePermit);
    var call = new FutureTask<>(() -> execute(tool, "cancel-cache", "{\"query\":\"test\"}", null));

    cache.lock.lock();
    try {
      Thread caller = Thread.ofVirtual().start(call);
      awaitBlocked(cache, caller);
      caller.interrupt();
      // 缓存锁仍被占用，取消不能取决于持锁线程何时完成 I/O。
      var canceled = assertThrows(ExecutionException.class, () -> call.get(5, TimeUnit.SECONDS));
      assertInstanceOf(InterruptedException.class, canceled.getCause());
      assertEquals(0, credentials.resolveCount());
      assertTrue(transport.requests().isEmpty());
      assertEquals(1, singlePermit.availablePermits());
    } finally {
      cache.lock.unlock();
    }
  }

  @Test
  void exhaustedPermitsFailBeforeAnySideEffect() throws InterruptedException {
    PluginTool tool =
        tool(MavisCapability.GENERATE_IMAGE, validCredentialAccess(), gateway, new Semaphore(0));

    PluginTool.Result result =
        execute(tool, "no-permit", "{\"requests\":[{\"prompt\":\"cat\"}]}", null);

    assertTrue(result.error());
    assertTrue(resultText(result).startsWith("MAVIS_CALL_FAILED"));
    assertTrue(transport.requests().isEmpty());
    assertEquals(0, gateway.resolveCallCount());
  }

  @Test
  void saturatedCapacityResolvesSessionInputBeforeDecliningWithoutTransport()
      throws InterruptedException {
    var credentials = new SequencedCredentialAccess(snapshot());
    PluginTool tool = tool(MavisCapability.REVERSE_IMAGE, credentials, gateway, new Semaphore(0));

    PluginTool.Result result = execute(tool, "busy-resource", resourceArguments(), SESSION_ID);

    assertTrue(result.error());
    assertTrue(resultText(result).startsWith("MAVIS_CALL_FAILED"));
    assertTrue(resultText(result).contains("could not be scheduled"));
    assertEquals(List.of(SESSION_ID), gateway.resolvedSessionIds());
    assertEquals(1, gateway.resolveCallCount());
    assertEquals(0, credentials.resolveCount());
    assertTrue(transport.requests().isEmpty());
  }

  @Test
  void oversizedJsonResponseFailsWithoutTruncation() throws InterruptedException {
    transport.setInvokeResponse(
        new MavisHttpResponse(
            200,
            "{\"base_resp\":{\"status_code\":0},\"blob\":\"" + "x".repeat(600 * 1024) + "\"}"));

    PluginTool.Result result = executeWebSearch(validCredentialAccess());

    assertTrue(result.error());
    assertTrue(resultText(result).startsWith("MAVIS_RESPONSE_TOO_LARGE"));
  }

  @Test
  void rejectionBookkeepingFailureDoesNotMaskAuthenticationResult() throws InterruptedException {
    transport.setInvokeResponse(new MavisHttpResponse(401, "{}"));
    PluginTool tool =
        webSearchTool(new ThrowingRejectCredentialAccess(snapshot()), gateway, permits);

    PluginTool.Result result = execute(tool, "reject-bookkeeping", "{\"query\":\"test\"}", null);

    assertTrue(result.error());
    assertTrue(resultText(result).startsWith("MAVIS_CALL_FAILED"));
    assertFalse(resultText(result).contains(SECRET));
  }

  @Test
  void stagingFailuresUseStableResourceAndCallErrorCodes() throws InterruptedException {
    transport.setInvokeResponse(
        new MavisHttpResponse(
            200,
            "{\"base_resp\":{\"status_code\":0},\"success_items\":[{\"output_url\":"
                + "\"https://cdn.example.com/a.png\"}]}"));
    PluginTool resourceFailure =
        tool(
            MavisCapability.GENERATE_IMAGE,
            validCredentialAccess(),
            new FailingStageGateway(new PluginResourceUnavailableException("staging rejected")),
            permits);
    PluginTool.Result result =
        execute(resourceFailure, "stage-resource", "{\"requests\":[{\"prompt\":\"x\"}]}", null);
    assertTrue(result.error());
    assertTrue(resultText(result).startsWith("MAVIS_RESOURCE_UNAVAILABLE"));

    PluginTool runtimeFailure =
        tool(
            MavisCapability.GENERATE_IMAGE,
            validCredentialAccess(),
            new FailingStageGateway(new IllegalStateException("boom")),
            permits);
    result = execute(runtimeFailure, "stage-runtime", "{\"requests\":[{\"prompt\":\"x\"}]}", null);
    assertTrue(result.error());
    assertTrue(resultText(result).startsWith("MAVIS_CALL_FAILED"));
  }

  @Test
  void mediaOutputStagesEveryItemWithFreshCredentialChecks() throws InterruptedException {
    SequencedCredentialAccess credentials =
        new SequencedCredentialAccess(
            snapshot(), snapshot(), snapshot(), snapshot(), snapshot(), snapshot());
    transport.setInvokeResponse(
        new MavisHttpResponse(
            200,
            "{\"base_resp\":{\"status_code\":0},\"success_items\":["
                + "{\"output_url\":\"https://cdn.example.com/a.png\"},"
                + "{\"output_url\":\"https://cdn.example.com/b.png\"}]}"));
    PluginTool tool = tool(MavisCapability.GENERATE_IMAGE, credentials, gateway, permits);

    PluginTool.Result result =
        execute(tool, "media", "{\"requests\":[{\"prompt\":\"cat\"}]}", null);

    assertFalse(result.error());
    assertEquals(2, result.contents().size());
    assertEquals(2, gateway.stagedBeforeRequests().size());
    assertEquals(6, credentials.resolveCount());
  }

  @Test
  void stagingStopsWhenCredentialIsRevokedForAnItem() throws InterruptedException {
    PluginCredentialSnapshot valid = snapshot();
    SequencedCredentialAccess credentials =
        new SequencedCredentialAccess(
            valid,
            valid,
            valid,
            valid,
            valid,
            new PluginCredentialUnavailableException(
                PluginCredentialUnavailableReason.REAUTH_REQUIRED, "revoked"));
    transport.setInvokeResponse(
        new MavisHttpResponse(
            200,
            "{\"base_resp\":{\"status_code\":0},\"success_items\":["
                + "{\"output_url\":\"https://cdn.example.com/1.png\"},"
                + "{\"output_url\":\"https://cdn.example.com/2.png\"},"
                + "{\"output_url\":\"https://cdn.example.com/3.png\"}]}"));
    PluginTool tool = tool(MavisCapability.GENERATE_IMAGE, credentials, gateway, permits);

    PluginTool.Result result =
        execute(tool, "media-revoke", "{\"requests\":[{\"prompt\":\"x\"}]}", null);

    assertTrue(result.error());
    assertTrue(resultText(result).startsWith("MAVIS_CREDENTIAL_REAUTH_REQUIRED"));
    assertEquals(2, gateway.stagedRemoteUris().size());
    assertEquals(6, credentials.resolveCount());
  }

  @Test
  void mediaOutputWithoutMediaFallsBackToJsonWithoutStaging() throws InterruptedException {
    transport.setInvokeResponse(
        new MavisHttpResponse(
            200,
            "{\"base_resp\":{\"status_code\":0},\"success_items\":[],"
                + "\"failed_items\":[{\"index\":0,\"error\":\"blocked\"}]}"));
    PluginTool tool =
        tool(MavisCapability.GENERATE_IMAGE, validCredentialAccess(), gateway, permits);

    PluginTool.Result result =
        execute(tool, "no-media", "{\"requests\":[{\"prompt\":\"x\"}]}", null);

    assertFalse(result.error());
    assertInstanceOf(JsonResultContent.class, result.contents().get(0));
    assertTrue(gateway.stagedBeforeRequests().isEmpty());
  }

  @Test
  void malformedHttpsMediaCandidateFailsWithProtocolError() throws InterruptedException {
    transport.setInvokeResponse(
        new MavisHttpResponse(
            200,
            "{\"base_resp\":{\"status_code\":0},\"success_items\":["
                + "{\"output_url\":\"https://cdn.example.com/ok.png\"},"
                + "{\"output_url\":\"https://exa mple.com/bad.png\"}]}"));
    PluginTool tool =
        tool(MavisCapability.GENERATE_IMAGE, validCredentialAccess(), gateway, permits);

    PluginTool.Result result =
        execute(tool, "bad-media-url", "{\"requests\":[{\"prompt\":\"x\"}]}", null);

    assertTrue(result.error());
    assertTrue(resultText(result).startsWith("MAVIS_CALL_FAILED"));
    assertTrue(resultText(result).contains("output_url"));
    assertTrue(gateway.stagedBeforeRequests().isEmpty());
  }

  @Test
  void imageSearchAndReverseImageReturnGatewayJsonWithoutStaging() throws Exception {
    String searchPayload =
        "{\"base_resp\":{\"status_code\":0},\"results\":[{\"query\":\"cat\","
            + "\"images\":[{\"image_url\":\"https://img.example.com/cat.png\","
            + "\"page_url\":\"https://site.example.com/cat\",\"title\":\"Cat\","
            + "\"source\":\"example\"}]}]}";
    transport.setInvokeResponse(new MavisHttpResponse(200, searchPayload));
    PluginTool searchTool =
        tool(MavisCapability.IMAGE_SEARCH, validCredentialAccess(), gateway, permits);

    PluginTool.Result searchResult =
        execute(
            searchTool,
            "image-search",
            "{\"queries\":[{\"query\":\"cat\",\"prompt\":\"cute\",\"task_name\":\"cats\"}]}",
            null);

    assertFalse(searchResult.error());
    assertEquals(1, searchResult.contents().size());
    JsonResultContent searchContent =
        assertInstanceOf(JsonResultContent.class, searchResult.contents().get(0));
    assertEquals(JSON.readTree(searchPayload), JSON.readTree(searchContent.json()));
    assertTrue(gateway.stagedBeforeRequests().isEmpty());

    String reversePayload =
        "{\"base_resp\":{\"status_code\":0},\"results\":[{\"image_url\":"
            + "\"https://img.example.com/cat.png\",\"page_url\":\"https://site.example.com/cat\","
            + "\"title\":\"Cat\",\"source\":\"example\"}]}";
    transport.setInvokeResponse(new MavisHttpResponse(200, reversePayload));
    PluginTool reverseTool =
        tool(MavisCapability.REVERSE_IMAGE, validCredentialAccess(), gateway, permits);

    PluginTool.Result reverseResult =
        execute(
            reverseTool,
            "reverse-image",
            "{\"image_url\":\"https://img.example.com/cat.png\"}",
            null);

    assertFalse(reverseResult.error());
    assertEquals(1, reverseResult.contents().size());
    JsonResultContent reverseContent =
        assertInstanceOf(JsonResultContent.class, reverseResult.contents().get(0));
    assertEquals(JSON.readTree(reversePayload), JSON.readTree(reverseContent.json()));
    assertTrue(gateway.stagedBeforeRequests().isEmpty());
    assertTrue(gateway.stagedRemoteUris().isEmpty());
  }

  @Test
  void ttsBatchStagesTenSuccessItemsInOrder() throws Exception {
    StringBuilder arguments = new StringBuilder("{\"requests\":[");
    StringBuilder successItems = new StringBuilder("[");
    List<String> expectedUris = new ArrayList<>();
    for (int i = 0; i < 10; i++) {
      arguments.append(i == 0 ? "" : ",").append("{\"text\":\"line ").append(i).append("\"}");
      String uri = "https://cdn.example.com/" + i + ".mp3";
      expectedUris.add(uri);
      successItems.append(i == 0 ? "" : ",").append("{\"output_url\":\"").append(uri).append("\"}");
    }
    arguments.append("]}");
    successItems.append("]");
    transport.setInvokeResponse(
        new MavisHttpResponse(
            200, "{\"base_resp\":{\"status_code\":0},\"success_items\":" + successItems + "}"));
    PluginTool tool = tool(MavisCapability.TTS_BATCH, validCredentialAccess(), gateway, permits);

    PluginTool.Result result = execute(tool, "tts-batch-ten", arguments.toString(), null);

    assertFalse(result.error());
    assertEquals(10, result.contents().size());
    for (int i = 0; i < result.contents().size(); i++) {
      assertInstanceOf(ResourceResultContent.class, result.contents().get(i));
    }
    assertEquals(expectedUris, gateway.stagedRemoteUris());
    assertEquals(
        List.of(PluginMediaFamily.AUDIO), gateway.stagedFamilies().stream().distinct().toList());
  }

  @Test
  void batchPartialFailureReturnsResourcesAndFailedItems() throws Exception {
    String failedJson = "{\"failed_items\":[{\"index\":2,\"error\":\"content blocked\"}]}";
    transport.setInvokeResponse(
        new MavisHttpResponse(
            200,
            "{\"base_resp\":{\"status_code\":0},\"success_items\":["
                + "{\"output_url\":\"https://cdn.example.com/ok-1.png\"},"
                + "{\"output_url\":\"https://cdn.example.com/ok-2.png\"}],"
                + "\"failed_items\":[{\"index\":2,\"error\":\"content blocked\"}]}"));
    PluginTool tool =
        tool(MavisCapability.GENERATE_IMAGE, validCredentialAccess(), gateway, permits);

    PluginTool.Result result =
        execute(
            tool,
            "partial-failure",
            "{\"requests\":[{\"prompt\":\"a\"},{\"prompt\":\"b\"},{\"prompt\":\"c\"}]}",
            null);

    assertFalse(result.error());
    assertEquals(3, result.contents().size());
    assertInstanceOf(ResourceResultContent.class, result.contents().get(0));
    assertInstanceOf(ResourceResultContent.class, result.contents().get(1));
    JsonResultContent failedContent =
        assertInstanceOf(JsonResultContent.class, result.contents().get(2));
    assertEquals(JSON.readTree(failedJson), JSON.readTree(failedContent.json()));
    assertEquals(
        List.of("https://cdn.example.com/ok-1.png", "https://cdn.example.com/ok-2.png"),
        gateway.stagedRemoteUris());
  }

  @Test
  void oversizedPartialFailureStopsBeforeStaging() throws InterruptedException {
    transport.setInvokeResponse(
        new MavisHttpResponse(
            200,
            "{\"success_items\":[{\"output_url\":\"https://cdn.example.com/ok.png\"}],"
                + "\"failed_items\":[{\"index\":1,\"error\":\""
                + "错".repeat(180000)
                + "\"}]}"));
    PluginTool tool =
        tool(MavisCapability.GENERATE_IMAGE, validCredentialAccess(), gateway, permits);
    PluginTool.Result result =
        execute(
            tool,
            "oversized-partial",
            "{\"requests\":[{\"prompt\":\"a\"},{\"prompt\":\"b\"}]}",
            null);
    assertTrue(result.error());
    assertTrue(resultText(result).startsWith("MAVIS_RESPONSE_TOO_LARGE"));
    assertTrue(gateway.stagedRemoteUris().isEmpty());
  }

  @Test
  void batchWithOnlyFailedItemsReturnsGatewayJson() throws Exception {
    String payload =
        "{\"base_resp\":{\"status_code\":0},\"success_items\":[],"
            + "\"failed_items\":[{\"index\":0,\"error\":\"blocked\","
            + "\"output_url\":\"https://cdn.example.com/failed.png\"}]}";
    transport.setInvokeResponse(new MavisHttpResponse(200, payload));
    PluginTool tool =
        tool(MavisCapability.GENERATE_IMAGE, validCredentialAccess(), gateway, permits);

    PluginTool.Result result =
        execute(tool, "only-failed", "{\"requests\":[{\"prompt\":\"x\"}]}", null);

    assertFalse(result.error());
    assertEquals(1, result.contents().size());
    JsonResultContent content = assertInstanceOf(JsonResultContent.class, result.contents().get(0));
    assertEquals(JSON.readTree(payload), JSON.readTree(content.json()));
    assertTrue(gateway.stagedBeforeRequests().isEmpty());
  }

  @Test
  void nonHttpsMediaUrlFailsWithProtocolError() throws InterruptedException {
    transport.setInvokeResponse(
        new MavisHttpResponse(
            200,
            "{\"base_resp\":{\"status_code\":0},\"success_items\":["
                + "{\"output_url\":\"http://cdn.example.com/a.png\"}]}"));
    PluginTool tool =
        tool(MavisCapability.GENERATE_IMAGE, validCredentialAccess(), gateway, permits);

    PluginTool.Result result =
        execute(tool, "insecure-media", "{\"requests\":[{\"prompt\":\"x\"}]}", null);

    assertTrue(result.error());
    assertTrue(resultText(result).startsWith("MAVIS_CALL_FAILED"));
    assertTrue(resultText(result).contains("output_url"));
    assertTrue(gateway.stagedBeforeRequests().isEmpty());
  }

  @Test
  void missingMediaFieldFailsWithProtocolError() throws InterruptedException {
    transport.setInvokeResponse(new MavisHttpResponse(200, "{\"base_resp\":{\"status_code\":0}}"));
    PluginTool ttsTool = tool(MavisCapability.TTS, validCredentialAccess(), gateway, permits);
    PluginTool.Result ttsResult = execute(ttsTool, "missing-tts-url", "{\"text\":\"hello\"}", null);
    assertTrue(ttsResult.error());
    assertTrue(resultText(ttsResult).startsWith("MAVIS_CALL_FAILED"));
    assertTrue(resultText(ttsResult).contains("output_url"));

    transport.setInvokeResponse(
        new MavisHttpResponse(200, "{\"base_resp\":{\"status_code\":0},\"success_items\":[{}]}"));
    PluginTool imageTool =
        tool(MavisCapability.GENERATE_IMAGE, validCredentialAccess(), gateway, permits);
    PluginTool.Result imageResult =
        execute(imageTool, "missing-item-url", "{\"requests\":[{\"prompt\":\"x\"}]}", null);
    assertTrue(imageResult.error());
    assertTrue(resultText(imageResult).startsWith("MAVIS_CALL_FAILED"));
    assertTrue(resultText(imageResult).contains("output_url"));

    transport.setInvokeResponse(
        new MavisHttpResponse(200, "{\"base_resp\":{\"status_code\":0},\"status\":\"succeeded\"}"));
    PluginTool videoTool =
        tool(MavisCapability.QUERY_VIDEO, validCredentialAccess(), gateway, permits);
    PluginTool.Result videoResult =
        execute(
            videoTool,
            "missing-video-url",
            "{\"model\":\"MiniMax-H3\",\"task_id\":\"task-1\"}",
            null);
    assertTrue(videoResult.error());
    assertTrue(resultText(videoResult).startsWith("MAVIS_CALL_FAILED"));
    assertTrue(resultText(videoResult).contains("video_url"));
    assertTrue(gateway.stagedBeforeRequests().isEmpty());
  }

  @Test
  void mediaProtocolViolationsThrowMavisProtocolException() throws Exception {
    MiniMaxMavisResourceAccess access = new MiniMaxMavisResourceAccess(gateway);
    StringBuilder eleven = new StringBuilder("[");
    for (int i = 0; i < 11; i++) {
      eleven
          .append(i == 0 ? "" : ",")
          .append("{\"output_url\":\"https://cdn.example.com/")
          .append(i)
          .append(".png\"}");
    }
    eleven.append("]");
    List<String> payloads =
        List.of(
            "{\"success_items\":[{\"output_url\":\"http://cdn.example.com/a.png\"}]}",
            "{\"success_items\":[{}]}",
            "{\"success_items\":" + eleven + "}");
    for (String payload : payloads) {
      JsonNode response = JSON.readTree(payload);
      assertThrows(
          MavisProtocolException.class,
          () ->
              access.stageOutputs(
                  response, MavisCapability.GENERATE_IMAGE, "protocol-error", () -> {}));
    }
    JsonNode succeededWithoutUrl = JSON.readTree("{\"status\":\"succeeded\"}");
    assertThrows(
        MavisProtocolException.class,
        () ->
            access.stageOutputs(
                succeededWithoutUrl, MavisCapability.QUERY_VIDEO, "protocol-error", () -> {}));
    assertTrue(gateway.stagedBeforeRequests().isEmpty());
  }

  @Test
  void batchWithMoreThanTenSuccessItemsFailsWithProtocolError() throws InterruptedException {
    StringBuilder items = new StringBuilder("[");
    for (int i = 0; i < 11; i++) {
      items
          .append(i == 0 ? "" : ",")
          .append("{\"output_url\":\"https://cdn.example.com/")
          .append(i)
          .append(".png\"}");
    }
    items.append("]");
    transport.setInvokeResponse(
        new MavisHttpResponse(
            200, "{\"base_resp\":{\"status_code\":0},\"success_items\":" + items + "}"));
    PluginTool tool =
        tool(MavisCapability.GENERATE_IMAGE, validCredentialAccess(), gateway, permits);

    PluginTool.Result result =
        execute(tool, "too-many-results", "{\"requests\":[{\"prompt\":\"x\"}]}", null);

    assertTrue(result.error());
    assertTrue(resultText(result).startsWith("MAVIS_CALL_FAILED"));
    assertTrue(resultText(result).contains("success_items"));
    assertTrue(gateway.stagedBeforeRequests().isEmpty());
  }

  @Test
  void queryVideoRunningReturnsGatewayJsonWithoutStaging() throws Exception {
    String payload =
        "{\"base_resp\":{\"status_code\":0},\"status\":\"running\","
            + "\"cover_url\":\"https://cdn.example.com/cover.png\"}";
    transport.setInvokeResponse(new MavisHttpResponse(200, payload));
    PluginTool tool = tool(MavisCapability.QUERY_VIDEO, validCredentialAccess(), gateway, permits);

    PluginTool.Result result =
        execute(tool, "video-running", "{\"model\":\"MiniMax-H3\",\"task_id\":\"task-1\"}", null);

    assertFalse(result.error());
    assertEquals(1, result.contents().size());
    JsonResultContent content = assertInstanceOf(JsonResultContent.class, result.contents().get(0));
    assertEquals(JSON.readTree(payload), JSON.readTree(content.json()));
    assertTrue(gateway.stagedBeforeRequests().isEmpty());
  }

  @Test
  void queryVideoSucceededReturnsStagedVideoResource() throws InterruptedException {
    transport.setInvokeResponse(
        new MavisHttpResponse(
            200,
            "{\"base_resp\":{\"status_code\":0},\"status\":\"succeeded\","
                + "\"video_url\":\"https://cdn.example.com/video.mp4\"}"));
    PluginTool tool = tool(MavisCapability.QUERY_VIDEO, validCredentialAccess(), gateway, permits);

    PluginTool.Result result =
        execute(tool, "video-succeeded", "{\"model\":\"MiniMax-H3\",\"task_id\":\"task-1\"}", null);

    assertFalse(result.error());
    assertEquals(1, result.contents().size());
    assertInstanceOf(ResourceResultContent.class, result.contents().get(0));
    assertEquals(List.of("https://cdn.example.com/video.mp4"), gateway.stagedRemoteUris());
    assertEquals(List.of(PluginMediaFamily.VIDEO), gateway.stagedFamilies());
  }

  @Test
  void argumentsBeyondSchemaMaxItemsAreRejectedBeforeTransport() throws InterruptedException {
    StringBuilder requests = new StringBuilder("{\"requests\":[");
    for (int i = 0; i < 11; i++) {
      requests.append(i == 0 ? "" : ",").append("{\"text\":\"line ").append(i).append("\"}");
    }
    requests.append("]}");
    PluginTool ttsBatchTool =
        tool(MavisCapability.TTS_BATCH, validCredentialAccess(), gateway, permits);
    PluginTool.Result ttsBatchResult =
        execute(ttsBatchTool, "too-many-tts", requests.toString(), null);
    assertTrue(ttsBatchResult.error());
    assertTrue(resultText(ttsBatchResult).startsWith("MAVIS_CALL_FAILED"));

    PluginTool imageTool =
        tool(MavisCapability.GENERATE_IMAGE, validCredentialAccess(), gateway, permits);
    PluginTool.Result imageResult =
        execute(
            imageTool,
            "too-many-input-urls",
            "{\"requests\":[{\"prompt\":\"x\",\"input_urls\":["
                + "\"https://example.com/1.png\",\"https://example.com/2.png\","
                + "\"https://example.com/3.png\",\"https://example.com/4.png\","
                + "\"https://example.com/5.png\"]}]}",
            null);
    assertTrue(imageResult.error());
    assertTrue(resultText(imageResult).startsWith("MAVIS_CALL_FAILED"));
    assertTrue(transport.requests().isEmpty());
  }

  @Test
  void nestedResourceUrisResolveInsideSchemaArraysAndObjects() throws Exception {
    transport.setInvokeResponse(
        new MavisHttpResponse(
            200,
            "{\"base_resp\":{\"status_code\":0},\"success_items\":["
                + "{\"output_url\":\"https://cdn.example.com/out.png\"}]}"));
    PluginTool imageTool =
        tool(MavisCapability.GENERATE_IMAGE, validCredentialAccess(), gateway, permits);
    PluginTool.Result imageResult =
        execute(
            imageTool,
            "nested-array",
            "{\"requests\":[{\"prompt\":\"x\",\"input_urls\":["
                + "\"resource://files/"
                + BLOB_UUID
                + "\"]}]}",
            SESSION_ID);
    assertFalse(imageResult.error());

    transport.setInvokeResponse(
        new MavisHttpResponse(200, "{\"base_resp\":{\"status_code\":0},\"results\":[]}"));
    PluginTool understandTool =
        tool(MavisCapability.UNDERSTAND_IMAGE, validCredentialAccess(), gateway, permits);
    PluginTool.Result understandResult =
        execute(
            understandTool,
            "nested-object",
            "{\"image_info\":[{\"url\":\"resource://files/"
                + BLOB_UUID
                + "\",\"prompt\":\"describe\"}]}",
            SESSION_ID);
    assertFalse(understandResult.error());

    String signed = "https://resolved.files.local/" + BLOB_UUID;
    assertEquals(2, gateway.resolveCallCount());
    List<MavisHttpRequest> invocations =
        transport.requests().stream()
            .filter(
                request ->
                    request.url().contains("/mavis/api/v1/mcp/")
                        && !request.url().endsWith("/mavis/api/v1/mcp/tools"))
            .toList();
    assertEquals(2, invocations.size());
    for (MavisHttpRequest invocation : invocations) {
      assertTrue(invocation.body().contains(signed));
      assertFalse(invocation.body().contains("resource://"));
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"resource: terminology", "resource://files/11111111-2222-3333-4444-555555555555"})
  void freeTextIsForwardedUnchangedWithoutResolvingResources(String query)
      throws InterruptedException {
    PluginTool tool = webSearchTool(validCredentialAccess(), gateway, permits);

    PluginTool.Result result =
        execute(tool, "plain-query", JSON.createObjectNode().put("query", query).toString(), null);

    assertFalse(result.error());
    assertEquals(0, gateway.resolveCallCount());
    assertTrue(invocationRequest().body().contains("\"query\":\"" + query + "\""));
  }

  private PluginTool.Result executeWebSearch(PluginCredentialAccess credentials)
      throws InterruptedException {
    return execute(
        webSearchTool(credentials, gateway, permits), "web-search", "{\"query\":\"test\"}", null);
  }

  private PluginTool.Result execute(
      PluginTool tool, String operationId, String arguments, Long sessionId)
      throws InterruptedException {
    return tool.execute(new PluginTool.Request(operationId, arguments, sessionId));
  }

  private MavisHttpRequest invocationRequest() {
    return transport.requests().stream()
        .filter(
            request ->
                request.url().contains("/mavis/api/v1/mcp/")
                    && !request.url().endsWith("/mavis/api/v1/mcp/tools"))
        .findFirst()
        .orElseThrow();
  }

  private static String resultText(PluginTool.Result result) {
    assertFalse(result.contents().isEmpty(), "Error result must have content");
    return assertInstanceOf(TextResultContent.class, result.contents().get(0)).text();
  }

  private PluginTool webSearchTool(
      PluginCredentialAccess credentials,
      PluginResourceGateway resourceGateway,
      Semaphore callPermits) {
    return tool(MavisCapability.WEB_SEARCH, credentials, resourceGateway, callPermits);
  }

  private PluginTool tool(
      MavisCapability capability,
      PluginCredentialAccess credentials,
      PluginResourceGateway resourceGateway,
      Semaphore callPermits) {
    MavisClient client = new MavisClient(transport);
    return new MiniMaxMavisTool(
        capability,
        MavisToolDefinitions.load(capability),
        credentials,
        client,
        new MiniMaxMavisCapabilityCache(client),
        new MiniMaxMavisResourceAccess(resourceGateway),
        callPermits);
  }

  private PluginCredentialAccess validCredentialAccess() {
    return new StaticCredentialAccess(snapshot());
  }

  private static String resourceArguments() {
    return "{\"image_url\":\"resource://files/" + BLOB_UUID + "\"}";
  }

  private static PluginCredentialSnapshot snapshot() {
    return snapshot(SECRET, 7L);
  }

  private static PluginCredentialSnapshot snapshot(String token, long version) {
    return new PluginCredentialSnapshot(
        UUID.randomUUID(),
        MiniMaxMavisPlugin.PLUGIN_ID,
        PluginCredentialKind.INTERACTIVE,
        MavisRegion.CN.id().toUpperCase(),
        Instant.now().plusSeconds(3600),
        version,
        new MiniMaxMavisCredentialPayload(token, CLIENT_UUID).toJson());
  }

  private static void awaitBlocked(MiniMaxMavisCapabilityCache cache, Thread worker) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (!cache.lock.hasQueuedThread(worker)) {
      if (System.nanoTime() > deadline) {
        fail("worker thread did not block on capability cache lock");
      }
      Thread.onSpinWait();
    }
  }

  private static class StaticCredentialAccess implements PluginCredentialAccess {
    private final PluginCredentialSnapshot snapshot;

    StaticCredentialAccess(PluginCredentialSnapshot snapshot) {
      this.snapshot = snapshot;
    }

    @Override
    public PluginCredentialSnapshot resolve() {
      return snapshot;
    }

    @Override
    public boolean rejectUsed(PluginCredentialSnapshot used, String error) {
      return true;
    }
  }

  private static final class FailingCredentialAccess implements PluginCredentialAccess {
    private final PluginCredentialUnavailableReason reason;

    FailingCredentialAccess(PluginCredentialUnavailableReason reason) {
      this.reason = reason;
    }

    @Override
    public PluginCredentialSnapshot resolve() {
      throw new PluginCredentialUnavailableException(reason, "unavailable: " + reason);
    }

    @Override
    public boolean rejectUsed(PluginCredentialSnapshot used, String error) {
      return false;
    }
  }

  private static final class RejectionTrackingCredentialAccess extends StaticCredentialAccess {
    private final List<PluginCredentialSnapshot> rejected =
        Collections.synchronizedList(new ArrayList<>());

    RejectionTrackingCredentialAccess(PluginCredentialSnapshot snapshot) {
      super(snapshot);
    }

    @Override
    public boolean rejectUsed(PluginCredentialSnapshot used, String error) {
      rejected.add(used);
      return true;
    }

    List<PluginCredentialSnapshot> rejected() {
      return List.copyOf(rejected);
    }
  }

  private static final class SequencedCredentialAccess implements PluginCredentialAccess {
    private final List<Object> outcomes;
    private final List<PluginCredentialSnapshot> resolved =
        Collections.synchronizedList(new ArrayList<>());
    private final List<PluginCredentialSnapshot> rejected =
        Collections.synchronizedList(new ArrayList<>());
    private int index;

    SequencedCredentialAccess(Object... outcomes) {
      this.outcomes = List.of(outcomes);
    }

    @Override
    public synchronized PluginCredentialSnapshot resolve() {
      Object outcome = outcomes.get(index++);
      if (outcome instanceof PluginCredentialSnapshot snapshot) {
        resolved.add(snapshot);
        return snapshot;
      }
      throw (PluginCredentialUnavailableException) outcome;
    }

    @Override
    public boolean rejectUsed(PluginCredentialSnapshot used, String error) {
      rejected.add(used);
      return true;
    }

    synchronized int resolveCount() {
      return index;
    }

    List<PluginCredentialSnapshot> resolved() {
      return List.copyOf(resolved);
    }

    List<PluginCredentialSnapshot> rejected() {
      return List.copyOf(rejected);
    }
  }

  private static final class ThrowingRejectCredentialAccess extends StaticCredentialAccess {
    ThrowingRejectCredentialAccess(PluginCredentialSnapshot snapshot) {
      super(snapshot);
    }

    @Override
    public boolean rejectUsed(PluginCredentialSnapshot used, String error) {
      throw new IllegalStateException("concurrent re-login replaced credential");
    }
  }

  private static final class ToggleableCredentialAccess implements PluginCredentialAccess {
    private volatile PluginCredentialSnapshot snapshot;

    ToggleableCredentialAccess(PluginCredentialSnapshot snapshot) {
      this.snapshot = snapshot;
    }

    void revoke() {
      snapshot = null;
    }

    @Override
    public PluginCredentialSnapshot resolve() {
      PluginCredentialSnapshot current = snapshot;
      if (current == null) {
        throw new PluginCredentialUnavailableException(
            PluginCredentialUnavailableReason.REAUTH_REQUIRED, "credential revoked");
      }
      return current;
    }

    @Override
    public boolean rejectUsed(PluginCredentialSnapshot used, String error) {
      return true;
    }
  }

  private static final class FailingStageGateway implements PluginResourceGateway {
    private final RuntimeException failure;

    FailingStageGateway(RuntimeException failure) {
      this.failure = failure;
    }

    @Override
    public URI resolveSessionResource(Long sessionId, String resourceUri) {
      return URI.create("https://stage.local/file");
    }

    @Override
    public ResourceRef stageRemoteMedia(
        URI uri, PluginMediaFamily family, String name, Runnable beforeRequest) {
      throw failure;
    }
  }

  private static final class HttpDownloadGateway implements PluginResourceGateway {
    @Override
    public URI resolveSessionResource(Long sessionId, String resourceUri) {
      return URI.create("http://insecure.local/file");
    }

    @Override
    public ResourceRef stageRemoteMedia(
        URI uri, PluginMediaFamily family, String name, Runnable beforeRequest) {
      throw new UnsupportedOperationException("not used");
    }
  }

  private static final class FakeTransport extends MavisHttpTransport {
    private FakeTransport() {
      super(mock(PluginHttpClient.class));
    }

    private final List<MavisHttpRequest> requests = Collections.synchronizedList(new ArrayList<>());
    private String catalogResponse = CATALOG;
    private int catalogStatus = 200;
    private MavisTransportException invokeFailure;
    private MavisHttpResponse invokeResponse;

    void setCatalogResponse(String response) {
      catalogResponse = response;
    }

    void setCatalogResponse(int status, String response) {
      catalogStatus = status;
      catalogResponse = response;
    }

    void setInvokeFailure(MavisTransportException failure) {
      invokeFailure = failure;
    }

    void setInvokeResponse(MavisHttpResponse response) {
      invokeResponse = response;
    }

    @Override
    public MavisHttpResponse send(MavisHttpRequest request) {
      requests.add(request);
      if (request.url().endsWith("/mavis/api/v1/mcp/tools")) {
        return new MavisHttpResponse(catalogStatus, catalogResponse);
      }
      if (invokeFailure != null) {
        throw invokeFailure;
      }
      if (invokeResponse != null) {
        return invokeResponse;
      }
      return new MavisHttpResponse(
          200,
          "{\"base_resp\":{\"status_code\":0,\"status_msg\":\"ok\"},"
              + "\"media_url\":\"https://cdn.example.com/media.png\"}");
    }

    List<MavisHttpRequest> requests() {
      return requests;
    }
  }

  private static final class FakeGateway implements PluginResourceGateway {
    private final List<Long> sessions = Collections.synchronizedList(new ArrayList<>());
    private final List<String> uris = Collections.synchronizedList(new ArrayList<>());
    private final List<Runnable> beforeRequests = Collections.synchronizedList(new ArrayList<>());
    private final List<String> stagedUris = Collections.synchronizedList(new ArrayList<>());
    private final List<PluginMediaFamily> stagedFamilies =
        Collections.synchronizedList(new ArrayList<>());

    @Override
    public URI resolveSessionResource(Long sessionId, String resourceUri) {
      sessions.add(sessionId);
      uris.add(resourceUri);
      return URI.create(
          "https://resolved.files.local/" + resourceUri.substring("resource://files/".length()));
    }

    @Override
    public ResourceRef stageRemoteMedia(
        URI uri, PluginMediaFamily family, String name, Runnable beforeRequest) {
      stagedUris.add(uri.toASCIIString());
      stagedFamilies.add(family);
      beforeRequests.add(beforeRequest);
      beforeRequest.run();
      beforeRequest.run();
      return new ResourceRef(
          "blob-upload:901",
          "image/png",
          name,
          1024L,
          "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef");
    }

    List<Long> resolvedSessionIds() {
      return List.copyOf(sessions);
    }

    List<String> resolvedUris() {
      return List.copyOf(uris);
    }

    int resolveCallCount() {
      return uris.size();
    }

    List<Runnable> stagedBeforeRequests() {
      return List.copyOf(beforeRequests);
    }

    List<String> stagedRemoteUris() {
      return List.copyOf(stagedUris);
    }

    List<PluginMediaFamily> stagedFamilies() {
      return List.copyOf(stagedFamilies);
    }
  }
}
