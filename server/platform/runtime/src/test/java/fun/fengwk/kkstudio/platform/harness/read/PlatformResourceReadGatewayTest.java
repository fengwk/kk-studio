package fun.fengwk.kkstudio.platform.harness.read;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import fun.fengwk.kkstudio.common.resource.ResourceRef;
import fun.fengwk.kkstudio.common.result.ResourceResultContent;
import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.common.schema.InputNormalizer;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityCatalog;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityIds;
import fun.fengwk.kkstudio.harness.tool.ToolCall;
import fun.fengwk.kkstudio.harness.tool.ToolDescriptor;
import fun.fengwk.kkstudio.harness.tool.ToolExecutionContext;
import fun.fengwk.kkstudio.harness.tool.ToolExecutionRequest;
import fun.fengwk.kkstudio.harness.tool.ToolResult;
import fun.fengwk.kkstudio.harness.tool.ToolSideEffect;
import fun.fengwk.kkstudio.harness.tool.TurnMediaCapabilities;
import fun.fengwk.kkstudio.platform.storage.ReadDeadline;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

class PlatformResourceReadGatewayTest {

  private static final UUID RESOURCE_ID = UUID.fromString("aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee");
  private static final UUID ROOT_SESSION_ID =
      UUID.fromString("11111111-2222-3333-4444-555555555555");
  private static final String RESOURCE_URI = "resource://files/" + RESOURCE_ID;
  private static final ToolDescriptor DESCRIPTOR =
      new ToolDescriptor(
          "read",
          "Read a resource",
          "read",
          EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.FS_READ).inputSchema(),
          ToolSideEffect.READ_ONLY,
          Duration.ZERO);

  @Test
  void rejectsMalformedResourceUriWithoutCallingReader() {
    PlatformResourceContentReader reader = mock(PlatformResourceContentReader.class);

    ToolResult result =
        gateway(reader)
            .read(request("resource://other/id", context(ROOT_SESSION_ID)), ignored -> {});

    assertTrue(result.error());
    verify(reader, never())
        .readResource(any(), any(), any(), any(), any(), any(), any(), any(ReadDeadline.class));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "\"limit\":-1",
        "\"limit\":2001",
        "\"offset\":0",
        "\"offset\":2147483648",
        "\"column_offset\":0"
      })
  void invalidWindowNeverFallsBackToDefaults(String field) {
    PlatformResourceContentReader reader = mock(PlatformResourceContentReader.class);
    var request = request(RESOURCE_URI, context(ROOT_SESSION_ID), "," + field);
    ToolResult result = gateway(reader).read(request, ignored -> {});
    assertTrue(result.error());
    verify(reader, never())
        .readResource(any(), any(), any(), any(), any(), any(), any(), any(ReadDeadline.class));
  }

  @ParameterizedTest
  @ValueSource(strings = {"\"offset\":1.5", "\"limit\":true"})
  void rejectsWrongTypesAtRequestBoundary(String field) {
    assertThrows(
        IllegalArgumentException.class,
        () -> request(RESOURCE_URI, context(ROOT_SESSION_ID), "," + field));
  }

  @Test
  void passesBoundaryValuesAndOptionalNullToReader() {
    PlatformResourceContentReader reader = mock(PlatformResourceContentReader.class);
    var request =
        request(
            RESOURCE_URI,
            context(ROOT_SESSION_ID),
            ",\"offset\":2147483647,\"limit\":2000,\"column_offset\":null");
    when(reader.readResource(
            any(), any(), any(), eq(Integer.MAX_VALUE), eq(2000), eq(null), any(), any()))
        .thenReturn(new PlatformResourceContentReader.ResourceRead.Text("content"));
    var result = gateway(reader).read(request, ignored -> {});
    assertEquals("content", ((TextResultContent) result.contents().getFirst()).text());
  }

  @Test
  void routesFileResourcesThroughTheRootSessionAndReturnsText() {
    PlatformResourceContentReader reader = mock(PlatformResourceContentReader.class);
    when(reader.readResource(
            eq(ROOT_SESSION_ID),
            eq(TurnMediaCapabilities.NONE),
            eq(RESOURCE_ID),
            eq(null),
            eq(null),
            eq(null),
            eq(RESOURCE_URI),
            any(ReadDeadline.class)))
        .thenReturn(new PlatformResourceContentReader.ResourceRead.Text("content"));

    ToolResult result =
        gateway(reader).read(request(RESOURCE_URI, context(ROOT_SESSION_ID)), ignored -> {});

    assertEquals("content", ((TextResultContent) result.contents().getFirst()).text());
    verify(reader)
        .readResource(
            eq(ROOT_SESSION_ID),
            eq(TurnMediaCapabilities.NONE),
            eq(RESOURCE_ID),
            eq(null),
            eq(null),
            eq(null),
            eq(RESOURCE_URI),
            any(ReadDeadline.class));
  }

  @Test
  void returnsMediaResultContentFromTheReader() {
    PlatformResourceContentReader reader = mock(PlatformResourceContentReader.class);
    ResourceRef resource =
        new ResourceRef(RESOURCE_URI, "image/png", "image.png", 1L, "a".repeat(64));
    when(reader.readResource(
            eq(ROOT_SESSION_ID),
            eq(TurnMediaCapabilities.NONE),
            eq(RESOURCE_ID),
            any(),
            any(),
            any(),
            eq(RESOURCE_URI),
            any(ReadDeadline.class)))
        .thenReturn(new PlatformResourceContentReader.ResourceRead.Media(resource));

    ToolResult result =
        gateway(reader).read(request(RESOURCE_URI, context(ROOT_SESSION_ID)), ignored -> {});

    assertEquals(resource, ((ResourceResultContent) result.contents().getFirst()).resource());
  }

  private static PlatformResourceReadGateway gateway(PlatformResourceContentReader reader) {
    return new PlatformResourceReadGateway(reader);
  }

  private static ToolExecutionRequest request(String path, ToolExecutionContext context) {
    return request(path, context, "");
  }

  private static ToolExecutionRequest request(
      String path, ToolExecutionContext context, String fields) {
    return new ToolExecutionRequest(
        DESCRIPTOR,
        new ToolCall(
            "call-read",
            "read",
            InputNormalizer.normalize(
                "{\"path\":\"" + path + "\"" + fields + "}", DESCRIPTOR.inputSchema())),
        Duration.ofSeconds(30),
        context);
  }

  private static ToolExecutionContext context(UUID rootSessionId) {
    return new ToolExecutionContext(
        UUID.fromString("33333333-4444-5555-6666-777777777777"),
        UUID.fromString("44444444-5555-6666-7777-888888888888"),
        rootSessionId,
        Instant.parse("2026-01-01T00:00:00Z"),
        TurnMediaCapabilities.NONE,
        Optional.empty());
  }
}
