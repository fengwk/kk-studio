package fun.fengwk.kkstudio.platform.daemon.protocol;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.google.protobuf.ByteString;
import org.junit.jupiter.api.Test;

/** Capability configuration payloads retain their field-level protocol constraints on the wire. */
class ControlProtocolCapabilityConfigTest {

  private static Envelope envelope(String capability, ByteString payload) {
    return Envelope.newBuilder()
        .setMessageType(MessageType.CAPABILITY_CONFIG)
        .setEnvironmentId(ControlProtocolFixtures.ENVIRONMENT_ID)
        .setCapabilityConfig(
            CapabilityConfig.newBuilder()
                .setCapability(capability)
                .setVersion(1)
                .setPayload(payload))
        .build();
  }

  private static void assertRejected(String capability, ByteString payload) {
    assertThrows(
        ControlProtocolException.class,
        () -> ControlProtocolValidator.validate(envelope(capability, payload)));
  }

  @Test
  void validatesGenericCapabilityConfigurationAndResultPayloads() {
    Envelope config = envelope("file", ByteString.copyFromUtf8("opaque config"));
    Envelope result =
        Envelope.newBuilder()
            .setMessageType(MessageType.CAPABILITY_CONFIG_RESULT)
            .setEnvironmentId(ControlProtocolFixtures.ENVIRONMENT_ID)
            .setCapabilityConfigResult(
                CapabilityConfigResult.newBuilder()
                    .setCapability("file")
                    .setVersion(7)
                    .setCode("INVALID_CONFIG")
                    .setField("endpoint"))
            .build();

    assertDoesNotThrow(() -> ControlProtocolValidator.validate(config));
    assertDoesNotThrow(() -> ControlProtocolValidator.validate(result));
    assertDoesNotThrow(
        () ->
            ControlProtocolValidator.validate(
                result.toBuilder()
                    .setCapabilityConfigResult(
                        result.getCapabilityConfigResult().toBuilder()
                            .setVersion(0)
                            .clearCode()
                            .clearField())
                    .build()));
  }

