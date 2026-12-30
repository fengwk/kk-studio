package fun.fengwk.kkstudio.platform.daemon.protocol;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** Runtime snapshot, foundation configuration, and host structure validation contracts. */
class ControlProtocolValidatorSnapshotTest {

  private static Envelope environmentConfig(DaemonConfiguration config) {
    return Envelope.newBuilder()
        .setMessageType(MessageType.ENVIRONMENT_CONFIG)
        .setEnvironmentId(ControlProtocolFixtures.ENVIRONMENT_ID)
        .setEnvironmentConfig(EnvironmentConfig.newBuilder().setVersion(1).setConfig(config))
        .build();
  }

  private static Envelope runtimeStatus(RuntimeStatus status) {
    return Envelope.newBuilder()
        .setMessageType(MessageType.RUNTIME_STATUS)
        .setEnvironmentId(ControlProtocolFixtures.ENVIRONMENT_ID)
        .setRuntimeStatus(status)
        .build();
  }

  private static RuntimeBody.Builder body() {
    return RuntimeBody.newBuilder().setDaemonVersion("1.2.3");
  }

  private static RuntimeSnapshot.Builder snapshot() {
    return RuntimeSnapshot.newBuilder().setRevision(1).setStatus(body());
  }

  private static RuntimeSnapshot.Builder withConfiguration(
      ConfigurationStatus.Builder configuration) {
    return RuntimeSnapshot.newBuilder()
        .setRevision(1)
        .setStatus(
            RuntimeBody.newBuilder().setDaemonVersion("1.2.3").setConfiguration(configuration));
  }

  @Test
  void distinguishesMissingAndZeroRevision() {
    var status = RuntimeStatus.newBuilder().setRuntimeStatus(snapshot());
    assertDoesNotThrow(() -> ControlProtocolCodec.encodeBinary(runtimeStatus(status.build())));
    status.getRuntimeStatusBuilder().clearRevision();
    var missing =
        assertThrows(
            ControlProtocolException.class,
            () -> ControlProtocolCodec.encodeBinary(runtimeStatus(status.build())));
    assertTrue(missing.getMessage().startsWith("runtimeStatus.revision is required"));
    status.getRuntimeStatusBuilder().setRevision(0);
    var zero =
        assertThrows(
            ControlProtocolException.class,
            () -> ControlProtocolCodec.encodeBinary(runtimeStatus(status.build())));
    assertTrue(zero.getMessage().startsWith("runtimeStatus.revision must be present and in 1.."));
  }

