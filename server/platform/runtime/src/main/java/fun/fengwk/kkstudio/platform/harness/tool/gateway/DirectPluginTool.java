package fun.fengwk.kkstudio.platform.harness.tool.gateway;

import lombok.extern.slf4j.Slf4j;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.result.ResourceResultContent;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationError;
import fun.fengwk.kkstudio.harness.spi.ToolExecutionAuthorization;
import fun.fengwk.kkstudio.harness.spi.ToolGateway;
import fun.fengwk.kkstudio.harness.tool.Tool;
import fun.fengwk.kkstudio.harness.tool.ToolDescriptor;
import fun.fengwk.kkstudio.harness.tool.ToolErrorGuidance;
import fun.fengwk.kkstudio.harness.tool.ToolErrorGuidance.ExecutionFact;
import fun.fengwk.kkstudio.harness.tool.ToolExecutionRequest;
import fun.fengwk.kkstudio.harness.tool.ToolOutcome;
import fun.fengwk.kkstudio.harness.tool.ToolResult;
import fun.fengwk.kkstudio.platform.catalog.tool.DirectPluginToolCatalog;
import fun.fengwk.kkstudio.platform.catalog.tool.ToolBindingMismatchException;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialUnavailableException;
import fun.fengwk.kkstudio.platform.plugin.PluginTool;
import fun.fengwk.kkstudio.platform.pluginhost.resource.PluginExecutionStorage;
import fun.fengwk.kkstudio.platform.pluginhost.resource.PluginResourceScope;

import java.util.Set;
import java.util.function.Consumer;

/**
 * One approved Builtin call. Admission constructs this adapter without leasing or invoking a
 * plugin.
 */
@Slf4j
final class DirectPluginTool implements Tool, AutoCloseable {

  private final DirectPluginToolCatalog catalog;
  private final PluginExecutionStorage storage;
  private final ToolExecutionAuthorization authorization;
  private final ToolGateway.Execution execution;
  private Set<Long> stagedUploads = Set.of();

  DirectPluginTool(
      DirectPluginToolCatalog catalog,
      PluginExecutionStorage storage,
      ToolExecutionAuthorization authorization,
      ToolGateway.Execution execution) {
    this.catalog = catalog;
    this.storage = storage;
    this.authorization = authorization;
    this.execution = execution;
  }

  @Override
  public ToolDescriptor descriptor() {
    return execution.request().binding().descriptor();
  }

  @Override
  public ToolOutcome execute(ToolExecutionRequest request, Consumer<ToolResult> progress)
      throws InterruptedException {
    try {
      var identity = execution.scope().identity();
      requireSelection();
      return catalog.withCurrent(
          identity.actorId(),
          execution.request().binding(),
          (tool, recheck) -> invoke(request, tool, recheck));
    } catch (PluginCredentialUnavailableException | DomainException unavailable) {
      throw new ToolBindingMismatchException(
          ToolBindingMismatchException.Reason.NOT_FOUND, "Direct tool is no longer available");
    } catch (ToolBindingMismatchException | Rejected refusal) {
      throw refusal;
    } catch (RuntimeException failure) {
      // Exceptions from plugins may contain inputs or credentials. Do not propagate their message.
      log.warn("Direct tool {} failed: {}", descriptor().name(), failure.getClass().getName());
      throw new IllegalStateException("Direct tool execution did not complete");
    }
  }

  private ToolOutcome invoke(ToolExecutionRequest request, PluginTool tool, Runnable recheck)
      throws InterruptedException {
    Long session = execution.scope().rootSessionId();
    try (var resources = PluginResourceScope.enter(session, Set.of())) {
      try {
        requireSelection();
        recheck.run();
        if (Thread.interrupted()) {
          throw new InterruptedException();
        }
        PluginTool.Result result;
        try {
          result =
              tool.execute(
                  new PluginTool.Request(
                      execution.invocationId().toString(),
                      request.call().argumentsJson(),
                      session));
        } catch (RuntimeException failure) {
          log.warn("Direct tool {} threw: {}", descriptor().name(), failure.getClass().getName());
          throw new IllegalStateException("Direct tool outcome is unknown");
        }
        try {
          requireSelection();
          recheck.run();
        } catch (PluginCredentialUnavailableException
            | DomainException
            | ToolBindingMismatchException
            | Rejected revoked) {
          // It may already have taken effect, but we cannot publish its contents after revocation.
          throw new Rejected(
              ToolErrorClassifier.invalidResult(
                  "Direct tool authorization or definition changed during execution"));
        }
        if (result == null) {
          throw new Rejected(ToolErrorClassifier.invalidResult("Direct tool returned no result"));
        }
        Set<Long> staged = resources.stagedOutputIds();
        for (var content : result.contents()) {
          if (content instanceof ResourceResultContent resource) {
            Long upload = resource.resource().blobUploadId();
            if (upload != null && !staged.contains(upload)) {
              throw new Rejected(
                  ToolErrorClassifier.invalidResult(
                      "Direct tool returned an upload not staged by this call"));
            }
          }
        }
        return new ToolOutcome(
            new ToolResult(request.call().id(), result.contents(), result.error(), "{}"));
      } finally {
        stagedUploads = resources.stagedOutputIds();
      }
    }
  }

  private void requireSelection() {
    var denied = authorization.check(execution.scope().identity(), execution.request());
    if (denied.isPresent()) {
      var error = denied.orElseThrow();
      throw new Rejected(
          new ToolInvocationError(
              error.kind(),
              ToolErrorGuidance.message(
                  error.message(),
                  ExecutionFact.NOT_EXECUTED,
                  "Continue without this tool or ask the user")));
    }
  }

  @Override
  public void close() {
    // The regular ToolResult commit already consumes referenced uploads. Reclaim leftovers on all
    // exits.
    for (Long upload : stagedUploads) {
      try {
        storage.release(upload);
      } catch (DomainException failure) {
        if (failure.code() != DomainErrorCode.NOT_FOUND || !"upload".equals(failure.resource())) {
          log.warn("Could not release Direct tool upload; storage expiry will reclaim it");
        }
      } catch (RuntimeException failure) {
        log.warn("Could not release Direct tool upload; storage expiry will reclaim it");
      }
    }
  }

  static final class Rejected extends RuntimeException {
    private static final long serialVersionUID = 1L;
    private final ToolInvocationError error;

    Rejected(ToolInvocationError error) {
      this.error = error;
    }

    ToolInvocationError error() {
      return error;
    }
  }
}
