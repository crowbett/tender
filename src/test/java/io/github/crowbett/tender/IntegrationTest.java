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
 * runs the recovery job by calling it, and stalled operations are recoverable at once.
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@SpringBootTest(
        properties = {
            "tender.scheduling.enabled=false",
            "tender.recovery.grace=PT0S",
            // The settle image is amd64; under emulation its first answers are slow.
            "tender.settle.read-timeout=10s",
            "tender.security.operator-key=" + TenderApi.OPERATOR_KEY
        })
@AutoConfigureMockMvc
@Import({TestcontainersConfiguration.class, TenderApiConfiguration.class})
public @interface IntegrationTest {}
