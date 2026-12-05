package fun.fengwk.kkstudio.web;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Import;

import fun.fengwk.kkstudio.chatspace.ChatSpaceConfiguration;

/**
 * @author fengwk
 */
@SpringBootApplication
@Import(ChatSpaceConfiguration.class)
public class WebApplication {

  public static void main(String[] args) {
    SpringApplication.run(WebApplication.class, args);
  }
}
