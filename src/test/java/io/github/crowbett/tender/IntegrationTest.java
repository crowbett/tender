package io.github.crowbett.tender;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;

/**
 * One shared application context and set of containers for every integration test. Scheduled jobs are off, so a test
 * runs the recovery job by calling it, and stalled operations are recoverable at once. Provider calls time out after a
 * second and retry quickly, and webhooks to the test's plain-http endpoints on this machine are retried at once and
 * given up after three tries, so failure tests run fast.
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@SpringBootTest(
        properties = {
            "tender.scheduling.enabled=false",
            "tender.recovery.grace=PT0S",
            "tender.security.operator-key=" + TenderApi.OPERATOR_KEY,
            "tender.provider.connect-timeout=PT1S",
            "tender.provider.read-timeout=PT1S",
            "tender.provider.backoff=PT0.05S",
            "tender.webhooks.require-https=false",
            "tender.webhooks.allow-private-networks=true",
            "tender.webhooks.read-timeout=PT1S",
            "tender.webhooks.initial-backoff=PT0S",
            "tender.webhooks.max-attempts=3",
            "management.opentelemetry.tracing.export.schedule-delay=100ms"
        })
@AutoConfigureMockMvc
@Import({TestcontainersConfiguration.class, TenderApiConfiguration.class, InMemoryTracing.class})
public @interface IntegrationTest {}
