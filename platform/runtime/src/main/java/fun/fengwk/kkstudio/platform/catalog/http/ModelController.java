package fun.fengwk.kkstudio.platform.catalog.http;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelCapabilitiesDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelPricingPreviewDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelPricingPreviewRequestDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelUpdateDTO;
import fun.fengwk.kkstudio.platform.catalog.model.ModelPricingPreviewService;
import fun.fengwk.kkstudio.platform.catalog.model.ModelService;

import java.util.List;

/** 统一 MODEL / MODEL GROUP CRUD API；逻辑名称可包含斜杠。 */
@RestController
@RequestMapping("/api/platform/models")
public class ModelController {

  private final ModelService modelService;
  private final ModelPricingPreviewService pricingPreviewService;

  public ModelController(
      ModelService modelService, ModelPricingPreviewService pricingPreviewService) {
    this.modelService = modelService;
    this.pricingPreviewService = pricingPreviewService;
  }

  @GetMapping
  public List<ModelDTO> listModels(
      @RequestAttribute(StudioBrowserSession.PRINCIPAL_ATTRIBUTE) StudioPrincipal principal) {
    return modelService.listModels(principal.userId());
  }

  @GetMapping("/capabilities")
  public ModelCapabilitiesDTO capabilities(
      @RequestAttribute(StudioBrowserSession.PRINCIPAL_ATTRIBUTE) StudioPrincipal principal,
      @RequestParam("providerName") String providerName,
      @RequestParam("modelId") String modelId) {
    return modelService.capabilities(principal.userId(), providerName, modelId);
  }

  @PostMapping("/pricing-preview")
  public ModelPricingPreviewDTO previewPricing(@RequestBody ModelPricingPreviewRequestDTO request) {
    return pricingPreviewService.preview(request);
  }

  @PostMapping
  @ResponseStatus(HttpStatus.CREATED)
  public ModelDTO createModel(
      @RequestAttribute(StudioBrowserSession.PRINCIPAL_ATTRIBUTE) StudioPrincipal principal,
      @RequestBody ModelCreateDTO createDTO) {
    return modelService.createModel(principal.userId(), createDTO);
  }

  @GetMapping("/{*name}")
  public ModelDTO getModel(
      @RequestAttribute(StudioBrowserSession.PRINCIPAL_ATTRIBUTE) StudioPrincipal principal,
      @PathVariable("name") String name) {
    return modelService.getModel(principal.userId(), stripLeadingSlash(name));
  }

  @PutMapping("/{*name}")
  public ModelDTO updateModel(
      @RequestAttribute(StudioBrowserSession.PRINCIPAL_ATTRIBUTE) StudioPrincipal principal,
      @PathVariable("name") String name,
      @RequestBody ModelUpdateDTO updateDTO) {
    return modelService.updateModel(principal.userId(), stripLeadingSlash(name), updateDTO);
  }

  @DeleteMapping("/{*name}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void deleteModel(
      @RequestAttribute(StudioBrowserSession.PRINCIPAL_ATTRIBUTE) StudioPrincipal principal,
      @PathVariable("name") String name,
      @RequestParam("expectedVersion") long expectedVersion) {
    modelService.deleteModel(principal.userId(), stripLeadingSlash(name), expectedVersion);
  }

  private static String stripLeadingSlash(String name) {
    return name != null && name.startsWith("/") ? name.substring(1) : name;
  }
}