  @Test
  void rejectsInvalidGenericCapabilityConfigurationAndResultPayloads() {
    Envelope validConfig = envelope("file", ByteString.EMPTY);
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolValidator.validate(
                validConfig.toBuilder().clearEnvironmentId().build()));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolValidator.validate(
                validConfig.toBuilder()
                    .setCapabilityConfig(
                        validConfig.getCapabilityConfig().toBuilder().setVersion(-1))
                    .build()));

    Envelope invalidResult =
        Envelope.newBuilder()
            .setMessageType(MessageType.CAPABILITY_CONFIG_RESULT)
            .setEnvironmentId(ControlProtocolFixtures.ENVIRONMENT_ID)
            .setCapabilityConfigResult(
                CapabilityConfigResult.newBuilder()
                    .setCapability("file")
                    .setVersion(1)
                    .setField("endpoint"))
            .build();
    assertThrows(
        ControlProtocolException.class, () -> ControlProtocolValidator.validate(invalidResult));
  }

  @Test
  void acceptsLspEnvironmentAndRejectsInvalidFields() {
    LspServer validServer = LspServer.newBuilder().putEnv("_A9", "value").build();
    assertDoesNotThrow(
        () ->
            ControlProtocolValidator.validate(
                envelope(
                    "lsp",
                    LspConfiguration.newBuilder().addServers(validServer).build().toByteString())));

    assertRejected(
        "lsp",
        LspConfiguration.newBuilder()
            .addServers(LspServer.newBuilder().putEnv("9INVALID", "value"))
            .build()
            .toByteString());
    assertRejected(
        "lsp",
        LspConfiguration.newBuilder()
            .addServers(LspServer.newBuilder().putEnv("TOKEN", "bad\nvalue"))
            .build()
            .toByteString());
    assertRejected(
        "lsp",
        LspConfiguration.newBuilder()
            .addServers(LspServer.newBuilder().putEnv("TOKEN", "v".repeat(4097)))
            .build()
            .toByteString());
    LspServer.Builder tooManyEnvironmentEntries = LspServer.newBuilder();
    for (int index = 0; index <= 64; index++) {
      tooManyEnvironmentEntries.putEnv("KEY_" + index, "value");
    }
    assertRejected(
        "lsp",
        LspConfiguration.newBuilder().addServers(tooManyEnvironmentEntries).build().toByteString());
  }

  @Test
  void acceptsMcpBoundsAndRejectsTimeoutWorkingDirectoryAndDuplicateTools() {
    McpServer validServer =
        McpServer.newBuilder()
            .setTimeoutSeconds(0)
            .addIncludeTools(" search ")
            .addExcludeTools("delete")
            .setStdio(McpStdio.newBuilder().setCwd("~/work"))
            .build();
    assertDoesNotThrow(
        () ->
            ControlProtocolValidator.validate(
                envelope(
                    "mcp",
                    McpConfiguration.newBuilder().addServers(validServer).build().toByteString())));
    McpServer maximumTimeout = McpServer.newBuilder().setTimeoutSeconds(3600).build();
    assertDoesNotThrow(
        () ->
            ControlProtocolValidator.validate(
                envelope(
                    "mcp",
                    McpConfiguration.newBuilder()
                        .addServers(maximumTimeout)
                        .build()
                        .toByteString())));

    assertRejected(
        "mcp",
        McpConfiguration.newBuilder()
            .addServers(McpServer.newBuilder().setTimeoutSeconds(3601))
            .build()
            .toByteString());
    assertRejected(
        "mcp",
        McpConfiguration.newBuilder()
            .addServers(
                McpServer.newBuilder().setStdio(McpStdio.newBuilder().setCwd("relative/path")))
            .build()
            .toByteString());
    assertRejected(
        "mcp",
        McpConfiguration.newBuilder()
            .addServers(McpServer.newBuilder().addIncludeTools("search").addIncludeTools("search"))
            .build()
            .toByteString());
    assertRejected(
        "mcp",
        McpConfiguration.newBuilder()
            .addServers(McpServer.newBuilder().addExcludeTools(" "))
            .build()
            .toByteString());
    assertRejected(
        "mcp",
        McpConfiguration.newBuilder()
            .addServers(McpServer.newBuilder().addIncludeTools("t".repeat(257)))
            .build()
            .toByteString());
    assertRejected(
        "mcp",
        McpConfiguration.newBuilder()
            .addServers(McpServer.newBuilder().addIncludeTools("bad\ntool"))
            .build()
            .toByteString());
    assertRejected(
        "mcp",
        McpConfiguration.newBuilder()
            .addServers(McpServer.newBuilder().addExcludeTools("bad\u2028tool"))
            .build()
            .toByteString());
    assertRejected(
        "mcp",
        McpConfiguration.newBuilder()
            .addServers(
                McpServer.newBuilder().setStdio(McpStdio.newBuilder().setCwd("/work\u2029folder")))
            .build()
            .toByteString());
    assertRejected(
        "mcp",
        McpConfiguration.newBuilder()
            .addServers(
                McpServer.newBuilder().setStdio(McpStdio.newBuilder().setCwd("/work\nfolder")))
            .build()
            .toByteString());
    assertRejected(
        "mcp",
        McpConfiguration.newBuilder()
            .addServers(
                McpServer.newBuilder()
                    .setStdio(McpStdio.newBuilder().setCwd("/" + "a".repeat(4096))))
            .build()
            .toByteString());
  }

  @Test
  void acceptsHostIndependentAbsolutePathsAndPreservesExactToolNames() {
    for (String cwd : new String[] {"/work", "C:\\work", "\\\\server\\share", "~", "~/."}) {
      McpServer server =
          McpServer.newBuilder()
              .addIncludeTools(" search ")
              .setStdio(McpStdio.newBuilder().setCwd(cwd))
              .build();
      assertDoesNotThrow(
          () ->
              ControlProtocolValidator.validate(
                  envelope(
                      "mcp",
                      McpConfiguration.newBuilder().addServers(server).build().toByteString())));
      assertEquals(" search ", server.getIncludeTools(0));
    }
  }
}
