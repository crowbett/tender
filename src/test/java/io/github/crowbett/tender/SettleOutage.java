package io.github.crowbett.tender;

import eu.rekawek.toxiproxy.Proxy;
import eu.rekawek.toxiproxy.ToxiproxyClient;
import java.io.IOException;
import java.io.UncheckedIOException;
import org.testcontainers.toxiproxy.ToxiproxyContainer;

/**
 * The Toxiproxy proxy tender reaches settle through. Cutting it fails tender's settle calls as a network failure
 * would, while settle itself, and the test bank's direct connection to it, carry on.
 */
public final class SettleOutage {

    private static final int PROXY_PORT = 8666;

    private final Proxy proxy;
    private final String baseUrl;

    private SettleOutage(Proxy proxy, String baseUrl) {
        this.proxy = proxy;
        this.baseUrl = baseUrl;
    }

    static SettleOutage create(ToxiproxyContainer toxiproxy, String settleAddress) throws IOException {
        Proxy proxy = new ToxiproxyClient(toxiproxy.getHost(), toxiproxy.getControlPort())
                .createProxy("settle", "0.0.0.0:" + PROXY_PORT, settleAddress);
        return new SettleOutage(proxy, "http://" + toxiproxy.getHost() + ":" + toxiproxy.getMappedPort(PROXY_PORT));
    }

    /** Where tender is told settle is. */
    String baseUrl() {
        return baseUrl;
    }

    /** Drops every connection to settle and refuses new ones. */
    public void begin() {
        try {
            proxy.disable();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public void end() {
        try {
            proxy.enable();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
