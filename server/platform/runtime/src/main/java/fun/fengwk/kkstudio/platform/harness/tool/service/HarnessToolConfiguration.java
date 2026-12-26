package fun.fengwk.kkstudio.platform.harness.tool.service;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import fun.fengwk.kkstudio.platform.harness.tool.configuration.SystemSettingsToolSettingsProvider;
import fun.fengwk.kkstudio.platform.harness.tool.permission.BashSurfaceAnalyzer;
import fun.fengwk.kkstudio.platform.harness.tool.permission.PermissionEvaluator;
import fun.fengwk.kkstudio.platform.harness.tool.permission.ToolSettingsProvider;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsSnapshot;

/** Tool settings 与 permission evaluator 的生产装配。 */
@Configuration(proxyBeanMethods = false)
public class HarnessToolConfiguration {

  @Bean
  public ToolSettingsProvider toolSettingsProvider(SystemSettingsSnapshot systemSettingsSnapshot) {
    return new SystemSettingsToolSettingsProvider(systemSettingsSnapshot);
  }

  @Bean
  public BashSurfaceAnalyzer bashSurfaceAnalyzer() {
    return new BashSurfaceAnalyzer();
  }

  @Bean
  public PermissionEvaluator permissionEvaluator(BashSurfaceAnalyzer bashSurfaceAnalyzer) {
    return new PermissionEvaluator(bashSurfaceAnalyzer);
  }
}
