package fun.fengwk.kkstudio.platform.pluginhost.catalog;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.result.ResultContent;
import fun.fengwk.kkstudio.common.schema.BooleanSchema;
import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.harness.contributor.api.ContributorDescriptor;
import fun.fengwk.kkstudio.harness.contributor.api.ContributorId;
import fun.fengwk.kkstudio.harness.contributor.api.HarnessContributor;
import fun.fengwk.kkstudio.harness.contributor.builtin.BuiltinHarnessContributor;
import fun.fengwk.kkstudio.platform.catalog.dto.ToolProviderDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ToolProviderKind;
import fun.fengwk.kkstudio.platform.plugin.Plugin;
import fun.fengwk.kkstudio.platform.plugin.PluginAuthSpec;
import fun.fengwk.kkstudio.platform.plugin.PluginConfig;
import fun.fengwk.kkstudio.platform.plugin.PluginConfigSchema;
import fun.fengwk.kkstudio.platform.plugin.PluginContext;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialSnapshot;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialUnavailableException;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialUnavailableReason;
import fun.fengwk.kkstudio.platform.plugin.PluginDescriptor;
import fun.fengwk.kkstudio.platform.plugin.PluginInstance;
import fun.fengwk.kkstudio.platform.plugin.PluginRegistry;
import fun.fengwk.kkstudio.platform.plugin.PluginTool;
import fun.fengwk.kkstudio.platform.plugin.credential.PluginCredentialAccess;
import fun.fengwk.kkstudio.platform.pluginhost.testing.TestPluginFixtures;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/** PluginCatalogSnapshot builds plugin-scoped frozen tools and owns configured instances. */
class PluginCatalogSnapshotTest {

  private static final PluginConfigSchema SCHEMA = TestPluginFixtures.EMPTY_SCHEMA;

  private record FakeProductCatalog(String value) {}

  @Test
  void freezesPluginToolsInInstallOrderAndScopesNamesToEachPlugin() {
    TestPlugin first = new TestPlugin("alpha.plugin");
    first.configure = () -> new RecordingInstance(List.of(tool("shared"), tool("alpha.only")));
    TestPlugin second = new TestPlugin("beta.plugin");
    second.configure = () -> new RecordingInstance(List.of(tool("shared")));
    PluginRegistry registry = new PluginRegistry(List.of(second, first));

    try (PluginCatalogSnapshot snapshot = build(registry, List.of())) {
      assertEquals(
          List.of("alpha.plugin", "beta.plugin"),
          snapshot.configuredPlugins().stream()
              .map(plugin -> plugin.descriptor().pluginId())
              .toList());
      assertEquals(List.of("shared", "alpha.only"), names(snapshot.pluginTools("alpha.plugin")));
      assertEquals(List.of("shared"), names(snapshot.pluginTools("beta.plugin")));
      assertTrue(snapshot.pluginTools("missing").isEmpty());
      assertThrows(IllegalStateException.class, snapshot::harnessCatalog);
      assertThrows(IllegalStateException.class, snapshot::providers);
      assertThrows(
          UnsupportedOperationException.class,
          () -> snapshot.pluginTools("alpha.plugin").add(tool("mutate")));
    }
  }

  @Test
  void rejectsDuplicateToolNamesWithinPluginAndReapsAllInstances() {
    RecordingInstance firstInstance = new RecordingInstance(List.of(tool("duplicate")));
    RecordingInstance secondInstance =
        new RecordingInstance(List.of(tool("duplicate"), tool("duplicate")));
    TestPlugin first = new TestPlugin("alpha.plugin", () -> firstInstance);
    TestPlugin second = new TestPlugin("beta.plugin", () -> secondInstance);
    PluginRegistry registry = new PluginRegistry(List.of(first, second));

    IllegalStateException failure =
        assertThrows(IllegalStateException.class, () -> build(registry, List.of()));

    assertTrue(failure.getMessage().contains("stage=collect-contributions"), failure.getMessage());
    assertTrue(failure.getMessage().contains("pluginId=beta.plugin"), failure.getMessage());
    assertNull(failure.getCause());
    assertEquals(1, firstInstance.closeCount);
    assertEquals(1, secondInstance.closeCount);
  }

