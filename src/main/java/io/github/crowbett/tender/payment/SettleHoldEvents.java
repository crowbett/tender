package io.github.crowbett.tender.payment;

import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Listens to settle's pending-transfer topic for holds that expired, the one change to a payment that no merchant
 * request causes. Delivery is at least once and events may arrive after tender already knows; applying one is
 * idempotent, so duplicates change nothing.
 */
@Component
class SettleHoldEvents {

    static final String TOPIC = "settle.pending-transfers";
    private static final Logger log = LoggerFactory.getLogger(SettleHoldEvents.class);

    private final Payments payments;
    private final JsonMapper json;

    SettleHoldEvents(Payments payments, JsonMapper json) {
        this.payments = payments;
        this.json = json;
    }

    @KafkaListener(topics = TOPIC, groupId = "${tender.settle.events-group:tender.payments}")
    void on(String event) {
        JsonNode node;
        try {
            node = json.readTree(event);
        } catch (JacksonException e) {
            log.warn("Skipping an unreadable event on {}: {}", TOPIC, e.getOriginalMessage());
            return;
        }
        if ("EXPIRED".equals(node.path("type").asString(""))) {
            String pendingId = node.path("pendingId").asString("");
            if (!pendingId.isEmpty()) {
                payments.holdExpired(UUID.fromString(pendingId));
            }
        }
    }
}
