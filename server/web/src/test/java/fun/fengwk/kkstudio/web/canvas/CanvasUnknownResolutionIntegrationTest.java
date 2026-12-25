package fun.fengwk.kkstudio.web.canvas;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

import fun.fengwk.kkstudio.canvas.CanvasCommand;
import fun.fengwk.kkstudio.canvas.CanvasCommandResult;
import fun.fengwk.kkstudio.canvas.CanvasConflict;
import fun.fengwk.kkstudio.canvas.CanvasFunction;
import fun.fengwk.kkstudio.canvas.CanvasFunctionResourcePin;
import fun.fengwk.kkstudio.canvas.CanvasFunctionRun;
import fun.fengwk.kkstudio.canvas.CanvasFunctionRunStatus;
import fun.fengwk.kkstudio.canvas.CanvasFunctionUnknownResolution;
import fun.fengwk.kkstudio.canvas.CanvasFunctionVersion;
import fun.fengwk.kkstudio.canvas.CanvasResourceInput;
import fun.fengwk.kkstudio.canvas.CanvasTransform;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionAdapter;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionCatalog;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionDefinition;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionExecutionContext;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionFrozenRun;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionReferencePolicy;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionSubmission;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionSubmitState;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionUnknownException;
import fun.fengwk.kkstudio.canvas.function.CanvasJson;
import fun.fengwk.kkstudio.canvas.function.CanvasResourceKind;
import fun.fengwk.kkstudio.canvas.infra.function.CanvasFunctionService;
import fun.fengwk.kkstudio.canvas.infra.function.CanvasFunctionWorker;
import fun.fengwk.kkstudio.canvas.infra.postgresql.CanvasCommandService;
import fun.fengwk.kkstudio.canvas.infra.postgresql.CanvasFunctionRunStateCodec;
import fun.fengwk.kkstudio.canvas.infra.postgresql.CanvasFunctionWorkStore;
import fun.fengwk.kkstudio.canvas.infra.postgresql.PostgresqlCanvasFunctionResourcePinRepository;
import fun.fengwk.kkstudio.canvas.infra.postgresql.PostgresqlCanvasResourceRepository;
import fun.fengwk.kkstudio.canvas.infra.postgresql.PostgresqlCanvasStore;
import fun.fengwk.kkstudio.chatspace.ChatSpaceCanvases;
import fun.fengwk.kkstudio.chatspace.ChatSpaceService;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.dto.StudioRole;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.Role;
import fun.fengwk.kkstudio.web.WebPostgresTestSupport;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Real ChatSpace membership, account revocation and Canvas transactions against PostgreSQL. */
@Import(CanvasUnknownResolutionIntegrationTest.AdapterConfiguration.class)
@ExtendWith(OutputCaptureExtension.class)
@Timeout(30)
class CanvasUnknownResolutionIntegrationTest extends WebPostgresTestSupport {

  private static final String VERIFICATION = "Verified the original external task";
  private static final CanvasFunctionDefinition DEFINITION =
      CanvasFunctionDefinition.of(
          "test-unknown-text",
          "Unknown result fixture",
          CanvasJson.parseObject(
              """
              {"type":"object","properties":{"prompt":{"type":"string"}},"additionalProperties":false}
              """),
          CanvasResourceKind.TEXT,
          new CanvasFunctionReferencePolicy(Set.of(CanvasResourceKind.IMAGE), 0, Map.of()));
  private static final CanvasFunction FUNCTION =
      new CanvasFunction(DEFINITION.name(), CanvasJson.parseObject("{}"));

  @Autowired private StudioAccountService accounts;
  @Autowired private ChatSpaceService spaces;
  @Autowired private ChatSpaceCanvases canvases;
  @Autowired private CanvasCommandService commands;
  @Autowired private CanvasFunctionService functions;
  @Autowired private CanvasFunctionWorker worker;
  @Autowired private CanvasFunctionWorkStore work;
  @Autowired private CanvasFunctionRunStateCodec codec;
  @Autowired private PostgresqlCanvasStore canvasStore;
  @Autowired private PostgresqlCanvasFunctionResourcePinRepository pins;
  @Autowired private PostgresqlCanvasResourceRepository resources;
  @Autowired private DelayedResultAdapter adapter;

  private StudioPrincipal owner;
  private StudioPrincipal actor;
  private StudioPrincipal editor;
  private UUID spaceId;
  private UUID canvasId;
  private UUID nodeId;
  private UUID originalResourceId;
  private String requestId;

