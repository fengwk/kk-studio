package fun.fengwk.kkstudio.web;

import jakarta.servlet.http.HttpServletRequest;
import lombok.AllArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginManagementService;

import java.net.URI;

/** Browser return does not need the cross-site Studio session cookie; it is keyed by state. */
@Controller
@AllArgsConstructor
class PluginAuthCallbackController {

  private final PluginManagementService management;

  @GetMapping("/plugin-auth/{pluginId}/callback")
  ResponseEntity<Void> callback(
      @PathVariable("pluginId") String pluginId, HttpServletRequest request) {
    String query = request.getQueryString();
    if ("GET".equals(request.getMethod()) && query != null && query.length() <= 16_384) {
      try {
        String[] states = request.getParameterValues("state");
        if (states != null && states.length == 1) {
          management.acceptAuthCallback(pluginId, states[0], request.getRequestURL() + "?" + query);
        }
      } catch (DomainException | IllegalArgumentException ignored) {
        // Do not disclose attempt existence or include remote error text in the response.
      }
    }
    return ResponseEntity.status(HttpStatus.SEE_OTHER)
        .location(URI.create("/plugin-auth/return"))
        .header("Cache-Control", "no-store")
        .header("Referrer-Policy", "no-referrer")
        .build();
  }

  @GetMapping("/plugin-auth/return")
  ResponseEntity<String> finished() {
    return ResponseEntity.ok()
        .contentType(MediaType.TEXT_PLAIN)
        .header("Cache-Control", "no-store")
        .header("Referrer-Policy", "no-referrer")
        .body("Return to KK Studio to check your login. 请返回 KK Studio 查看登录结果。");
  }
}
