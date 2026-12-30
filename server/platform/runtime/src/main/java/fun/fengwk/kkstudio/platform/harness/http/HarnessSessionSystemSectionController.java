package fun.fengwk.kkstudio.platform.harness.http;

import static fun.fengwk.kkstudio.platform.harness.http.request.HarnessRequestIds.parseId;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessSystemSectionDTO;
import fun.fengwk.kkstudio.platform.harness.thread.SystemSectionService;

/** Serves saved SYSTEM section text on demand after authorizing its source owner. */
@RestController
@RequestMapping("/api/harness/sessions/{sessionId}/entries")
public class HarnessSessionSystemSectionController {
  private final SystemSectionService sections;

  public HarnessSessionSystemSectionController(SystemSectionService sections) {
    this.sections = sections;
  }

  @GetMapping("/{entryId}/system/{section}")
  public HarnessSystemSectionDTO systemSection(
      @PathVariable("sessionId") String sessionIdText,
      @PathVariable("entryId") String entryIdText,
      @PathVariable String section,
      StudioPrincipal principal) {
    Long sessionId = parseId(sessionIdText, "sessionId");
    Long entryId = parseId(entryIdText, "entryId");
    return sections.read(principal, sessionId, entryId, section);
  }
}
