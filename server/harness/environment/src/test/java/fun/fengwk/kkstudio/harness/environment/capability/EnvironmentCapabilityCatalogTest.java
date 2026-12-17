package fun.fengwk.kkstudio.harness.environment.capability;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.schema.InputSchema;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/** 固定 atomic capability ID 与 descriptor 顺序的契约测试。 */
class EnvironmentCapabilityCatalogTest {

  /** 能力 ID 必须按 wire/执行契约固定顺序出现且全局唯一。 */
  @Test
  void exposesStableIdsInFixedOrder() {
    List<EnvironmentCapabilityId> expected =
        List.of(
            EnvironmentCapabilityIds.FS_READ,
            EnvironmentCapabilityIds.FS_WRITE,
            EnvironmentCapabilityIds.FS_EDIT,
            EnvironmentCapabilityIds.FS_EDIT_PREVIEW,
            EnvironmentCapabilityIds.FS_WRITE_PREVIEW,
            EnvironmentCapabilityIds.PROCESS_EXEC,
            EnvironmentCapabilityIds.FS_GREP,
            EnvironmentCapabilityIds.FS_FIND_FILES,
            EnvironmentCapabilityIds.LSP_GOTO_DEFINITION,
            EnvironmentCapabilityIds.LSP_WORKSPACE_SYMBOLS,
            EnvironmentCapabilityIds.LSP_JAVA_DECOMPILE,
            EnvironmentCapabilityIds.AGENT_CONTEXT,
            EnvironmentCapabilityIds.HOST_DIRECTORIES);

    assertEquals(
        List.of(
            "fs.read",
            "fs.write",
            "fs.edit",
            "fs.edit.preview",
            "fs.write.preview",
            "process.exec",
            "fs.grep",
            "fs.find-files",
            "lsp.goto-definition",
            "lsp.workspace-symbols",
            "lsp.java-decompile",
            "agent.context",
            "host.directories"),
        expected.stream().map(EnvironmentCapabilityId::value).toList());
    assertEquals(
        expected,
        EnvironmentCapabilityCatalog.descriptors().stream()
            .map(EnvironmentCapabilityDescriptor::id)
            .toList());
    assertEquals(
        expected.size(),
        EnvironmentCapabilityCatalog.descriptors().stream()
            .map(EnvironmentCapabilityDescriptor::id)
            .distinct()
            .count());
    assertEquals(
        expected.size(), EnvironmentCapabilityCatalog.descriptors().stream().distinct().count());
    // Schema 是参数必填性的唯一事实源；只有无目标 path 的进程执行始终需要 workdir。
    assertEquals(
        List.of(EnvironmentCapabilityIds.PROCESS_EXEC),
        EnvironmentCapabilityCatalog.descriptors().stream()
            .filter(descriptor -> descriptor.inputSchema().required().contains("workdir"))
            .map(EnvironmentCapabilityDescriptor::id)
            .toList());
    assertFalse(
        EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.FS_READ)
            .inputSchema()
            .required()
            .contains("workdir"));
    assertEquals(
        Set.of("path"),
        EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.FS_READ)
            .inputSchema()
            .required());
    assertEquals(
        Set.of("path", "content"),
        EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.FS_WRITE)
            .inputSchema()
            .required());
    assertEquals(
        Set.of("path", "edits"),
        EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.FS_EDIT)
            .inputSchema()
            .required());
    assertEquals(
        EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.FS_EDIT).inputSchema(),
        EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.FS_EDIT_PREVIEW)
            .inputSchema());
    assertEquals(
        EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.FS_WRITE)
            .inputSchema()
            .required(),
        EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.FS_WRITE_PREVIEW)
            .inputSchema()
            .required());
    assertEquals(
        Set.of("path", "pattern"),
        EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.FS_GREP)
            .inputSchema()
            .required());
    assertEquals(
        Set.of("path", "glob"),
        EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.FS_FIND_FILES)
            .inputSchema()
            .required());
    assertEquals(
        Set.of("path", "line"),
        EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.LSP_GOTO_DEFINITION)
            .inputSchema()
            .required());
    assertEquals(
        Set.of("path", "query"),
        EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.LSP_WORKSPACE_SYMBOLS)
            .inputSchema()
            .required());
    assertEquals(
        Set.of("path", "target"),
        EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.LSP_JAVA_DECOMPILE)
            .inputSchema()
            .required());
    assertEquals(
        Set.of("command", "workdir"),
        EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.PROCESS_EXEC)
            .inputSchema()
            .required());
    assertEquals(
        Set.of("cwd", "skillNames", "builtinAgentsMdPaths"),
        EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.AGENT_CONTEXT)
            .inputSchema()
            .required());
    List<EnvironmentCapabilityId> fileAndLspCapabilities =
        List.of(
            EnvironmentCapabilityIds.FS_READ,
            EnvironmentCapabilityIds.FS_WRITE,
            EnvironmentCapabilityIds.FS_EDIT,
            EnvironmentCapabilityIds.FS_GREP,
            EnvironmentCapabilityIds.FS_FIND_FILES,
            EnvironmentCapabilityIds.LSP_GOTO_DEFINITION,
            EnvironmentCapabilityIds.LSP_WORKSPACE_SYMBOLS,
            EnvironmentCapabilityIds.LSP_JAVA_DECOMPILE);
    for (EnvironmentCapabilityId id : fileAndLspCapabilities) {
      EnvironmentCapabilityDescriptor descriptor = EnvironmentCapabilityCatalog.require(id);
      assertFalse(
          descriptor.inputSchema().properties().containsKey("workdir"),
          id.value() + " must not declare workdir in properties");
      assertFalse(
          descriptor.inputSchema().required().contains("workdir"),
          id.value() + " must not declare workdir in required");
    }
  }

  /** descriptor 是 execution 的唯一事实源；require 返回注册实例，未知 id 立即拒绝。 */
  @Test
  void rejectsUnknownDescriptorIds() {
    assertEquals(
        EnvironmentCapabilityIds.FS_READ,
        EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.FS_READ).id());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            EnvironmentCapabilityCatalog.require(
                new EnvironmentCapabilityId("unknown.capability")));
  }

  /** 所有能力都有正超时、可执行 schema 且不接受额外属性。 */
  @Test
  void everyCapabilityHasAPositiveDeadlineAndExecutableSchema() {
    for (EnvironmentCapabilityDescriptor descriptor : EnvironmentCapabilityCatalog.descriptors()) {
      String id = descriptor.id().value();
      InputSchema schema = descriptor.inputSchema();
      assertFalse(schema.additionalProperties(), id);
      assertFalse(schema.properties().isEmpty(), id);
      assertFalse(descriptor.defaultTimeout().isZero(), id);
      assertFalse(descriptor.defaultTimeout().isNegative(), id);
    }
  }

  /** find 只接受 glob；旧键存在时不得退化为没有文件筛选的调用。 */
  @Test
  void findRequiresGlobAndRejectsPattern() {
    EnvironmentCapabilityDescriptor find =
        EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.FS_FIND_FILES);
    new EnvironmentCapabilityCall("call-ok", "{\"path\":\"/app\",\"glob\":\"src/*.ts\"}")
        .validateFor(find);
    IllegalArgumentException missing =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                new EnvironmentCapabilityCall("call-bad", "{\"path\":\"/app\"}").validateFor(find));
    assertTrue(missing.getMessage().contains("glob is required"), missing.getMessage());
    IllegalArgumentException unknown =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                new EnvironmentCapabilityCall(
                        "call-bad", "{\"path\":\"/app\",\"glob\":\"*.ts\",\"pattern\":\"*.txt\"}")
                    .validateFor(find));
    assertTrue(unknown.getMessage().contains("pattern is not allowed"), unknown.getMessage());
  }

  /** process.exec 缺少必填 workdir 时在 Capability 调用参数校验边界抛出异常。 */
  @Test
  void processExecRequiresWorkdirAtValidationBoundary() {
    EnvironmentCapabilityDescriptor processExec =
        EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.PROCESS_EXEC);
    EnvironmentCapabilityCall callWithoutWorkdir =
        new EnvironmentCapabilityCall("c1", "{\"command\":\"echo hi\"}");
    IllegalArgumentException error =
        assertThrows(
            IllegalArgumentException.class, () -> callWithoutWorkdir.validateFor(processExec));
    assertTrue(error.getMessage().contains("workdir is required"), error.getMessage());
  }

  /** 文件与 LSP 能力不接受 workdir；携带 workdir 时在调用参数校验边界抛出异常。 */
  @Test
  void fileAndLspCapabilitiesRejectWorkdirAtValidationBoundary() {
    List<EnvironmentCapabilityId> fileAndLspCapabilities =
        List.of(
            EnvironmentCapabilityIds.FS_READ,
            EnvironmentCapabilityIds.FS_WRITE,
            EnvironmentCapabilityIds.FS_EDIT,
            EnvironmentCapabilityIds.FS_EDIT_PREVIEW,
            EnvironmentCapabilityIds.FS_WRITE_PREVIEW,
            EnvironmentCapabilityIds.FS_GREP,
            EnvironmentCapabilityIds.FS_FIND_FILES,
            EnvironmentCapabilityIds.LSP_GOTO_DEFINITION,
            EnvironmentCapabilityIds.LSP_WORKSPACE_SYMBOLS,
            EnvironmentCapabilityIds.LSP_JAVA_DECOMPILE);
    for (EnvironmentCapabilityId id : fileAndLspCapabilities) {
      EnvironmentCapabilityDescriptor descriptor = EnvironmentCapabilityCatalog.require(id);
      String validArgs =
          switch (id.value()) {
            case "fs.read" -> "{\"path\":\"/app/file.txt\"}";
            case "fs.write",
                "fs.write.preview" -> "{\"path\":\"/app/file.txt\",\"content\":\"hello\"}";
            case "fs.edit",
                "fs.edit.preview" -> "{\"path\":\"/app/file.txt\",\"edits\":[{\"old_string\":\"a\",\"new_string\":\"b\"}]}";
            case "fs.grep" -> "{\"pattern\":\"foo\",\"path\":\"/app\"}";
            case "fs.find-files" -> "{\"glob\":\"*.java\",\"path\":\"/app\"}";
            case "lsp.goto-definition" -> "{\"path\":\"/app/file.ts\",\"line\":1}";
            case "lsp.workspace-symbols" -> "{\"path\":\"/app/file.ts\",\"query\":\"sym\"}";
            case "lsp.java-decompile" -> "{\"path\":\"/app/A.java\",\"target\":\"cls\"}";
            default -> throw new AssertionError("unexpected id: " + id);
          };
      new EnvironmentCapabilityCall("call-ok", validArgs).validateFor(descriptor);

      String withWorkdir = validArgs.replaceFirst("\\{", "{\"workdir\":\"/tmp\",");
      IllegalArgumentException error =
          assertThrows(
              IllegalArgumentException.class,
              () -> new EnvironmentCapabilityCall("call-bad", withWorkdir).validateFor(descriptor),
              id.value() + " should reject workdir");
      assertTrue(error.getMessage().contains("workdir is not allowed"), error.getMessage());
    }
  }

  /** 测试意图：验证全量 capability 的默认超时契约。 */
  @Test
  void enforcesStandardDefaultTimeouts() {
    assertEquals(
        Duration.ofSeconds(60),
        EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.FS_READ).defaultTimeout());
    assertEquals(
        Duration.ofSeconds(60),
        EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.FS_WRITE).defaultTimeout());
    assertEquals(
        Duration.ofSeconds(60),
        EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.FS_EDIT).defaultTimeout());
    assertEquals(
        Duration.ofSeconds(60),
        EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.FS_EDIT_PREVIEW)
            .defaultTimeout());
    assertEquals(
        Duration.ofSeconds(60),
        EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.FS_WRITE_PREVIEW)
            .defaultTimeout());
    assertEquals(
        Duration.ofSeconds(300),
        EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.PROCESS_EXEC)
            .defaultTimeout());
    assertEquals(
        Duration.ofSeconds(15),
        EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.FS_GREP).defaultTimeout());
    assertEquals(
        Duration.ofSeconds(15),
        EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.FS_FIND_FILES)
            .defaultTimeout());
    assertEquals(
        Duration.ofSeconds(180),
        EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.LSP_GOTO_DEFINITION)
            .defaultTimeout());
    assertEquals(
        Duration.ofSeconds(180),
        EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.LSP_WORKSPACE_SYMBOLS)
            .defaultTimeout());
    assertEquals(
        Duration.ofSeconds(180),
        EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.LSP_JAVA_DECOMPILE)
            .defaultTimeout());
  }

  /** 测试意图：验证 grep 与 find 的 schema 文案如实说明默认超时为 15 秒。 */
  @Test
  void grepAndFindSchemasDocumentFifteenSecondDefaultTimeout() {
    String grepDescription =
        EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.FS_GREP)
            .inputSchema()
            .properties()
            .get("timeout_seconds")
            .description();
    assertTrue(grepDescription.contains("Defaults to 15."), grepDescription);

    String findDescription =
        EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.FS_FIND_FILES)
            .inputSchema()
            .properties()
            .get("timeout_seconds")
            .description();
    assertTrue(findDescription.contains("Defaults to 15."), findDescription);
  }

  /** 测试意图：验证 Java classpath 中的每份 schema 与 Daemon 声明逐字节一致。 */
  @Test
  void javaSchemasMirrorGoCapabilitySchemas() throws IOException {
    Path goCapabilitiesDir =
        findProjectRootDir().resolve("environment/internal/capability/schemas");
    Set<String> goSchemaNames = new TreeSet<>();
    try (var files = Files.list(goCapabilitiesDir)) {
      files
          .filter(Files::isRegularFile)
          .map(path -> path.getFileName().toString())
          .filter(name -> name.endsWith(".schema.json"))
          .forEach(goSchemaNames::add);
    }
    Path javaCapabilitiesDir =
        findProjectRootDir()
            .resolve(
                "server/harness/environment/src/main/resources/fun/fengwk/kkstudio/harness/environment/capability/schemas");
    Set<String> javaSchemaNames = new TreeSet<>();
    try (var files = Files.list(javaCapabilitiesDir)) {
      files
          .filter(Files::isRegularFile)
          .map(path -> path.getFileName().toString())
          .filter(name -> name.endsWith(".schema.json"))
          .forEach(javaSchemaNames::add);
    }
    assertEquals(goSchemaNames, javaSchemaNames, "Java and Go schema inventories must match");

    for (String fileName : goSchemaNames) {
      Path goSchemaPath = goCapabilitiesDir.resolve(fileName);
      String javaSchemaResource =
          "/fun/fengwk/kkstudio/harness/environment/capability/schemas/" + fileName;
      try (InputStream input =
          EnvironmentCapabilityCatalog.class.getResourceAsStream(javaSchemaResource)) {
        assertNotNull(input, "missing Java schema resource: " + javaSchemaResource);
        assertArrayEquals(
            Files.readAllBytes(goSchemaPath),
            input.readAllBytes(),
            "Java and Go schemas must match byte-for-byte for " + fileName);
      }
    }
  }

  /** 测试意图：schema 资源缺失时 catalog 必须显式失败，不能静默接受空 schema。 */
  @Test
  void missingSchemaResourceFailsFast() throws Exception {
    Method loadText =
        EnvironmentCapabilityCatalog.class.getDeclaredMethod("loadText", String.class);
    loadText.setAccessible(true);

    InvocationTargetException failure =
        assertThrows(
            InvocationTargetException.class,
            () -> loadText.invoke(null, "missing-capability.schema.json"));

    assertTrue(failure.getCause() instanceof IllegalStateException);
    assertTrue(failure.getCause().getMessage().contains("missing Environment capability schema"));
  }

  private static Path findProjectRootDir() {
    Path current = Path.of("").toAbsolutePath();
    while (current != null) {
      if (Files.isDirectory(current.resolve("environment/internal/capability/schemas"))) {
        return current;
      }
      current = current.getParent();
    }
    throw new IllegalStateException(
        "cannot find project root containing environment/internal/capability/schemas");
  }
}