  @Test
  void providersDistinguishBuiltinHostContributorsFromAppOnes() {
    PluginRegistry registry = new PluginRegistry(List.of(new TestPlugin("alpha.plugin")));
    HarnessContributor builtin =
        contributor(BuiltinHarnessContributor.ID, BuiltinHarnessContributor.NAME);
    HarnessContributor app = contributor(new ContributorId("project.host"), "Project Host");

    try (PluginCatalogSnapshot snapshot = build(registry, List.of(builtin, app))) {
      assertEquals(
          new ToolProviderDTO(
              ToolProviderKind.BUILTIN,
              BuiltinHarnessContributor.ID.value(),
              BuiltinHarnessContributor.NAME),
          snapshot.providers().get(BuiltinHarnessContributor.ID));
      assertEquals(
          new ToolProviderDTO(ToolProviderKind.APP, "project.host", "Project Host"),
          snapshot.providers().get(new ContributorId("project.host")));
      assertTrue(
          snapshot.harnessCatalog().descriptors().stream()
              .anyMatch(descriptor -> descriptor.id().equals(new ContributorId("project.host"))));
    }
  }

  @Test
  void productCatalogIsReadableOnlyThroughItsOwnType() {
    PluginRegistry registry = new PluginRegistry(List.of(new TestPlugin("alpha.plugin")));
    try (PluginCatalogSnapshot snapshot =
        PluginCatalogSnapshot.build(
            registry,
            Map.of("alpha.plugin", new PluginConfig(0, SCHEMA.defaultsJson())),
            PluginCatalogSnapshotTest::contexts,
            List.of(),
            candidate -> new FakeProductCatalog("snapshot"))) {
      assertSame(
          FakeProductCatalog.class, snapshot.productCatalog(FakeProductCatalog.class).getClass());
      IllegalStateException mismatch =
          assertThrows(IllegalStateException.class, () -> snapshot.productCatalog(String.class));
      assertTrue(mismatch.getMessage().contains("String"), mismatch.getMessage());
      assertThrows(NullPointerException.class, () -> snapshot.productCatalog(null));
    }
  }

  @Test
  void configureReceivesNormalizedValuesWithTheOriginalRevision() {
    TestPlugin plugin = new TestPlugin("alpha.plugin");
    plugin.schema =
        new PluginConfigSchema(
            new InputSchema(
                null, Map.of("enabled", new BooleanSchema(null)), Set.of("enabled"), false),
            "{\"enabled\":true}",
            Map.of());
    PluginRegistry registry = new PluginRegistry(List.of(plugin));
    PluginConfig stored = new PluginConfig(7, "{}");

    try (PluginCatalogSnapshot snapshot =
        PluginCatalogSnapshot.build(
            registry,
            Map.of("alpha.plugin", stored),
            PluginCatalogSnapshotTest::contexts,
            List.of(),
            candidate -> candidate)) {
      PluginConfig normalized = new PluginConfig(7, "{\"enabled\":true}");
      assertEquals(normalized, plugin.receivedConfig);
      assertEquals(normalized, snapshot.configuredPlugins().get(0).config());
    }
  }

  @Test
  void buildRejectsConfigurationCoverageGaps() {
    TestPlugin first = new TestPlugin("alpha.plugin");
    PluginRegistry registry = new PluginRegistry(List.of(first, new TestPlugin("beta.plugin")));

    IllegalStateException missing =
        assertThrows(
            IllegalStateException.class,
            () ->
                PluginCatalogSnapshot.build(
                    registry,
                    Map.of("alpha.plugin", new PluginConfig(0, SCHEMA.defaultsJson())),
                    PluginCatalogSnapshotTest::contexts,
                    List.of(),
                    snapshot -> snapshot));

    assertTrue(missing.getMessage().contains("stage=configure"), missing.getMessage());
  }

  @Test
  void buildReapsAllInstancesWhenContributionReadingFails() {
    RecordingInstance firstInstance = new RecordingInstance(List.of());
    RecordingInstance failingInstance = new RecordingInstance(List.of());
    failingInstance.contributionsFailure = new IllegalStateException("raw contribution failure");
    PluginRegistry registry =
        new PluginRegistry(
            List.of(
                new TestPlugin("alpha.plugin", () -> firstInstance),
                new TestPlugin("beta.plugin", () -> failingInstance)));

    IllegalStateException failure =
        assertThrows(IllegalStateException.class, () -> build(registry, List.of()));

    assertTrue(failure.getMessage().contains("stage=collect-contributions"), failure.getMessage());
    assertTrue(failure.getMessage().contains("pluginId=beta.plugin"), failure.getMessage());
    assertNull(failure.getCause());
    assertEquals(1, firstInstance.closeCount);
    assertEquals(1, failingInstance.closeCount);
  }

