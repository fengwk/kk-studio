package fun.fengwk.kkstudio.plugin.minimaxmavis.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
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
import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialSnapshot;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialUnavailableException;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialUnavailableReason;
import fun.fengwk.kkstudio.platform.plugin.PluginTool;
import fun.fengwk.kkstudio.platform.plugin.credential.PluginCredentialAccess;
import fun.fengwk.kkstudio.platform.plugin.resource.PluginMediaFamily;
import fun.fengwk.kkstudio.platform.plugin.resource.PluginResourceGateway;
import fun.fengwk.kkstudio.platform.plugin.resource.PluginResourceUnavailableException;
import fun.fengwk.kkstudio.platform.plugin.support.PluginHttpClient;
import fun.fengwk.kkstudio.plugin.minimaxmavis.MavisCapability;
import fun.fengwk.kkstudio.plugin.minimaxmavis.MavisClient;
import fun.fengwk.kkstudio.plugin.minimaxmavis.MavisHttpRequest;
import fun.fengwk.kkstudio.plugin.minimaxmavis.MavisHttpResponse;
import fun.fengwk.kkstudio.plugin.minimaxmavis.MavisHttpTransport;
import fun.fengwk.kkstudio.plugin.minimaxmavis.MavisRegion;
import fun.fengwk.kkstudio.plugin.minimaxmavis.MavisTransportException;
import fun.fengwk.kkstudio.plugin.minimaxmavis.MiniMaxMavisCapabilityCache;
import fun.fengwk.kkstudio.plugin.minimaxmavis.MiniMaxMavisCredentialPayload;
import fun.fengwk.kkstudio.plugin.minimaxmavis.MiniMaxMavisPlugin;
import fun.fengwk.kkstudio.plugin.minimaxmavis.MiniMaxMavisResourceAccess;

import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** MiniMax Mavis tool failure semantics and security boundaries. */
class MiniMaxMavisToolFailureTest {

  private static final String SECRET = "super-secret-mavis-token-xyz-98765";
  private static final String CLIENT_UUID = "11111111-2222-3333-4444-555555555555";
  private static final String BLOB_UUID = CLIENT_UUID;
  private static final UUID SESSION_ID = UUID.fromString(CLIENT_UUID);
  private static final ObjectMapper JSON = JsonMapper.builder().build();
  private static final String CATALOG =
      "{\"tools\":["
          + "{\"endpoint\":\"web_search\"},{\"endpoint\":\"image_reverse_search\"},"
          + "{\"endpoint\":\"synthesize_speech\"},{\"endpoint\":\"batch_text_to_audio\"},"
          + "{\"endpoint\":\"image_synthesize\"},{\"endpoint\":\"batch_text_to_music\"}]}";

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

  @ParameterizedTest
  @EnumSource(
      value = MavisCapability.class,
      names = {"TTS", "TTS_BATCH", "GENERATE_IMAGE", "GENERATE_MUSIC"})
  void nonIdempotentGenerationRequiresGatewayBeforeAnyRequest(MavisCapability capability)
      throws InterruptedException {
    PluginTool tool = tool(capability, validCredentialAccess(), null, permits);

    PluginTool.Result result = execute(tool, "no-gateway", arguments(capability), null);

    assertTrue(result.error());
    assertTrue(resultText(result).startsWith("MAVIS_RESOURCE_UNAVAILABLE"));
    assertTrue(transport.requests().isEmpty());
  }

