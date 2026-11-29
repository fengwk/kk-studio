package fun.fengwk.kkstudio.web;

import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import tools.jackson.databind.json.JsonMapper;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/** Standalone HTTP 测试共享的 mapper，由 Boot4 与生产 {@link StrictJacksonConfiguration} 共同装配。 */
public final class StrictHttpJsonMapperTestSupport {

  private static final JsonMapper MAPPER = create();

  private StrictHttpJsonMapperTestSupport() {}

  public static JsonMapper get() {
    return MAPPER;
  }

  /** 消息转换器使用的严格输入配置；其他测试仍可取容器注入的 mapper。 */
  public static JsonMapper strictHttp() {
    return HttpBoundaryConfiguration.strictHttpMapper(MAPPER);
  }

  /** Standalone MockMvc 使用的生产同款严格 JSON 消息转换器（单次有界流式解析、必填校验与转换）。 */
  public static StrictJsonHttpMessageConverter httpMessageConverter() {
    return new StrictJsonHttpMessageConverter(strictHttp());
  }

  private static JsonMapper create() {
    AtomicReference<JsonMapper> reference = new AtomicReference<>();
    new ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(JacksonAutoConfiguration.class))
        .withUserConfiguration(StrictJacksonConfiguration.class)
        .run(context -> reference.set(context.getBean(JsonMapper.class)));
    return Objects.requireNonNull(
        reference.get(), "strict HTTP Jackson 3 mapper must be available");
  }
}