  @BeforeEach
  void createPlacedFunction() {
    owner = createUser("unknown-owner");
    actor = createUser("unknown-actor");
    editor = createUser("unknown-editor");
    spaceId = spaces.create(owner.userId(), "Unknown run recovery").id();
    spaces.putMember(owner.userId(), spaceId, actor.userId(), Role.MEMBER);
    spaces.putMember(owner.userId(), spaceId, editor.userId(), Role.MEMBER);
    canvasId =
        canvases
            .create(
                owner.userId(),
                spaceId,
                UUID.randomUUID(),
                new ChatSpaceCanvases.CreateRequest(null, "Report", 0))
            .canvasId();
    nodeId = UUID.randomUUID();
    requestId = UUID.randomUUID().toString();
    assertInstanceOf(
        CanvasCommandResult.Accepted.class,
        apply(
            new CanvasCommand.CreateNode(
                nodeId,
                "Report",
                new CanvasTransform(0, 0, 100, 100),
                List.of(new CanvasResourceInput.Text("previous.txt", "Existing output"))),
            new CanvasCommand.SetNodeFunction(nodeId, null, FUNCTION)));
    originalResourceId = resources.findByCanvasId(canvasId).getFirst().id();
  }

  /**
   * Real revocation leaves a submitted Run and its unpublished output awaiting verification. The
   * old implementation rejects the editor's terminal decision with “only the FunctionRun actor can
   * change its execution”, leaving both the pin and editing/deletion blocked.
   */
  @ParameterizedTest
  @CsvSource({"REMOVE_MEMBER, FAILED", "DISABLE_ACCOUNT, CANCELLED"})
  void editorSettlesAfterActorLosesAccess(
      Revocation revocation, CanvasFunctionUnknownResolution decision, CapturedOutput output)
      throws Exception {
    UUID target = submitAndReachUnknown(revocation);
    assertRetainedOutput(functions.get(canvasId, nodeId), target);
    var editedFunction =
        new CanvasFunction(DEFINITION.name(), CanvasJson.parseObject("{\"prompt\":\"Updated\"}"));
    var edit = new CanvasCommand.SetNodeFunction(nodeId, FUNCTION, editedFunction);
    var blockedEdit = assertInstanceOf(CanvasCommandResult.Conflicted.class, apply(edit));
    assertInstanceOf(CanvasConflict.NodeRunning.class, blockedEdit.conflicts().getFirst());
    assertEquals(
        "EXECUTION_NOT_SETTLED", assertThrows(DomainException.class, this::deleteCanvas).reason());
    assertResolutionDenied(actor, decision, "RESOURCE_NOT_FOUND");
    assertResolutionDenied(createUser("unknown-outsider"), decision, "RESOURCE_NOT_FOUND");
    assertResolutionDenied(editor, CanvasFunctionUnknownResolution.RESUME, "FUNCTION_RUN_CONFLICT");

    CanvasFunctionRun settled = resolve(editor, decision);
    assertEquals(CanvasFunctionRunStatus.valueOf(decision.name()), settled.status());
    assertEquals(actor.userId(), settled.actorUserId());
    assertEquals(VERIFICATION, settled.error());
    assertTrue(
        output
            .getOut()
            .contains(
                "actorId="
                    + actor.userId()
                    + " resolverId="
                    + editor.userId()
                    + " resolution="
                    + decision));
    assertTrue(pins.findByRun(canvasId, nodeId, settled.requestId()).isEmpty());
    assertTrue(resources.findById(canvasId, target).isEmpty());
    assertEquals(
        nodeId, resources.findById(canvasId, originalResourceId).orElseThrow().ownerNodeId());
    assertTrue(work.claimNext(Duration.ofMinutes(1), UUID.randomUUID()).isEmpty());
    assertEquals(1, adapter.result.submissions.get());
    assertEquals(0, adapter.result.cancellations.get());

    assertInstanceOf(CanvasCommandResult.Accepted.class, apply(edit));
    assertEquals(editedFunction, canvasStore.findNode(canvasId, nodeId).orElseThrow().function());
    assertInstanceOf(
        CanvasCommandResult.Accepted.class,
        apply(new CanvasCommand.DeleteNode(nodeId, List.of(originalResourceId), editedFunction)));
    assertTrue(canvasStore.findNode(canvasId, nodeId).isEmpty());
    deleteCanvas();
    assertTrue(canvasStore.findDocument(canvasId).isEmpty());
  }

  /** Preserve the actor's exclusive right to settle while both members have access. */
  @Test
  void editorCannotSettleWhileActorStillHasAccess() throws Exception {
    UUID target = submitAndReachUnknown(Revocation.NONE);
    CanvasFunctionRun unknown = functions.get(canvasId, nodeId);
    assertRetainedOutput(unknown, target);
    assertResolutionDenied(editor, CanvasFunctionUnknownResolution.FAILED, "FUNCTION_RUN_CONFLICT");
    assertResolutionDenied(
        editor, CanvasFunctionUnknownResolution.CANCELLED, "FUNCTION_RUN_CONFLICT");
    assertEquals(unknown, functions.get(canvasId, nodeId));
    assertRetainedOutput(unknown, target);
    assertEquals(
        CanvasFunctionRunStatus.FAILED,
        resolve(actor, CanvasFunctionUnknownResolution.FAILED).status());
  }

