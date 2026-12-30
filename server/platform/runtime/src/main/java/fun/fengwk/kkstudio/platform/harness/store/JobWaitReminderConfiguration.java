package fun.fengwk.kkstudio.platform.harness.store;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinExecution;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.processor.JobWaitReminders;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.platform.harness.access.HarnessTurnAuthorization;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsRepository;

/** Binds the kernel wait scheduler to the live product setting and frozen execution grant. */
@Configuration(proxyBeanMethods = false)
public class JobWaitReminderConfiguration {
  @Bean
  public JobWaitReminders jobWaitReminders(
      HarnessStore store,
      DriverRegistry drivers,
      SystemSettingsRepository settings,
      HarnessTurnAuthorization authorization) {
    return new JobWaitReminders(
        store,
        drivers,
        () -> settings.get().settings().aiRuntime().jobWaitReminderMinutes(),
        BuiltinExecution.DRIVER,
        (thread, identity) -> {
          try {
            authorization.lockActive(identity.actorId(), thread.rootThreadId(), identity);
          } catch (DomainException denied) {
            if (denied.code() != DomainErrorCode.NOT_FOUND
                && denied.code() != DomainErrorCode.FORBIDDEN
                && denied.code() != DomainErrorCode.CONFLICT) {
              throw denied;
            }
            throw new JobWaitReminders.AuthorizationDenied(denied);
          }
        });
  }
}