  @Test
  void buildReapsAllInstancesOnHostHarnessConflict() {
    RecordingInstance firstInstance = new RecordingInstance(List.of());
    RecordingInstance secondInstance = new RecordingInstance(List.of());
    PluginRegistry registry =
        new PluginRegistry(
            List.of(
                new TestPlugin("alpha.plugin", () -> firstInstance),
                new TestPlugin("beta.plugin", () -> secondInstance)));
    List<HarnessContributor> conflictingHosts =
        List.of(
            contributor(new ContributorId("duplicate.host"), "First Host"),
            contributor(new ContributorId("duplicate.host"), "Second Host"));

    IllegalStateException failure =
        assertThrows(IllegalStateException.class, () -> build(registry, conflictingHosts));

    assertTrue(failure.getMessage().contains("stage=catalog"), failure.getMessage());
    assertNull(failure.getCause());
    assertEquals(1, firstInstance.closeCount);
    assertEquals(1, secondInstance.closeCount);
  }

  @Test
  void buildConvergesConfigureRuntimeExceptionWithoutLeakingCause() {
    RecordingInstance instance = new RecordingInstance(List.of());
    TestPlugin first = new TestPlugin("alpha.plugin", () -> instance);
    TestPlugin failing = new TestPlugin("beta.plugin");
    failing.configureRuntime = new RuntimeException("raw provider token abc123");
    PluginRegistry registry = new PluginRegistry(List.of(first, failing));

    IllegalStateException failure =
        assertThrows(IllegalStateException.class, () -> build(registry, List.of()));

    assertTrue(failure.getMessage().contains("stage=configure"), failure.getMessage());
    assertTrue(failure.getMessage().contains("pluginId=beta.plugin"), failure.getMessage());
    assertNull(failure.getCause());
    assertFalse(failure.getMessage().contains("abc123"));
    assertEquals(1, instance.closeCount);
  }

  @Test
  void cleanupFatalErrorIsNotDowngradedAfterRuntimeFailure() {
    RecordingInstance instance = new RecordingInstance(List.of());
    instance.closeError = new AssertionError("fatal cleanup");
    TestPlugin first = new TestPlugin("alpha.plugin", () -> instance);
    TestPlugin failing = new TestPlugin("beta.plugin");
    failing.configureRuntime = new IllegalStateException("configuration failed");
    PluginRegistry registry = new PluginRegistry(List.of(first, failing));

    Error fatal = assertThrows(Error.class, () -> build(registry, List.of()));

    assertSame(instance.closeError, fatal);
    assertEquals(1, instance.closeCount);
  }

  @Test
  void buildReapsInstancesAndPropagatesFatalConfigureError() {
    RecordingInstance instance = new RecordingInstance(List.of());
    TestPlugin first = new TestPlugin("alpha.plugin", () -> instance);
    TestPlugin failing = new TestPlugin("beta.plugin");
    Error fatal = new AssertionError("fatal configure error");
    failing.configureError = fatal;
    PluginRegistry registry = new PluginRegistry(List.of(first, failing));

    Error propagated = assertThrows(Error.class, () -> build(registry, List.of()));

    assertSame(fatal, propagated);
    assertEquals(1, instance.closeCount);

    RecordingInstance cleanupFailure = new RecordingInstance(List.of());
    cleanupFailure.closeError = new StackOverflowError("cleanup fatal");
    TestPlugin configured = new TestPlugin("alpha.plugin", () -> cleanupFailure);
    TestPlugin failingWithFatal = new TestPlugin("delta.plugin");
    Error original = new AssertionError("original fatal");
    failingWithFatal.configureError = original;
    PluginRegistry secondRegistry = new PluginRegistry(List.of(configured, failingWithFatal));

    Error second = assertThrows(Error.class, () -> build(secondRegistry, List.of()));

    assertSame(original, second);
    assertEquals(1, cleanupFailure.closeCount);
    assertEquals(0, second.getSuppressed().length);
  }

  @Test
  void closeIsIdempotentReleasesInReverseAndIsolatesFailures() {
    List<String> closeOrder = new ArrayList<>();
    RecordingInstance alpha = new RecordingInstance(List.of(), closeOrder, "alpha.plugin");
    RecordingInstance beta = new RecordingInstance(List.of(), closeOrder, "beta.plugin");
    beta.closeRuntime = new RuntimeException("secondary close failure");
    RecordingInstance gamma = new RecordingInstance(List.of(), closeOrder, "gamma.plugin");
    gamma.closeError = new AssertionError("fatal close");
    PluginRegistry registry =
        new PluginRegistry(
            List.of(
                new TestPlugin("alpha.plugin", () -> alpha),
                new TestPlugin("beta.plugin", () -> beta),
                new TestPlugin("gamma.plugin", () -> gamma)));
    PluginCatalogSnapshot snapshot = build(registry, List.of());

    Error fatal = assertThrows(Error.class, snapshot::close);

    assertSame(gamma.closeError, fatal);
    assertEquals(List.of("gamma.plugin", "beta.plugin", "alpha.plugin"), closeOrder);
    snapshot.close();
    assertEquals(1, alpha.closeCount);
    assertEquals(1, beta.closeCount);
    assertEquals(1, gamma.closeCount);
  }

