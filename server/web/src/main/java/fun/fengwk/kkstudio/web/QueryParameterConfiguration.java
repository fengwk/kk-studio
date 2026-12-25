package fun.fengwk.kkstudio.web;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import fun.fengwk.kkstudio.common.error.DomainException;

/** 在进入控制器前拒绝含 NUL 的查询参数：PostgreSQL 文本不能保存 NUL。请求体由 JSON 转换器检查，路径由 Jetty 拒绝。 */
@Configuration(proxyBeanMethods = false)
class QueryParameterConfiguration implements WebMvcConfigurer {

  @Override
  public void addInterceptors(InterceptorRegistry registry) {
    registry
        .addInterceptor(
            new HandlerInterceptor() {
              @Override
              public boolean preHandle(
                  HttpServletRequest request, HttpServletResponse response, Object handler) {
                rejectNul(request);
                return true;
              }
            })
        .addPathPatterns("/api/**");
  }

  private static void rejectNul(HttpServletRequest request) {
    for (var parameter : request.getParameterMap().entrySet()) {
      for (String value : parameter.getValue()) {
        if (value.indexOf('\0') >= 0) {
          throw DomainException.validation("request", parameter.getKey() + " must not contain NUL");
        }
      }
    }
  }
}
