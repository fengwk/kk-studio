package fun.fengwk.kkstudio.platform.harness.http;

import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.harness.builtin.query.ModelRequestDebugService;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessModelRequestDebugDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessModelRequestDebugRequestDTO;
import fun.fengwk.kkstudio.platform.orchestration.HarnessVisibility;

import java.util.Objects;
import java.util.UUID;

/** 已授权 Thread 的只读请求历史诊断。 */
@RestController
@RequestMapping("/api/harness/builtin/threads")
public class HarnessModelRequestDebugController {

  private final ModelRequestDebugService modelRequestDebugService;
  private final HarnessVisibility visibility;

  public HarnessModelRequestDebugController(
      ModelRequestDebugService modelRequestDebugService, HarnessVisibility visibility) {
    this.modelRequestDebugService =
        Objects.requireNonNull(modelRequestDebugService, "modelRequestDebugService");
    this.visibility = Objects.requireNonNull(visibility, "visibility");
  }

  @PostMapping("/{threadId}/model-request-debug")
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public HarnessModelRequestDebugDTO previewModelRequest(
      @PathVariable UUID threadId,
      @RequestBody HarnessModelRequestDebugRequestDTO request,
      StudioPrincipal principal) {
    visibility.requireThread(principal, threadId);
    HarnessRuntimeRequestMapper.ModelRequestDebugSelection selection =
        HarnessRuntimeRequestMapper.toModelRequestDebugSelection(request);
    return modelRequestDebugService.getModelRequestDebug(
        principal.userId(), threadId, selection.model(), selection.environmentName());
  }
}
