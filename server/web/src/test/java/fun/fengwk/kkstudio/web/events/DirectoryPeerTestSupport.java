package fun.fengwk.kkstudio.web.events;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;

import fun.fengwk.kkstudio.web.WebPostgresTestSupport;
import fun.fengwk.kkstudio.web.WebTestApplication;

/** A second Jetty application on the test's database; the caller owns its lifecycle. */
abstract class DirectoryPeerTestSupport extends WebPostgresTestSupport {
  final ServletWebServerApplicationContext startPeer() {
    return (ServletWebServerApplicationContext)
        new SpringApplication(WebTestApplication.class)
            .run(
                "--spring.datasource.url=" + sharedJdbcUrl(),
                "--spring.datasource.username=" + sharedJdbcUsername(),
                "--spring.datasource.password=" + sharedJdbcPassword(),
                "--spring.flyway.enabled=false",
                "--kk-studio.harness.runtime.workers-enabled=false",
                "--server.port=0",
                "--server.address=127.0.0.1");
  }
}
