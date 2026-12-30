package fun.fengwk.kkstudio.studio;

import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;

@Configuration(proxyBeanMethods = false)
@ComponentScan(basePackageClasses = ChatSpaceConfiguration.class)
@Import(SpaceAccess.class)
public class ChatSpaceConfiguration {}
