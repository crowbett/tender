package io.github.crowbett.tender.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.github.crowbett.tender.IntegrationTest;
import io.github.crowbett.tender.TenderApi;
import io.github.crowbett.tender.TenderApi.Customer;
import io.github.crowbett.tender.TenderApi.Merchant;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.data.SpanData;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

/**
 * One trace follows a payment from the merchant's request through tender, settle and Kafka. Tender's spans are
 * collected here; settle's are not, but its event comes back to tender over Kafka carrying the trace's context, so
 * tender's consumer span in the same trace proves settle continued it.
 */
@IntegrationTest
class PaymentTracingTest {

    @Autowired
    TenderApi api;

    @Autowired
    InMemorySpanExporter spans;

    @Test
    void anAuthorisationsTraceRunsThroughSettleAndItsKafkaEventBackToTender() {
        Merchant merchant = api.openMerchant();
        Customer customer = api.openCustomer(1_000);
        String traceId = randomHex(16);

        int status = api.send(
                        MockMvcRequestBuilders.post("/api/v1/payments")
                                .header("traceparent", "00-%s-%s-01".formatted(traceId, randomHex(8)))
                                .header("Idempotency-Key", UUID.randomUUID().toString())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {"customerId": "%s", "amount": 400, "currency": "USD"}
                                        """.formatted(customer.id())),
                        merchant.apiKey())
                .status();

        assertThat(status).isEqualTo(201);
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
            List<SpanData> trace = spans.getFinishedSpanItems().stream()
                    .filter(span -> span.getTraceId().equals(traceId))
                    .toList();
            assertThat(trace)
                    .filteredOn(span -> span.getKind() == SpanKind.CONSUMER)
                    .anySatisfy(consumer ->
                            assertThat(consumer.getAttributes().toString()).contains("settle.pending-transfers"));
            assertThat(trace).extracting(SpanData::getKind).contains(SpanKind.SERVER, SpanKind.CLIENT);
        });
    }

    private static String randomHex(int bytes) {
        byte[] random = new byte[bytes];
        ThreadLocalRandom.current().nextBytes(random);
        return HexFormat.of().formatHex(random);
    }
}
