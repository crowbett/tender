package io.github.crowbett.tender.payment;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.crowbett.tender.CallbackInbox;
import io.github.crowbett.tender.Cardsim;
import io.github.crowbett.tender.Cardsim.Mode;
import io.github.crowbett.tender.Cardsim.Operation;
import io.github.crowbett.tender.IntegrationTest;
import io.github.crowbett.tender.TenderApi;
import io.github.crowbett.tender.TenderApi.Merchant;
import io.github.crowbett.tender.TenderApi.Response;
import io.github.crowbett.tender.TestcontainersConfiguration;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * The provider's signed callbacks, as the simulator sent them: tender applies one only if it is genuine and recent, only
 * once, and only as a step forward, so a callback can finish an authorisation whose call got no answer but can never
 * undo a later change.
 */
@IntegrationTest
class CardCallbackTest {

    /** Longer than the read timeout, so every try of a faulty call times out. */
    private static final long PAST_THE_TIMEOUT = 1_500;

    @Autowired
    TenderApi api;

    @Autowired
    Cardsim cardsim;

    @Autowired
    CallbackInbox inbox;

    @Autowired
    PaymentRecovery recovery;

    @Autowired
    CircuitBreaker breaker;

    @Autowired
    JdbcClient jdbc;

    @BeforeEach
    @AfterEach
    void closeTheBreaker() {
        breaker.reset();
    }

    @Test
    void aCallbackFinishesAnAuthorisationWhoseCallGotNoAnswerAndRecoveryThenCallsNobody() {
        Merchant merchant = api.openMerchant();
        String card = Cardsim.newCard();
        UUID payment = unanswered(merchant, card);

        CallbackInbox.Callback callback = inbox.await(reference(payment), "authorization.authorized");
        Response response = api.callback(callback.body(), callback.signature());

        assertThat(response.status()).isEqualTo(200);
        Response view = api.payment(merchant, payment);
        assertThat(view.text("status")).isEqualTo("AUTHORIZED");
        assertThat(view.text("expiresAt")).isNotBlank();
        expireLease(payment);
        recovery.recover();
        assertThat(cardsim.activity(card).requests(Operation.AUTHORIZE)).isEqualTo(3);
        assertThat(api.capture(merchant, payment, null).text("status")).isEqualTo("CAPTURED");
    }

    @Test
    void aDeclineCallbackDeclinesAPaymentWhoseCallGotNoAnswer() {
        Merchant merchant = api.openMerchant();
        UUID payment = unanswered(merchant, Cardsim.decliningCard());

        CallbackInbox.Callback callback = inbox.await(reference(payment), "authorization.declined");
        assertThat(api.callback(callback.body(), callback.signature()).status()).isEqualTo(200);

        Response view = api.payment(merchant, payment);
        assertThat(view.text("status")).isEqualTo("DECLINED");
        assertThat(view.text("declineReason")).isEqualTo("card_declined");
    }

    @Test
    void aRepeatedCallbackIsAcknowledgedAndRecordedOnce() {
        Merchant merchant = api.openMerchant();
        UUID payment = api.authorizedByCard(merchant, Cardsim.newCard(), 900);
        CallbackInbox.Callback callback = inbox.await(reference(payment), "authorization.authorized");

        assertThat(api.callback(callback.body(), callback.signature()).status()).isEqualTo(200);
        assertThat(api.callback(callback.body(), callback.signature()).status()).isEqualTo(200);

        assertThat(jdbc.sql("select count(*) from provider_event where id = ?")
                        .param(callback.event().path("id").asString())
                        .query(Long.class)
                        .single())
                .isEqualTo(1);
        assertThat(api.payment(merchant, payment).text("status")).isEqualTo("AUTHORIZED");
    }

    @Test
    void anExpiryCallbackExpiresThePaymentAndALateAuthorisationCallbackCannotUndoIt() {
        Merchant merchant = api.openMerchant();
        UUID payment = api.authorizedByCard(merchant, Cardsim.newCard(), 900);
        CallbackInbox.Callback authorized = inbox.await(reference(payment), "authorization.authorized");
        cardsim.expire(authorizationId(payment));

        CallbackInbox.Callback expired = inbox.await(reference(payment), "authorization.expired");
        assertThat(api.callback(expired.body(), expired.signature()).status()).isEqualTo(200);
        assertThat(api.callback(authorized.body(), authorized.signature()).status())
                .isEqualTo(200);

        assertThat(api.payment(merchant, payment).text("status")).isEqualTo("EXPIRED");
    }