  private UUID submitAndReachUnknown(Revocation revocation) throws Exception {
    PendingResult result = new PendingResult();
    adapter.result = result;
    functions.start(
        canvasId,
        nodeId,
        requestId,
        new CanvasFunctionVersion(CanvasFunctionCatalog.definitionFingerprint(DEFINITION)),
        actor);
    var claim = work.claimNext(Duration.ofMinutes(1), UUID.randomUUID()).orElseThrow();
    assertEquals(nodeId, claim.nodeId());
    try (var executor = Executors.newSingleThreadExecutor()) {
      var running = executor.submit(() -> worker.run(claim));
      UUID target;
      try {
        target = result.materialized.get(10, TimeUnit.SECONDS);
        assertEquals(
            CanvasFunctionSubmitState.SUBMITTED,
            codec.decode(functions.get(canvasId, nodeId).stateJson()).submitState());
        switch (revocation) {
          case REMOVE_MEMBER -> spaces.removeMember(owner.userId(), spaceId, actor.userId());
          case DISABLE_ACCOUNT -> accounts.update(actor.userId(), null, null, null, false);
          case NONE -> {}
        }
        if (revocation != Revocation.NONE) {
          awaitPostCommitEffect(
              () ->
                  "Function Run actor no longer has access to this Canvas"
                      .equals(functions.get(canvasId, nodeId).error()),
              "access revocation should stop the unknown Function Run before releasing the worker");
          assertEquals(CanvasFunctionRunStatus.UNKNOWN, functions.get(canvasId, nodeId).status());
        }
      } finally {
        result.finish.countDown();
      }
      running.get(10, TimeUnit.SECONDS);
      return target;
    }
  }

  private void assertRetainedOutput(CanvasFunctionRun run, UUID target) {
    assertEquals(CanvasFunctionRunStatus.UNKNOWN, run.status());
    assertEquals(
        List.of(
            new CanvasFunctionResourcePin(
                canvasId, nodeId, run.requestId(), target, CanvasFunctionResourcePin.Role.OUTPUT)),
        pins.findByRun(canvasId, nodeId, run.requestId()));
    assertNull(resources.findById(canvasId, target).orElseThrow().ownerNodeId());
  }

  private void assertResolutionDenied(
      StudioPrincipal caller, CanvasFunctionUnknownResolution decision, String reason) {
    assertEquals(
        reason, assertThrows(DomainException.class, () -> resolve(caller, decision)).reason());
  }

  private CanvasFunctionRun resolve(
      StudioPrincipal caller, CanvasFunctionUnknownResolution decision) {
    return functions.resolve(canvasId, nodeId, requestId, decision, VERIFICATION, caller);
  }

  private CanvasCommandResult apply(CanvasCommand... batch) {
    return commands.applyCommandsFromUploads(canvasId, UUID.randomUUID(), List.of(batch), editor);
  }

  private void deleteCanvas() {
    canvases.delete(
        editor.userId(),
        spaceId,
        canvasId,
        spaces.requireMember(editor.userId(), spaceId).treeVersion(),
        canvasStore.findDocument(canvasId).orElseThrow().revision());
  }

  private StudioPrincipal createUser(String username) {
    return new StudioPrincipal(
        accounts.create(username, "password-123", StudioRole.USER).id(), username, StudioRole.USER);
  }

  enum Revocation {
    NONE,
    REMOVE_MEMBER,
    DISABLE_ACCOUNT
  }

  private static final class PendingResult {
    private final CompletableFuture<UUID> materialized = new CompletableFuture<>();
    private final CountDownLatch finish = new CountDownLatch(1);
    private final AtomicInteger submissions = new AtomicInteger();
    private final AtomicInteger cancellations = new AtomicInteger();
  }

  /**
   * Replaces only the external provider; preparation, submission, confirmation and materialization
   * use the real Worker.
   */
  static final class DelayedResultAdapter implements CanvasFunctionAdapter {
    private PendingResult result;

    @Override
    public List<CanvasFunctionDefinition> functions() {
      return List.of(DEFINITION);
    }

    @Override
    public boolean enabled() {
      return true;
    }

    @Override
    public String unavailableReason() {
      return null;
    }

    @Override
    public void preflight(CanvasFunctionFrozenRun run) {}

    @Override
    public Optional<CanvasFunctionSubmission> prepare(
        CanvasFunctionExecutionContext context, CanvasFunctionFrozenRun run) {
      return Optional.of(
          () -> {
            result.submissions.incrementAndGet();
            return run.adapterState();
          });
    }

    @Override
    public List<UUID> execute(CanvasFunctionExecutionContext context, CanvasFunctionFrozenRun run) {
      result.materialized.complete(
          context.materializeTextOutput(run.output(0), "Unpublished output"));
      try {
        assertTrue(result.finish.await(15, TimeUnit.SECONDS), "test did not release the provider");
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new AssertionError(interrupted);
      }
      throw new CanvasFunctionUnknownException("External result requires verification");
    }

    @Override
    public void cancel(CanvasFunctionFrozenRun run) {
      result.cancellations.incrementAndGet();
    }
  }

  @TestConfiguration(proxyBeanMethods = false)
  static class AdapterConfiguration {
    @Bean
    DelayedResultAdapter unknownResolutionAdapter() {
      return new DelayedResultAdapter();
    }
  }
}
