/*
 * Copyright 2021-2026 OpenAIRE AMKE
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package gr.uoa.di.madgik.catalogue.http;

import reactor.netty.http.client.HttpClient;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.regex.Pattern;

/**
 * Decides whether a URL taken from a request may be fetched by the server: only {@code http} and
 * {@code https} URLs whose host resolves exclusively to public addresses. Loopback, wildcard, private,
 * link-local (including cloud metadata endpoints), carrier-grade NAT, multicast, IPv6 unique-local and
 * IPv6 transition addresses that embed an IPv4 address are refused, as are numeric hosts written in any
 * form other than a canonical dotted quad.
 *
 * <p>{@link #check(URI)} runs before a request is sent and gives an early, descriptive refusal. The HTTP
 * client resolves the host again when it connects, so {@link #applyTo(HttpClient)} must also be used on
 * the client: it checks the addresses actually being connected to, which covers DNS rebinding and every
 * redirect hop. {@link #checkWithoutResolving(URI)} is the same pre-request check without the DNS lookup,
 * for clients that leave resolution to the connect-time check. Neither check applies when requests go
 * through an HTTP proxy, since the proxy resolves the target.
 */
public class PublicAddressGuard {

    /** A host made only of numeric labels (decimal, octal or hex), which resolvers may parse differently. */
    private static final Pattern NUMERIC_HOST =
            Pattern.compile("^(0x[0-9a-f]*|[0-9]+)(\\.(0x[0-9a-f]*|[0-9]+))*\\.?$", Pattern.CASE_INSENSITIVE);

    private static final Pattern CANONICAL_IPV4 =
            Pattern.compile("^(25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])(\\.(25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])){3}$");

    private final boolean allowPrivateAddresses;

    /**
     * @param allowPrivateAddresses when {@code true}, only the scheme is checked
     */
    public PublicAddressGuard(boolean allowPrivateAddresses) {
        this.allowPrivateAddresses = allowPrivateAddresses;
    }

    /**
     * Checks the scheme, the host and, unless private addresses are allowed, every address the host resolves to.
     *
     * @throws BlockedUrlException if the URL may not be fetched
     */
    public void check(URI uri) {
        checkWithoutResolving(uri);
        if (allowPrivateAddresses || isAddressLiteral(uri.getHost())) {
            return;
        }
        InetAddress[] addresses;
        try {
            addresses = InetAddress.getAllByName(uri.getHost());
        } catch (UnknownHostException e) {
            throw new BlockedUrlException("Host could not be resolved: " + uri.getHost());
        }
        for (InetAddress address : addresses) {
            if (!isPublic(address)) {
                throw new BlockedUrlException("URL points to a non-public address: " + uri);
            }
        }
    }

    /**
     * Checks the scheme and the host without a DNS lookup: unless private addresses are allowed, a numeric host
     * must be a canonical dotted quad, and a host written as an IP address must be public. Addresses of host
     * names are left to the connect-time check of {@link #applyTo(HttpClient)}.
     *
     * @throws BlockedUrlException if the URL may not be fetched
     */
    public void checkWithoutResolving(URI uri) {
        String scheme = uri.getScheme();
        if (scheme == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))) {
            throw new BlockedUrlException("Only http and https URLs are allowed: " + uri);
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new BlockedUrlException("URL has no host: " + uri);
        }
        if (allowPrivateAddresses) {
            return;
        }
        if (NUMERIC_HOST.matcher(host).matches() && !CANONICAL_IPV4.matcher(host).matches()) {
            throw new BlockedUrlException("Numeric hosts must be written as a dotted-decimal IPv4 address: " + uri);
        }
        if (isAddressLiteral(host)) {
            InetAddress address;
            try {
                // an address literal is parsed, not looked up
                address = InetAddress.getByName(host);
            } catch (UnknownHostException e) {
                throw new BlockedUrlException("URL has an invalid address: " + uri);
            }
            if (!isPublic(address)) {
                throw new BlockedUrlException("URL points to a non-public address: " + uri);
            }
        }
    }

    private static boolean isAddressLiteral(String host) {
        return CANONICAL_IPV4.matcher(host).matches() || host.startsWith("[");
    }

    /**
     * Returns whether the URL may be fetched, without throwing.
     */
    public boolean allows(URI uri) {
        try {
            check(uri);
            return true;
        } catch (BlockedUrlException e) {
            return false;
        }
    }

    /**
     * Returns whether the URL passes {@link #checkWithoutResolving(URI)}, without throwing.
     */
    public boolean allowsWithoutResolving(URI uri) {
        try {
            checkWithoutResolving(uri);
            return true;
        } catch (BlockedUrlException e) {
            return false;
        }
    }

    /**
     * Returns the client configured to refuse connections to non-public addresses, failing them with a
     * {@link BlockedUrlException} (wrapped by the caller's HTTP stack), or the client unchanged when private
     * addresses are allowed.
     */
    public HttpClient applyTo(HttpClient client) {
        return allowPrivateAddresses ? client : client.resolvedAddressesSelector(PublicAddressSelector.INSTANCE);
    }

    static boolean isPublic(InetAddress address) {
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                || address.isSiteLocalAddress() || address.isMulticastAddress()) {
            return false;
        }
        byte[] bytes = address.getAddress();
        if (address instanceof Inet4Address) {
            int first = bytes[0] & 0xff;
            int second = bytes[1] & 0xff;
            int third = bytes[2] & 0xff;
            // 0.0.0.0/8, 100.64.0.0/10 (carrier-grade NAT), 192.0.0.0/24, 192.88.99.0/24 (6to4 relay),
            // 198.18.0.0/15, 240.0.0.0/4
            return first != 0
                    && !(first == 100 && second >= 64 && second <= 127)
                    && !(first == 192 && second == 0 && third == 0)
                    && !(first == 192 && second == 88 && third == 99)
                    && !(first == 198 && (second == 18 || second == 19))
                    && first < 240;
        }
        if (address instanceof Inet6Address) {
            int first = bytes[0] & 0xff;
            int second = bytes[1] & 0xff;
            int third = bytes[2] & 0xff;
            int fourth = bytes[3] & 0xff;
            // Only 2000::/3 global unicast, which leaves out IPv4-compatible, NAT64 and SIIT addresses,
            // minus 2001::/32 (Teredo), 2001:db8::/32 (documentation) and 2002::/16 (6to4).
            boolean globalUnicast = (first & 0xe0) == 0x20;
            boolean teredo = first == 0x20 && second == 0x01 && third == 0 && fourth == 0;
            boolean documentation = first == 0x20 && second == 0x01 && third == 0x0d && fourth == 0xb8;
            boolean sixToFour = first == 0x20 && second == 0x02;
            return globalUnicast && !teredo && !documentation && !sixToFour;
        }
        return false;
    }
}
