package io.github.crowbett.tender.webhook;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.impl.classic.HttpClientBuilder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.http.client.ClientHttpRequestFactoryBuilder;
import org.springframework.boot.http.client.HttpComponentsClientHttpRequestFactoryBuilder;
import org.springframework.stereotype.Component;

/**
 * Where tender may send a webhook. A merchant chooses the URL, so without a check it could point tender at tender's own
 * network: a cloud metadata service, a database's admin port, another internal service (server-side request forgery).
 * Every address the host resolves to must be publicly routable, unless private networks are allowed, as only local
 * development and tests do.
 *
 * <p>The check runs when an endpoint is registered, to tell the merchant at once, and on every delivery inside the
 * HTTP client's own DNS lookup, so the addresses checked are the addresses connected to. A name that answers with a
 * public address when checked and a private one when connected to (DNS rebinding) is refused too.
 */
@Component
class WebhookTargets {

    static final String NOT_PUBLIC_REASON = "the webhook URL's host is not a public address";

    /** Ranges that are not publicly routable (IANA's special-purpose registries), by first address and prefix length. */
    private static final List<Range> NOT_PUBLIC = Stream.of(
                    "0.0.0.0/8",
                    "10.0.0.0/8",
                    "100.64.0.0/10",
                    "127.0.0.0/8",
                    "169.254.0.0/16",
                    "172.16.0.0/12",
                    "192.0.0.0/24",
                    "192.0.2.0/24",
                    "192.168.0.0/16",
                    "198.18.0.0/15",
                    "198.51.100.0/24",
                    "203.0.113.0/24",
                    "224.0.0.0/4",
                    "240.0.0.0/4",
                    "::/128",
                    "::1/128",
                    "::ffff:0:0/96",
                    "64:ff9b::/96",
                    "100::/64",
                    "2001:db8::/32",
                    "fc00::/7",
                    "fe80::/10",
                    "fec0::/10",
                    "ff00::/8")
            .map(Range::parse)
            .toList();

    private final boolean allowPrivateNetworks;
    private final Lookup lookup;

    @Autowired
    WebhookTargets(WebhookProperties properties) {
        this(properties, InetAddress::getAllByName);
    }

    WebhookTargets(WebhookProperties properties, Lookup lookup) {
        this.allowPrivateNetworks = properties.allowPrivateNetworks();
        this.lookup = lookup;
    }

    /** Why tender will not send to this URL's host, or empty if it may. */
    Optional<String> refusal(URI url) {
        if (allowPrivateNetworks) {
            return Optional.empty();
        }
        String host = url.getHost();
        if (host == null) {
            return Optional.of("the webhook URL has no host");
        }
        try {
            addresses(host);
            return Optional.empty();
        } catch (NotPublicAddressException e) {
            return Optional.of(NOT_PUBLIC_REASON);
        } catch (UnknownHostException e) {
            return Optional.of("the webhook URL's host does not resolve");
        }
    }

    /**
     * Requests that connect only to addresses tender may send to, checked in the lookup the connection uses. The
     * client's own retries are off: each request is one recorded attempt, and the outbox decides when to try again.
     */
    HttpComponentsClientHttpRequestFactoryBuilder requestFactory() {
        return ClientHttpRequestFactoryBuilder.httpComponents()
                .withDnsResolver(new Resolver())
                .withHttpClientCustomizer(HttpClientBuilder::disableAutomaticRetries);
    }

    private InetAddress[] addresses(String host) throws UnknownHostException {
        InetAddress[] addresses = lookup.addresses(host);
        if (!allowPrivateNetworks) {
            for (InetAddress address : addresses) {
                if (!isPublic(address)) {
                    throw new NotPublicAddressException();
                }
            }
        }
        return addresses;
    }

    static boolean isPublic(InetAddress address) {
        return NOT_PUBLIC.stream().noneMatch(range -> range.contains(address));
    }

    /** Resolves a host name to its addresses: the system's resolver, or a test's. */
    @FunctionalInterface
    interface Lookup {
        InetAddress[] addresses(String host) throws UnknownHostException;
    }

    /** A host with any address tender may not send to fails to connect, as if it did not resolve at all. */
    static final class NotPublicAddressException extends UnknownHostException {

        private static final long serialVersionUID = 1L;

        NotPublicAddressException() {
            super(NOT_PUBLIC_REASON);
        }
    }

    private final class Resolver implements DnsResolver {

        @Override
        public InetAddress[] resolve(String host) throws UnknownHostException {
            return addresses(host);
        }

        @Override
        public String resolveCanonicalHostname(String host) throws UnknownHostException {
            return resolve(host)[0].getCanonicalHostName();
        }
    }

    private static final class Range {

        private final byte[] first;
        private final int prefixLength;

        private Range(byte[] first, int prefixLength) {
            this.first = first;
            this.prefixLength = prefixLength;
        }

        static Range parse(String cidr) {
            int slash = cidr.indexOf('/');
            return new Range(
                    InetAddress.ofLiteral(cidr.substring(0, slash)).getAddress(),
                    Integer.parseInt(cidr.substring(slash + 1)));
        }

        boolean contains(InetAddress address) {
            byte[] bytes = address.getAddress();
            if (bytes.length != first.length) {
                return false;
            }
            for (int bit = 0; bit < prefixLength; bit++) {
                int mask = 0x80 >>> (bit % 8);
                if ((bytes[bit / 8] & mask) != (first[bit / 8] & mask)) {
                    return false;
                }
            }
            return true;
        }
    }
}
