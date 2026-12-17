package fun.fengwk.kkstudio.web.events;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.server.HandshakeInterceptor;

/** 浏览器明文 Mux 承载（{@code /ws/client}）。 */
@Configuration(proxyBeanMethods = false)
@EnableWebSocket
public class ClientWebSocketConfiguration implements WebSocketConfigurer {

  private final ClientWebSocketHandler handler;
  private final HandshakeInterceptor interceptor;

  public ClientWebSocketConfiguration(
      ClientWebSocketHandler handler, HandshakeInterceptor interceptor) {
    this.handler = handler;
    this.interceptor = interceptor;
  }

  @Override
  public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
    registry.addHandler(handler, ClientWebSocketHandler.PATH).addInterceptors(interceptor);
  }
}
