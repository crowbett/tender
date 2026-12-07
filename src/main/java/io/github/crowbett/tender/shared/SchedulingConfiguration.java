package io.github.crowbett.tender.shared;

import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/** Runs scheduled jobs such as payment recovery. Tests switch it off and call the jobs directly. */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnBooleanProperty(name = "tender.scheduling.enabled", matchIfMissing = true)
class SchedulingConfiguration {}
