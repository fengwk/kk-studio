package fun.fengwk.kkstudio.harness.builtin.driver;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.builtin.port.store.ModelGroupExecution;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelGroupMemberExecution;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocation;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocationStatus;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelRequestSpec;
import fun.fengwk.kkstudio.harness.model.ImageInputTier;
import fun.fengwk.kkstudio.harness.model.ModelDescriptor;
import fun.fengwk.kkstudio.harness.model.ModelInputModality;
import fun.fengwk.kkstudio.harness.model.ModelVariant;
import fun.fengwk.kkstudio.harness.model.ProviderProtocolOptions;
import fun.fengwk.kkstudio.harness.model.cache.PromptCacheRetention;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.harness.spi.driver.DriverActivity;
import fun.fengwk.kkstudio.harness.tool.TurnMediaCapabilities;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

class BuiltinStateMediaCapabilitiesTest {

  @Test
  void groupMediaCapabilitiesAreTheIntersectionOfAllMembersRegardlessOfOrder() {
    ModelVariant variant =
        new ModelVariant("default", null, PromptCacheRetention.NONE, ProviderProtocolOptions.EMPTY);
    ModelDescriptor googleModel =
        new ModelDescriptor(
            "p-google",
            "m-google",
            "wire-google",
            Set.of(ModelInputModality.TEXT, ModelInputModality.IMAGE, ModelInputModality.VIDEO),
            true,
            true,
            false,
            false);
    ModelDescriptor openAiModel =
        new ModelDescriptor(
            "p-openai",
            "m-openai",
            "wire-openai",
            Set.of(ModelInputModality.TEXT, ModelInputModality.IMAGE, ModelInputModality.VIDEO),
            true,
            true,
            false,
            false);
    ModelGroupMemberExecution google =
        new ModelGroupMemberExecution(ProviderType.GOOGLE, googleModel, variant);
    ModelGroupMemberExecution openAi =
        new ModelGroupMemberExecution(ProviderType.OPENAI, openAiModel, variant);
    ModelDescriptor groupDescriptor =
        new ModelDescriptor(
            "p-google",
            "group",
            "wire-google",
            Set.of(ModelInputModality.TEXT, ModelInputModality.IMAGE, ModelInputModality.VIDEO),
            true,
            true,
            false,
            false);

    TurnMediaCapabilities googleFirst =
        state(
                new ModelRequestSpec(
                    ProviderType.GOOGLE,
                    groupDescriptor,
                    variant,
                    1024,
                    "sys",
                    List.of(),
                    List.of(),
                    new ModelGroupExecution("group", 1L, List.of(google, openAi), Set.of(429), 30),
                    Map.of("1-role", "role"),
                    ImageInputTier.P1080))
            .mediaCapabilities();
    TurnMediaCapabilities openAiFirst =
        state(
                new ModelRequestSpec(
                    ProviderType.OPENAI,
                    groupDescriptor,
                    variant,
                    1024,
                    "sys",
                    List.of(),
                    List.of(),
                    new ModelGroupExecution("group", 1L, List.of(openAi, google), Set.of(429), 30),
                    Map.of("1-role", "role"),
                    ImageInputTier.P1080))
            .mediaCapabilities();

    assertEquals(googleFirst, openAiFirst);
    assertTrue(googleFirst.declares(ModelInputModality.VIDEO));
    assertFalse(googleFirst.acceptsProtocolPosition(ModelInputModality.VIDEO));
    assertTrue(googleFirst.acceptsProtocolPosition(ModelInputModality.IMAGE));
    assertEquals(
        Set.of(ModelInputModality.IMAGE, ModelInputModality.AUDIO, ModelInputModality.DOCUMENT),
        googleFirst.userModalities());
    assertTrue(googleFirst.toolResultModalities().isEmpty());
  }

  private static BuiltinState state(ModelRequestSpec spec) {
    Instant now = Instant.parse("2026-01-01T00:00:00Z");
    ModelInvocation invocation =
        new ModelInvocation(
            UUID.randomUUID(),
            UUID.randomUUID(),
            UUID.randomUUID(),
            UUID.randomUUID(),
            spec,
            ModelInvocationStatus.READY,
            0,
            null,
            null,
            null,
            null,
            List.of(),
            now,
            now,
            null,
            null);
    return new BuiltinState(invocation, DriverActivity.NONE);
  }
}
