package fun.fengwk.kkstudio.web.events;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.test.context.TestPropertySource;

import fun.fengwk.kkstudio.web.WebPostgresTestSupport;
import fun.fengwk.kkstudio.web.WebTestApplication;

import java.sql.SQLException;

/** Two loopback Jetty applications with independent databases and deployment identities. */
@TestPropertySource(properties = "server.address=127.0.0.1")
abstract class IsolatedDeploymentTestSupport extends WebPostgresTestSupport {
  @Autowired ServletWebServerApplicationContext first;

  final ServletWebServerApplicationContext startDeployment() throws SQLException {
    String url;
    try (var connection = createIsolatedDatabase().getConnection()) {
      url = connection.getMetaData().getURL();
    }
    return (ServletWebServerApplicationContext)
        new SpringApplication(WebTestApplication.class)
            .run(
                "--spring.datasource.url=" + url,
                "--spring.datasource.username=" + sharedJdbcUsername(),
                "--spring.datasource.password=" + sharedJdbcPassword(),
                "--spring.flyway.enabled=false",
                "--kk-studio.harness.runtime.workers-enabled=false",
                "--server.port=0",
                "--server.address=127.0.0.1");
  }
}