  @Test
  void sessionResourceWithoutGatewayFailsBeforeTransport() throws InterruptedException {
    PluginTool tool = tool(MavisCapability.REVERSE_IMAGE, validCredentialAccess(), null, permits);

    PluginTool.Result result =
        execute(tool, "resource-no-gateway", resourceArguments(), SESSION_ID);

    assertTrue(result.error());
    assertTrue(resultText(result).startsWith("MAVIS_RESOURCE_UNAVAILABLE"));
    assertTrue(transport.requests().isEmpty());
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
        "resource://other/11111111-2222-3333-4444-555555555555"
      })
  void malformedSessionResourceIsRejectedBeforeTransport(String uri) throws InterruptedException {
    PluginTool tool =
        tool(MavisCapability.REVERSE_IMAGE, validCredentialAccess(), gateway, permits);

    PluginTool.Result result =
        execute(tool, "malformed-resource", "{\"image\":\"" + uri + "\"}", SESSION_ID);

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

    synchronized (cache) {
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
      awaitBlocked(caller);
      credentials.revoke();
    }
    caller.join(10_000);

    assertTrue(result.get().error());
    assertTrue(resultText(result.get()).startsWith("MAVIS_CREDENTIAL_REAUTH_REQUIRED"));
    assertTrue(transport.requests().isEmpty());
  }

  @Test
  void exhaustedPermitsFailBeforeAnySideEffect() throws InterruptedException {
    PluginTool tool =
        tool(MavisCapability.GENERATE_IMAGE, validCredentialAccess(), gateway, new Semaphore(0));

    PluginTool.Result result = execute(tool, "no-permit", "{\"prompt\":\"cat\"}", null);

    assertTrue(result.error());
    assertTrue(resultText(result).startsWith("MAVIS_CALL_FAILED"));
    assertTrue(transport.requests().isEmpty());
    assertEquals(0, gateway.resolveCallCount());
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
            200, "{\"base_resp\":{\"status_code\":0},\"url\":\"https://cdn.example.com/a.png\"}"));
    PluginTool resourceFailure =
        tool(
            MavisCapability.GENERATE_IMAGE,
            validCredentialAccess(),
            new FailingStageGateway(new PluginResourceUnavailableException("staging rejected")),
            permits);
    PluginTool.Result result =
        execute(resourceFailure, "stage-resource", "{\"prompt\":\"x\"}", null);
    assertTrue(result.error());
    assertTrue(resultText(result).startsWith("MAVIS_RESOURCE_UNAVAILABLE"));

    PluginTool runtimeFailure =
        tool(
            MavisCapability.GENERATE_IMAGE,
            validCredentialAccess(),
            new FailingStageGateway(new IllegalStateException("boom")),
            permits);
    result = execute(runtimeFailure, "stage-runtime", "{\"prompt\":\"x\"}", null);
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
            "{\"base_resp\":{\"status_code\":0},\"urls\":["
                + "\"https://cdn.example.com/a.png\",\"https://cdn.example.com/b.png\"]}"));
    PluginTool tool = tool(MavisCapability.GENERATE_IMAGE, credentials, gateway, permits);

    PluginTool.Result result = execute(tool, "media", "{\"prompt\":\"cat\"}", null);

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
            "{\"base_resp\":{\"status_code\":0},\"urls\":["
                + "\"https://cdn.example.com/1.png\",\"https://cdn.example.com/2.png\","
                + "\"https://cdn.example.com/3.png\"]}"));
    PluginTool tool = tool(MavisCapability.GENERATE_IMAGE, credentials, gateway, permits);

    PluginTool.Result result = execute(tool, "media-revoke", "{\"prompt\":\"x\"}", null);

    assertTrue(result.error());
    assertTrue(resultText(result).startsWith("MAVIS_CREDENTIAL_REAUTH_REQUIRED"));
    assertEquals(2, gateway.stagedRemoteUris().size());
    assertEquals(6, credentials.resolveCount());
  }

  @Test
  void mediaOutputWithoutMediaFallsBackToJsonWithoutStaging() throws InterruptedException {
    transport.setInvokeResponse(
        new MavisHttpResponse(200, "{\"base_resp\":{\"status_code\":0},\"note\":\"no media\"}"));
    PluginTool tool =
        tool(MavisCapability.REVERSE_IMAGE, validCredentialAccess(), gateway, permits);

    PluginTool.Result result =
        execute(tool, "no-media", "{\"image\":\"https://example.com/cat.jpg\"}", null);

    assertFalse(result.error());
    assertTrue(gateway.stagedBeforeRequests().isEmpty());
  }

  @Test
  void malformedHttpsMediaCandidateIsIgnored() throws InterruptedException {
    transport.setInvokeResponse(
        new MavisHttpResponse(
            200,
            "{\"base_resp\":{\"status_code\":0},\"urls\":["
                + "\"https://cdn.example.com/ok.png\",\"https://exa mple.com/bad.png\"]}"));
    PluginTool tool =
        tool(MavisCapability.REVERSE_IMAGE, validCredentialAccess(), gateway, permits);

    PluginTool.Result result =
        execute(tool, "bad-media-url", "{\"image\":\"https://example.com/cat.jpg\"}", null);

    assertFalse(result.error());
    assertEquals(1, gateway.stagedBeforeRequests().size());
  }

  @Test
  void mediaCollectionCapsStagingAndIgnoresMalformedUrls() throws InterruptedException {
    StringBuilder urls = new StringBuilder("[");
    for (int i = 0; i < 9; i++) {
      urls.append(i == 0 ? "" : ",")
          .append("\"https://cdn.example.com/")
          .append(i)
          .append(".png\"");
    }
    urls.append(",\"https://exa mple.com/bad.png\"]");
    transport.setInvokeResponse(
        new MavisHttpResponse(200, "{\"base_resp\":{\"status_code\":0},\"urls\":" + urls + "}"));
    PluginTool tool =
        tool(MavisCapability.REVERSE_IMAGE, validCredentialAccess(), gateway, permits);

    PluginTool.Result result =
        execute(tool, "capped-media", "{\"image\":\"https://example.com/cat.jpg\"}", null);

    assertFalse(result.error());
    assertEquals(8, gateway.stagedBeforeRequests().size());
    assertEquals(8, result.contents().size());
  }

  @Test
  void nestedSessionResourcesAreResolvedRecursively() throws Exception {
    String resource = "resource://files/" + BLOB_UUID;
    JsonNode arguments =
        JSON.readTree(
            "{\"image\":\""
                + resource
                + "\",\"gallery\":[\""
                + resource
                + "\",{\"nested\":\""
                + resource
                + "\"}],\"count\":3,\"note\":\"plain\"}");

    JsonNode resolved =
        new MiniMaxMavisResourceAccess(gateway).resolveInputs(SESSION_ID, arguments);

    String signed = "https://resolved.files.local/" + BLOB_UUID;
    assertEquals(signed, resolved.get("image").textValue());
    assertEquals(signed, resolved.get("gallery").get(0).textValue());
    assertEquals(signed, resolved.get("gallery").get(1).get("nested").textValue());
    assertEquals("plain", resolved.get("note").textValue());
    assertEquals(3, gateway.resolveCallCount());
  }

  private PluginTool.Result executeWebSearch(PluginCredentialAccess credentials)
      throws InterruptedException {
    return execute(
        webSearchTool(credentials, gateway, permits), "web-search", "{\"query\":\"test\"}", null);
  }

  private PluginTool.Result execute(
      PluginTool tool, String operationId, String arguments, UUID sessionId)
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
    return "{\"image\":\"resource://files/" + BLOB_UUID + "\"}";
  }

  private static String arguments(MavisCapability capability) {
    return switch (capability) {
      case TTS -> "{\"text\":\"Hello\"}";
      case TTS_BATCH -> "{\"requests\":[{\"text\":\"Hello\"}]}";
      case GENERATE_IMAGE -> "{\"prompt\":\"cat\"}";
      case GENERATE_MUSIC -> "{\"prompt\":\"music\"}";
      default -> throw new IllegalArgumentException("Unexpected capability " + capability);
    };
  }

  private static PluginCredentialSnapshot snapshot() {
    return snapshot(SECRET, 7L);
  }

  private static PluginCredentialSnapshot snapshot(String token, long version) {
    return new PluginCredentialSnapshot(
        UUID.randomUUID(),
        MiniMaxMavisPlugin.PLUGIN_ID,
        MavisRegion.CN.id().toUpperCase(),
        Instant.now().plusSeconds(3600),
        version,
        new MiniMaxMavisCredentialPayload(token, CLIENT_UUID, Instant.now()).toJson());
  }

  private static void awaitBlocked(Thread worker) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (worker.getState() != Thread.State.BLOCKED) {
      if (System.nanoTime() > deadline) {
        fail("worker thread did not block on capability cache monitor");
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
    public URI resolveSessionResource(UUID sessionId, String resourceUri) {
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
    public URI resolveSessionResource(UUID sessionId, String resourceUri) {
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
    private final List<UUID> sessions = Collections.synchronizedList(new ArrayList<>());
    private final List<String> uris = Collections.synchronizedList(new ArrayList<>());
    private final List<Runnable> beforeRequests = Collections.synchronizedList(new ArrayList<>());
    private final List<String> stagedUris = Collections.synchronizedList(new ArrayList<>());

    @Override
    public URI resolveSessionResource(UUID sessionId, String resourceUri) {
      sessions.add(sessionId);
      uris.add(resourceUri);
      return URI.create(
          "https://resolved.files.local/" + resourceUri.substring("resource://files/".length()));
    }

    @Override
    public ResourceRef stageRemoteMedia(
        URI uri, PluginMediaFamily family, String name, Runnable beforeRequest) {
      stagedUris.add(uri.toASCIIString());
      beforeRequests.add(beforeRequest);
      beforeRequest.run();
      beforeRequest.run();
      return new ResourceRef(
          "blob-upload:" + BLOB_UUID,
          "image/png",
          name,
          1024L,
          "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef");
    }

    List<UUID> resolvedSessionIds() {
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
  }
}
