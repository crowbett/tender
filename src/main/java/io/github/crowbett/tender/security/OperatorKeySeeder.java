package io.github.crowbett.tender.security;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/**
 * Registers the operator key named by {@code tender.security.operator-key}, if any, so a fresh installation has a key
 * that can create merchants. Meant for local runs and tests; a real operator key would be provisioned out of band.
 */
@Component
class OperatorKeySeeder implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(OperatorKeySeeder.class);

    private final ApiKeys keys;
    private final @Nullable String operatorKey;

    OperatorKeySeeder(ApiKeys keys, @Value("${tender.security.operator-key:#{null}}") @Nullable String operatorKey) {
        this.keys = keys;
        this.operatorKey = operatorKey;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (operatorKey != null && !operatorKey.isBlank() && keys.register(operatorKey, null)) {
            log.info("Registered the configured operator API key");
        }
    }
}
