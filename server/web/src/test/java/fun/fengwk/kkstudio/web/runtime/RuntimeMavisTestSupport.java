package fun.fengwk.kkstudio.web.runtime;

import static org.mockito.Mockito.mock;

import org.mockito.Answers;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import fun.fengwk.kkstudio.plugin.minimaxmavis.MavisHttpTransport;
import fun.fengwk.kkstudio.plugin.minimaxmavis.MiniMaxMavisAutoConfiguration;
import fun.fengwk.kkstudio.plugin.minimaxmavis.MiniMaxMavisPlugin;

import java.util.concurrent.atomic.AtomicInteger;

/** 通过生产工厂装配 Mavis，以禁止出网的传输验证启动和恢复。 */
final class RuntimeMavisTestSupport {

  private RuntimeMavisTestSupport() {}

  static ApplicationContextRunner withMavis(
      ApplicationContextRunner runner, AtomicInteger requests) {
    return withMavis(
        runner,
        request -> {
          requests.incrementAndGet();
          throw new AssertionError("plugin startup and restore must not issue remote requests");
        });
  }

  static ApplicationContextRunner withMavis(
      ApplicationContextRunner runner, RequestHandler handler) {
    var configuration = new MiniMaxMavisAutoConfiguration();
    var transport =
        mock(
            MavisHttpTransport.class,
            invocation ->
                invocation.getMethod().getName().equals("send")
                    ? handler.send(invocation.getArgument(0))
                    : Answers.RETURNS_DEFAULTS.answer(invocation));
    var client = configuration.mavisClient(transport);
    var plugin =
        configuration.mavisPlugin(
            client,
            configuration.mavisAuthHandler(client),
            configuration.mavisCredentialRefresher(client));
    return runner.withBean("mavisPlugin", MiniMaxMavisPlugin.class, () -> plugin);
  }

  @FunctionalInterface
  interface RequestHandler {
    Object send(Object request) throws Exception;
  }
}
