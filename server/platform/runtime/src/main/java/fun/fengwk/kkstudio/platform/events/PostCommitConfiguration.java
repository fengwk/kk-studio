package fun.fengwk.kkstudio.platform.events;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

@Configuration(proxyBeanMethods = false)
public class PostCommitConfiguration {
  // The dispatcher owns shutdown so it can report discarded work.
  @Bean(destroyMethod = "", defaultCandidate = false)
  ThreadPoolExecutor postCommitExecutor() {
    return new ThreadPoolExecutor(
        1,
        1,
        0,
        TimeUnit.MILLISECONDS,
        new ArrayBlockingQueue<>(256),
        Thread.ofPlatform().daemon().name("post-commit-revocation").factory());
  }
}