    @Test
    void anExpiryCallbackThatArrivesFirstStillRecordsTheAuthorisationItEnds() {
        Merchant merchant = api.openMerchant();
        String card = Cardsim.newCard();
        UUID payment = unanswered(merchant, card);
        cardsim.expire(authorizationIdAtTheProvider(payment));

        CallbackInbox.Callback expired = inbox.await(reference(payment), "authorization.expired");
        assertThat(api.callback(expired.body(), expired.signature()).status()).isEqualTo(200);

        assertThat(api.payment(merchant, payment).text("status")).isEqualTo("EXPIRED");
        assertThat(authorizationId(payment))
                .isEqualTo(expired.event().path("authorizationId").asString());
    }

    @Test
    void anUnsignedForgedOrAlteredCallbackIsRefusedAndChangesNothing() {
        Merchant merchant = api.openMerchant();
        UUID payment = unanswered(merchant, Cardsim.newCard());
        CallbackInbox.Callback callback = inbox.await(reference(payment), "authorization.authorized");
        byte[] altered = (new String(callback.body(), StandardCharsets.UTF_8) + " ").getBytes(StandardCharsets.UTF_8);
        long now = Instant.now().getEpochSecond();

        assertThat(api.callback(callback.body(), null).problem()).isEqualTo("unauthenticated");
        assertThat(api.callback(callback.body(), sign("not-the-secret", now, callback.body()))
                        .problem())
                .isEqualTo("unauthenticated");
        assertThat(api.callback(altered, callback.signature()).problem()).isEqualTo("unauthenticated");

        assertThat(api.payment(merchant, payment).text("status")).isEqualTo("AUTHORIZING");
    }

    @Test
    void aGenuineCallbackReplayedAfterTheWindowIsRefused() {
        Merchant merchant = api.openMerchant();
        UUID payment = unanswered(merchant, Cardsim.newCard());
        CallbackInbox.Callback callback = inbox.await(reference(payment), "authorization.authorized");
        long tenMinutesAgo = Instant.now().getEpochSecond() - 600;

        Response response = api.callback(
                callback.body(),
                sign(TestcontainersConfiguration.PROVIDER_CALLBACK_SECRET, tenMinutesAgo, callback.body()));

        assertThat(response.status()).isEqualTo(401);
        assertThat(api.payment(merchant, payment).text("status")).isEqualTo("AUTHORIZING");
    }

    /**
     * Authorises {@code card} through a provider that acts on every try but times out before answering, and cannot be
     * asked what happened, so the payment is left AUTHORIZING with the provider's answer known only to its callback.
     */
    private UUID unanswered(Merchant merchant, String card) {
        cardsim.fault(card, Operation.AUTHORIZE, Mode.TIMEOUT_AFTER_ACTING, PAST_THE_TIMEOUT, 3);
        cardsim.fault(card, Operation.QUERY, Mode.FAIL, 0, 3);
        Response response = api.authorizeCard(merchant, card, 1_000);
        assertThat(response.status()).isEqualTo(503);
        UUID payment = UUID.fromString(response.text("paymentId"));
        assertThat(api.payment(merchant, payment).text("status")).isEqualTo("AUTHORIZING");
        return payment;
    }

    /** The reference tender gave the provider: its AUTHORIZE operation's id. */
    private String reference(UUID payment) {
        return jdbc.sql("select id from payment_operation where payment_id = ? and kind = 'AUTHORIZE'")
                .param(payment)
                .query(UUID.class)
                .single()
                .toString();
    }

    private String authorizationId(UUID payment) {
        return jdbc.sql("select provider_authorization_id from payment where id = ?")
                .param(payment)
                .query(String.class)
                .single();
    }

    /** The provider's id for an authorisation tender has not heard about, from the callback it sent. */
    private String authorizationIdAtTheProvider(UUID payment) {
        return inbox.await(reference(payment), "authorization.authorized")
                .event()
                .path("authorizationId")
                .asString();
    }

    private void expireLease(UUID payment) {
        jdbc.sql("update payment_operation set attempt_until = now() where payment_id = ?")
                .param(payment)
                .update();
    }

    private static String sign(String secret, long timestamp, byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update((timestamp + ".").getBytes(StandardCharsets.UTF_8));
            return "t=" + timestamp + ",v1=" + HexFormat.of().formatHex(mac.doFinal(body));
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