  @Test
  void validatesFoundationBashAndProxyOnly() {
    DaemonConfiguration valid =
        DaemonConfiguration.newBuilder()
            .setBashExecutable("/usr/bin/bash")
            .setProxyUrl("http://127.0.0.1:7890")
            .build();
    assertDoesNotThrow(() -> ControlProtocolCodec.encodeBinary(environmentConfig(valid)));

    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                environmentConfig(
                    DaemonConfiguration.newBuilder().setBashExecutable("  ").build())));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                environmentConfig(
                    DaemonConfiguration.newBuilder()
                        .setProxyUrl("https://127.0.0.1:7890")
                        .build())));
  }

  @Test
  void proxyLimitMatchesForConfigurationAndSnapshot() {
    String prefix = "http://";
    String suffix = ":8080";
    String host =
        "a"
            .repeat(
                ControlProtocolValidator.MAX_CONFIG_URL_CHARS - prefix.length() - suffix.length());
    String atLimit = prefix + host + suffix;
    String overLimit = prefix + host + "a" + suffix;
    assertDoesNotThrow(
        () ->
            ControlProtocolValidator.validate(
                environmentConfig(DaemonConfiguration.newBuilder().setProxyUrl(atLimit).build())));
    assertDoesNotThrow(() -> ControlProtocolValidator.validate(proxyStatus(atLimit)));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolValidator.validate(
                environmentConfig(
                    DaemonConfiguration.newBuilder().setProxyUrl(overLimit).build())));
    assertThrows(
        ControlProtocolException.class,
        () -> ControlProtocolValidator.validate(proxyStatus(overLimit)));
  }

  private static Envelope proxyStatus(String url) {
    return runtimeStatus(
        RuntimeStatus.newBuilder()
            .setRuntimeStatus(
                withConfiguration(
                    ConfigurationStatus.newBuilder().setAppliedVersion(1).setProxyUrl(url)))
            .build());
  }

  @Test
  void acceptsAppliedVersionWithProxyAndStructuredError() {
    assertDoesNotThrow(
        () ->
            ControlProtocolCodec.encodeBinary(
                runtimeStatus(
                    RuntimeStatus.newBuilder()
                        .setRuntimeStatus(
                            withConfiguration(
                                ConfigurationStatus.newBuilder()
                                    .setAppliedVersion(2)
                                    .setProxyUrl("http://127.0.0.1:7890")
                                    .setError(
                                        ConfigurationError.newBuilder()
                                            .setVersion(2)
                                            .setCode("PROXY_UNREACHABLE")
                                            .setField("proxyUrl"))))
                        .build())));
  }

  @Test
  void rejectsProxyWithoutAppliedVersion() {
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                runtimeStatus(
                    RuntimeStatus.newBuilder()
                        .setRuntimeStatus(
                            withConfiguration(
                                ConfigurationStatus.newBuilder()
                                    .setProxyUrl("http://127.0.0.1:7890")))
                        .build())));
  }

  @Test
  void rejectsConfigurationErrorWithUnstableCodeOrControlField() {
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                runtimeStatus(
                    RuntimeStatus.newBuilder()
                        .setRuntimeStatus(
                            withConfiguration(
                                ConfigurationStatus.newBuilder()
                                    .setError(
                                        ConfigurationError.newBuilder()
                                            .setVersion(1)
                                            .setCode("bad-code"))))
                        .build())));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                runtimeStatus(
                    RuntimeStatus.newBuilder()
                        .setRuntimeStatus(
                            withConfiguration(
                                ConfigurationStatus.newBuilder()
                                    .setError(
                                        ConfigurationError.newBuilder()
                                            .setVersion(1)
                                            .setCode("OK")
                                            .setField("a\tb"))))
                        .build())));
  }

  @Test
  void rejectsUpdateProgressWithTotalBelowDownloaded() {
    RuntimeSnapshot invalid =
        snapshot()
            .setStatus(
                body()
                    .setUpdate(
                        UpdateProgress.newBuilder()
                            .setTargetVersion("1.2.3")
                            .setDownloadedBytes(10)
                            .setTotalBytes(5)))
            .build();
    ControlProtocolException error =
        assertThrows(
            ControlProtocolException.class,
            () ->
                ControlProtocolCodec.encodeBinary(
                    runtimeStatus(RuntimeStatus.newBuilder().setRuntimeStatus(invalid).build())));
    assertTrue(error.getMessage().contains("status.update.totalBytes"), error.getMessage());
  }

  @Test
  void acceptsEmptySettings() {
    assertDoesNotThrow(
        () ->
            ControlProtocolCodec.encodeBinary(
                Envelope.newBuilder()
                    .setMessageType(MessageType.SETTINGS)
                    .setEnvironmentId(ControlProtocolFixtures.ENVIRONMENT_ID)
                    .setSettings(Settings.getDefaultInstance())
                    .build()));
  }

  @Test
  void rejectsReadyAndHeartbeatWithoutRequiredParts() {
    Ready full = ReadinessFixtures.ready();
    assertThrows(
        ControlProtocolException.class, () -> encodeReady(full.toBuilder().clearHostInfo()));
    assertThrows(
        ControlProtocolException.class, () -> encodeReady(full.toBuilder().clearRuntimeStatus()));
    assertThrows(
        ControlProtocolException.class,
        () ->
            encodeReady(
                full.toBuilder()
                    .setRuntimeStatus(
                        full.getRuntimeStatus().toBuilder()
                            .setStatus(RuntimeBody.newBuilder().setDaemonVersion("1.2.3")))));
    assertThrows(
        ControlProtocolException.class,
        () ->
            encodeReady(
                full.toBuilder()
                    .setRuntimeStatus(
                        full.getRuntimeStatus().toBuilder()
                            .setStatus(
                                RuntimeBody.newBuilder()
                                    .setDaemonVersion("1.2.3")
                                    .setConfiguration(ConfigurationStatus.getDefaultInstance())))));
    assertThrows(
        ControlProtocolException.class,
        () ->
            encodeReady(
                full.toBuilder()
                    .setRuntimeStatus(
                        full.getRuntimeStatus().toBuilder()
                            .setStatus(RuntimeBody.newBuilder().setDaemonVersion("9.9.9")))));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                Envelope.newBuilder()
                    .setMessageType(MessageType.HEARTBEAT)
                    .setEnvironmentId(ControlProtocolFixtures.ENVIRONMENT_ID)
                    .setHeartbeat(Heartbeat.getDefaultInstance())
                    .build()));
  }

  @Test
  void rejectsHostInfoWithoutSystemAndInvalidTimezone() {
    Ready full = ReadinessFixtures.ready();
    HostInfo host = full.getHostInfo();
    assertThrows(
        ControlProtocolException.class,
        () ->
            encodeReady(
                full.toBuilder()
                    .setHostInfo(
                        host.toBuilder()
                            .setOperatingSystem(OperatingSystem.OPERATING_SYSTEM_UNSPECIFIED))));
    assertThrows(
        ControlProtocolException.class,
        () ->
            encodeReady(
                full.toBuilder()
                    .setHostInfo(
                        host.toBuilder().setArchitecture(Architecture.ARCHITECTURE_UNSPECIFIED))));
    assertThrows(
        ControlProtocolException.class,
        () -> encodeReady(full.toBuilder().setHostInfo(host.toBuilder().setTimeZone("Not/AZone"))));
    assertThrows(
        ControlProtocolException.class,
        () -> encodeReady(full.toBuilder().setHostInfo(host.toBuilder().setUserName(" padded "))));
  }

  @Test
  void rejectsBlankHostIdentityStringsWhenPresent() {
    Ready full = ReadinessFixtures.ready();
    HostInfo host = full.getHostInfo();
    assertThrows(
        ControlProtocolException.class,
        () -> encodeReady(full.toBuilder().setHostInfo(host.toBuilder().setUserName(""))));
    assertThrows(
        ControlProtocolException.class,
        () -> encodeReady(full.toBuilder().setHostInfo(host.toBuilder().setHomeDirectory(" "))));
    assertThrows(
        ControlProtocolException.class,
        () -> encodeReady(full.toBuilder().setHostInfo(host.toBuilder().setTempDirectory(""))));
  }

  @Test
  void rejectsExpectedFileOutsideEditAndWriteOrWithoutSha() throws Exception {
    Envelope edit = ControlProtocolCodec.decodeBinary(ControlProtocolFixtures.golden("invoke.bin"));
    Invoke invoke = edit.getInvoke();
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                edit.toBuilder()
                    .setInvoke(
                        invoke.toBuilder()
                            .setCapabilityId("fs.read")
                            .setExpectedFile(
                                ExpectedFile.newBuilder()
                                    .setPath("/tmp/a")
                                    .setSha256("a".repeat(64))))
                    .build()));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                edit.toBuilder()
                    .setInvoke(
                        invoke.toBuilder()
                            .setCapabilityId("fs.edit")
                            .setExpectedFile(ExpectedFile.newBuilder().setPath("/tmp/a")))
                    .build()));
  }

  private static void encodeReady(Ready.Builder ready) {
    ControlProtocolCodec.encodeBinary(
        Envelope.newBuilder()
            .setMessageType(MessageType.READY)
            .setEnvironmentId(ControlProtocolFixtures.ENVIRONMENT_ID)
            .setReady(ready)
            .build());
  }

  /** Valid READY baseline; other cases change only the field under test. */
  private static final class ReadinessFixtures {

    private static Ready ready() {
      RuntimeSnapshot snapshot =
          RuntimeSnapshot.newBuilder()
              .setRevision(1)
              .setStatus(
                  RuntimeBody.newBuilder()
                      .setDaemonVersion("1.2.3")
                      .setConfiguration(ConfigurationStatus.newBuilder().setAppliedVersion(0)))
              .build();
      return Ready.newBuilder()
          .setDaemonVersion("1.2.3")
          .setHostInfo(
              HostInfo.newBuilder()
                  .setOperatingSystem(OperatingSystem.LINUX)
                  .setArchitecture(Architecture.AMD64)
                  .setTimeZone("Asia/Shanghai")
                  .setUserName("daemon")
                  .setHomeDirectory("/opt/daemon-home")
                  .setTempDirectory("/tmp"))
          .setRuntimeStatus(snapshot)
          .build();
    }
  }
}
