package fun.fengwk.kkstudio.platform.catalog.skill.http;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.catalog.skill.SkillLibraryService;
import fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillRepositoryDTO;
import fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillRepositoryPreviewDTO;
import fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillRepositoryPreviewRequestDTO;
import fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillRepositorySaveRequestDTO;

import java.util.List;

/** 当前用户的技能仓库 API。 */
@RestController
@RequestMapping("/api/platform/skill-repositories")
public class SkillRepositoryController {

  private final SkillLibraryService service;

  public SkillRepositoryController(SkillLibraryService service) {
    this.service = service;
  }

  @GetMapping
  public List<SkillRepositoryDTO> listRepositories(StudioPrincipal principal) {
    return service.list(principal.userId());
  }

  @PostMapping("/preview")
  public SkillRepositoryPreviewDTO previewRepository(
      @RequestBody SkillRepositoryPreviewRequestDTO request, StudioPrincipal principal) {
    return service.preview(principal.userId(), request);
  }

  /** 创建或更新返回仓库；空选择删除仓库并返回 204。 */
  @PostMapping
  public ResponseEntity<SkillRepositoryDTO> saveRepository(
      @RequestBody SkillRepositorySaveRequestDTO request, StudioPrincipal principal) {
    return service
        .save(principal.userId(), request)
        .map(ResponseEntity::ok)
        .orElseGet(() -> ResponseEntity.noContent().build());
  }
}
