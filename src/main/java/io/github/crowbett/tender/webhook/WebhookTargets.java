package io.github.crowbett.tender.webhook;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import org.springframework.stereotype.Component;

/**
 * Where tender may send a webhook. A merchant chooses the URL, so without a check it could point tender at tender's own
 * network: a cloud metadata service, a database's admin port, another internal service (server-side request forgery).
 * Every address the host resolves to must be publicly routable, unless private networks are allowed, as only local
 * development and tests do.
 *
 * <p>The check runs when an endpoint is registered and again before each delivery, since DNS can change in between.
 * The HTTP client resolves the name once more when it connects, so a name that changes in that instant is not caught;
 * a deployment that must close that gap sends webhooks through an egress proxy that enforces the same rule.
 */
@Component
class WebhookTargets {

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

    WebhookTargets(WebhookProperties properties) {
        this.allowPrivateNetworks = properties.allowPrivateNetworks();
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
        InetAddress[] addresses;
        try {
            addresses = InetAddress.getAllByName(host);
        } catch (UnknownHostException e) {
            return Optional.of("the webhook URL's host does not resolve");
        }
        for (InetAddress address : addresses) {
            if (!isPublic(address)) {
                return Optional.of("the webhook URL's host is not a public address");
            }
        }
        return Optional.empty();
    }

    static boolean isPublic(InetAddress address) {
        return NOT_PUBLIC.stream().noneMatch(range -> range.contains(address));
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