  private static List<String> names(List<PluginTool> tools) {
    return tools.stream().map(tool -> tool.definition().name()).toList();
  }

  private static PluginCatalogSnapshot build(
      PluginRegistry registry, List<HarnessContributor> builtins) {
    Map<String, PluginConfig> configurations = new LinkedHashMap<>();
    for (Plugin plugin : registry.plugins()) {
      configurations.put(
          plugin.descriptor().pluginId(),
          new PluginConfig(0, plugin.configurationSchema().defaultsJson()));
    }
    return PluginCatalogSnapshot.build(
        registry,
        configurations,
        PluginCatalogSnapshotTest::contexts,
        builtins,
        snapshot -> snapshot);
  }

  private static PluginTool tool(String name) {
    return new PluginTool() {
      private final Definition definition =
          new Definition(name, "Tool " + name, new InputSchema("{}", Map.of(), Set.of(), false));

      @Override
      public Definition definition() {
        return definition;
      }

      @Override
      public Result execute(Request request) {
        return new Result(List.<ResultContent>of(), false, "{}");
      }
    };
  }

  private static HarnessContributor contributor(ContributorId id, String name) {
    return HarnessContributor.of(
        new ContributorDescriptor(id, name, "1.0", Set.of()), registrar -> {});
  }

  private static PluginContext contexts(Plugin plugin, PluginConfig config) {
    return new PluginContext(
        new PluginCredentialAccess() {
          @Override
          public PluginCredentialSnapshot resolve() {
            throw new PluginCredentialUnavailableException(
                PluginCredentialUnavailableReason.NOT_CONNECTED, "test context");
          }

          @Override
          public boolean rejectUsed(PluginCredentialSnapshot snapshot, String error) {
            return false;
          }
        },
        Optional.empty(),
        Optional.empty(),
        Optional.empty());
  }

  private static final class TestPlugin implements Plugin {

    private final PluginDescriptor descriptor;
    private PluginConfigSchema schema = SCHEMA;
    private PluginConfig receivedConfig;
    private PluginInstance instance = TestPluginFixtures.emptyInstance();
    private Supplier<PluginInstance> configure = () -> instance;
    private RuntimeException configureRuntime;
    private Error configureError;

    private TestPlugin(String id) {
      this(id, null);
    }

    private TestPlugin(String id, Supplier<PluginInstance> configure) {
      descriptor = new PluginDescriptor(id, "Plugin " + id, "1.0");
      if (configure != null) {
        this.configure = configure;
      }
    }

    @Override
    public PluginDescriptor descriptor() {
      return descriptor;
    }

    @Override
    public PluginConfigSchema configurationSchema() {
      return schema;
    }

    @Override
    public PluginAuthSpec authenticationSpec() {
      return new PluginAuthSpec.None();
    }

    @Override
    public PluginInstance configure(PluginConfig config, PluginContext context) {
      receivedConfig = config;
      if (configureError != null) {
        throw configureError;
      }
      if (configureRuntime != null) {
        throw configureRuntime;
      }
      return configure.get();
    }
  }

  private static final class RecordingInstance implements PluginInstance {

    private final List<PluginTool> tools;
    private final List<String> closeOrder;
    private final String label;
    private RuntimeException contributionsFailure;
    private RuntimeException closeRuntime;
    private Error closeError;
    private int closeCount;

    private RecordingInstance(List<PluginTool> tools) {
      this(tools, null, null);
    }

    private RecordingInstance(List<PluginTool> tools, List<String> closeOrder, String label) {
      this.tools = tools;
      this.closeOrder = closeOrder;
      this.label = label;
    }

    @Override
    public <T> List<T> contributions(Class<T> type) {
      if (contributionsFailure != null) {
        throw contributionsFailure;
      }
      return PluginInstance.contributionsOf(type, tools);
    }

    @Override
    public void close() {
      closeCount++;
      if (closeOrder != null) {
        closeOrder.add(label);
      }
      if (closeError != null) {
        throw closeError;
      }
      if (closeRuntime != null) {
        throw closeRuntime;
      }
    }
  }
}
