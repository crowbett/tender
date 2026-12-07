package io.github.crowbett.tender.provider;

import java.time.Instant;
import java.time.ZoneOffset;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * The provider events tender has received, by id. An event is recorded in the same transaction that publishes it as a
 * {@link CardEvent}, and the listeners apply it in that transaction too: a repeat finds the id and changes nothing, and
 * a failure while applying it rolls the id back, so the provider's retry is applied in full.
 */
@Component
class ProviderEventLog {

    private static final Logger log = LoggerFactory.getLogger(ProviderEventLog.class);

    private final JdbcClient jdbc;
    private final ApplicationEventPublisher events;

    ProviderEventLog(JdbcClient jdbc, ApplicationEventPublisher events) {
        this.jdbc = jdbc;
        this.events = events;
    }

    /** Publishes {@code event} unless it was received before; returns whether it was new. */
    @Transactional
    boolean receive(CardEvent event, Instant at) {
        int recorded = jdbc.sql("""
                        insert into provider_event (id, type, received_at) values (?, ?, ?)
                        on conflict (id) do nothing
                        """)
                .params(event.id(), event.type(), at.atOffset(ZoneOffset.UTC))
                .update();
        if (recorded == 0) {
            log.info("Provider event {} ({}) was already received", event.id(), event.type());
            return false;
        }
        events.publishEvent(event);
        return true;
    }
}
