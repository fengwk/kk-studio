package fun.fengwk.kkstudio.web.advice;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;

import fun.fengwk.kkstudio.canvas.http.CanvasResourceController;
import fun.fengwk.kkstudio.canvas.infra.postgresql.CanvasCommandService;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceAccess;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceRelations.ItemKind;
import fun.fengwk.kkstudio.web.WebPostgresTestSupport;

import java.util.UUID;

/**
 * 真实 Spring MVC 下 Canvas Resource 直读边界的 problem 错误契约。
 *
 * <p>{@link CanvasResourceController} 的缺失资源走领域异常，非法 UUID 路径参数走框架的类型转换映射；该控制器由 Canvas 模块自动配置注册，本测试验证
 * Web 组合根对两者的覆盖。
 */
@AutoConfigureMockMvc
class CanvasResourceControllerAdviceIntegrationTest extends WebPostgresTestSupport {

  private static final String CANVAS = "00000000-0000-0000-0000-0000000000c1";
  private static final String RESOURCE = "00000000-0000-0000-0000-0000000000c2";

  @Autowired private MockMvc mockMvc;
  @MockitoBean private CanvasCommandService commandService;
  @MockitoSpyBean private ChatSpaceAccess access;

  /** 测试意图：未知 canvas 的 404 保留 problem 类别和安全详情。 */
  @Test
  void unknownCanvasReturnsProblem() throws Exception {
    mockMvc
        .perform(
            post("/api/canvas/canvases/{canvasId}/blobs/{blobId}/download-url", CANVAS, RESOURCE)
                .header(HttpHeaders.ACCEPT_LANGUAGE, "en-US"))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.status").value(404))
        .andExpect(jsonPath("$.code").value("not_found"))
        .andExpect(jsonPath("$.type").value("about:blank"))
        .andExpect(jsonPath("$.reason").value("RESOURCE_NOT_FOUND"));
  }

  /** 测试意图：非 canonical UUID 的 400 也必须走同一 problem 格式，且不回显不可信输入。 */
  @Test
  void invalidCanvasIdReturnsProblem() throws Exception {
    mockMvc
        .perform(
            post("/api/canvas/canvases/not-a-uuid/blobs/{blobId}/download-url", RESOURCE)
                .header(HttpHeaders.ACCEPT_LANGUAGE, "en-US"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.status").value(400))
        .andExpect(jsonPath("$.code").value("validation"))
        .andExpect(jsonPath("$.type").value("about:blank"))
        .andExpect(jsonPath("$.reason").value("INVALID_ARGUMENT"))
        .andExpect(jsonPath("$.detail").value("Expected a canonical resource ID"));
  }

  /** Snapshot reads authorize Canvas membership before revealing whether the Canvas exists. */
  @Test
  void canvasSnapshotReadRequiresVisiblePlacement() throws Exception {
    mockMvc
        .perform(
            get("/api/canvas/canvases/{canvasId}", CANVAS)
                .header(HttpHeaders.COOKIE, adminCookieHeader()))
        .andExpect(status().isNotFound());

    verify(access)
        .visiblePlacement(any(UUID.class), eq(ItemKind.CANVAS), eq(UUID.fromString(CANVAS)));
  }

  /** Canvas command domain errors are rendered as problem responses by the composition root. */
  @Test
  void canvasCommandFailuresUseDomainAdvice() throws Exception {
    doThrow(DomainException.notFoundReason("RESOURCE_NOT_FOUND", "Resource not found"))
        .when(commandService)
        .applyCommandsFromUploads(any(), any(), any(), any());
    String request =
        "{\"idempotencyKey\":\""
            + RESOURCE
            + "\",\"commands\":[{\"type\":\"DELETE_NODE\","
            + "\"nodeId\":\""
            + RESOURCE
            + "\",\"expectedResourceIds\":[]}]}";
    mockMvc
        .perform(
            post("/api/canvas/canvases/{canvasId}/commands", CANVAS)
                .contentType(MediaType.APPLICATION_JSON)
                .content(request))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.code").value("not_found"))
        .andExpect(jsonPath("$.reason").value("RESOURCE_NOT_FOUND"))
        .andExpect(jsonPath("$.detail").value("Resource not found"));
    verify(commandService).applyCommandsFromUploads(any(), any(), any(), any());

    // Continue with the command service's conflict and validation mappings.
    doThrow(DomainException.conflict("IDEMPOTENCY_CONFLICT", "different request"))
        .when(commandService)
        .applyCommandsFromUploads(any(), any(), any(), any());
    mockMvc
        .perform(
            post("/api/canvas/canvases/{canvasId}/commands", CANVAS)
                .contentType(MediaType.APPLICATION_JSON)
                .content(request))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("conflict"))
        .andExpect(jsonPath("$.reason").value("IDEMPOTENCY_CONFLICT"));
    doThrow(DomainException.validation("canvas", "invalid command"))
        .when(commandService)
        .applyCommandsFromUploads(any(), any(), any(), any());
    mockMvc
        .perform(
            post("/api/canvas/canvases/{canvasId}/commands", CANVAS)
                .contentType(MediaType.APPLICATION_JSON)
                .content(request))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("validation"));
  }
}
