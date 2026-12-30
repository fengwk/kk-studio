package fun.fengwk.kkstudio.platform.catalog.skill.http;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.catalog.skill.SkillPackageService;
import fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillPackageDTO;
import fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillPackagePreviewDTO;
import fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillPackagePreviewRequestDTO;
import fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillPackageSaveRequestDTO;

import java.util.List;

@RestController
@RequestMapping("/api/platform/skill-packages")
public class SkillPackageController {
  private final SkillPackageService service;

  public SkillPackageController(SkillPackageService service) {
    this.service = service;
  }

  @GetMapping
  public List<SkillPackageDTO> listSkillPackages(StudioPrincipal principal) {
    return service.list(principal.userId());
  }

  @GetMapping("/{id}")
  public SkillPackageDTO getSkillPackage(@PathVariable Long id, StudioPrincipal principal) {
    return service.get(principal.userId(), id);
  }

  @PostMapping("/preview")
  public SkillPackagePreviewDTO previewSkillPackage(
      @RequestBody SkillPackagePreviewRequestDTO request, StudioPrincipal principal) {
    return service.preview(principal.userId(), request);
  }

  @PostMapping
  public SkillPackageDTO saveSkillPackage(
      @RequestBody SkillPackageSaveRequestDTO request, StudioPrincipal principal) {
    return service.save(principal.userId(), request);
  }

  @DeleteMapping("/{id}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void deleteSkillPackage(
      @PathVariable Long id, @RequestParam long expectedVersion, StudioPrincipal principal) {
    service.delete(principal.userId(), id, expectedVersion);
  }
}
