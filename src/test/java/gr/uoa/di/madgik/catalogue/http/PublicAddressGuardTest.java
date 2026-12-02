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

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.URI;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PublicAddressGuardTest {

    private final PublicAddressGuard guard = new PublicAddressGuard(false);

    @ParameterizedTest
    @ValueSource(strings = {"127.0.0.1", "0.0.0.0", "10.1.2.3", "172.16.0.1", "192.168.1.1", "169.254.169.254",
            "100.64.0.1", "224.0.0.1", "240.0.0.1", "::1", "fe80::1", "fd00::1", "::ffff:127.0.0.1"})
    void nonPublicAddressesAreRefused(String address) throws Exception {
        assertFalse(PublicAddressGuard.isPublic(InetAddress.getByName(address)));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "::127.0.0.1",                          // IPv4-compatible
            "64:ff9b::7f00:1",                      // NAT64 well-known prefix -> 127.0.0.1
            "64:ff9b::a00:1",                       // NAT64 -> 10.0.0.1
            "64:ff9b:1::a9fe:a9fe",                 // NAT64 local-use prefix -> 169.254.169.254
            "::ffff:0:7f00:1",                      // SIIT
            "2002:7f00:1::",                        // 6to4 -> 127.0.0.1
            "2001:0:4136:e378:8000:63bf:3fff:fdd2", // Teredo
            "2001:db8::1",                          // documentation
            "100::1",                               // discard-only
            "fec0::1",                              // deprecated site-local
            "192.88.99.1"                           // 6to4 relay anycast
    })
    void transitionAndReservedAddressesAreRefused(String address) throws Exception {
        assertFalse(PublicAddressGuard.isPublic(InetAddress.getByName(address)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"8.8.8.8", "1.1.1.1", "2001:4860:4860::8888", "2a00:1450:4001:80b::200e"})
    void publicAddressesAreAllowed(String address) throws Exception {
        assertTrue(PublicAddressGuard.isPublic(InetAddress.getByName(address)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://0177.0.0.1/", "http://2130706433/", "http://0x7f000001/", "http://017700000001/",
            "http://127.000.000.001/", "http://8.8.010.8/"})
    void nonCanonicalNumericHostsAreBlocked(String url) {
        BlockedUrlException e = assertThrows(BlockedUrlException.class, () -> guard.check(URI.create(url)));
        assertTrue(e.getMessage().startsWith("Numeric hosts"), e.getMessage());
    }

    @Test
    void ipv4MappedLiteralIsBlocked() {
        assertThrows(BlockedUrlException.class, () -> guard.check(URI.create("http://[::ffff:127.0.0.1]/")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://127.0.0.1/", "http://localhost:8080/x", "http://169.254.169.254/latest/meta-data/",
            "http://[::1]/", "http://10.0.0.5/"})
    void urlsToNonPublicHostsAreBlocked(String url) {
        assertThrows(BlockedUrlException.class, () -> guard.check(URI.create(url)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"file:///etc/passwd", "ftp://example.org/", "gopher://example.org/", "http:///nohost"})
    void otherSchemesAndHostlessUrlsAreBlocked(String url) {
        assertThrows(BlockedUrlException.class, () -> guard.check(URI.create(url)));
    }

    @Test
    void literalPublicAddressIsAllowedWithoutLookup() {
        assertDoesNotThrow(() -> guard.check(URI.create("https://8.8.8.8/")));
    }

    @Test
    void optOutChecksOnlyTheScheme() {
        PublicAddressGuard permissive = new PublicAddressGuard(true);

        assertDoesNotThrow(() -> permissive.check(URI.create("http://127.0.0.1:8080/")));
        assertThrows(BlockedUrlException.class, () -> permissive.check(URI.create("file:///etc/passwd")));
    }

    @Test
    void allowsReportsTheCheckWithoutThrowing() {
        assertFalse(guard.allows(URI.create("http://127.0.0.1/")));
        assertTrue(guard.allows(URI.create("https://8.8.8.8/")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://127.0.0.1/", "http://169.254.169.254/latest/meta-data/", "http://[::1]/",
            "http://[::ffff:10.0.0.1]/", "http://0x7f000001/", "file:///etc/passwd", "http:///nohost"})
    void checkWithoutResolvingRefusesNonPublicLiteralsAndInvalidUrls(String url) {
        assertThrows(BlockedUrlException.class, () -> guard.checkWithoutResolving(URI.create(url)));
    }

    @Test
    void checkWithoutResolvingLeavesHostNamesToTheConnectTimeCheck() {
        // neither name is looked up: one resolves to loopback, the other does not exist
        assertDoesNotThrow(() -> guard.checkWithoutResolving(URI.create("http://localhost:8080/")));
        assertDoesNotThrow(() -> guard.checkWithoutResolving(URI.create("https://no-such-host.invalid/")));
        assertDoesNotThrow(() -> guard.checkWithoutResolving(URI.create("https://8.8.8.8/")));
    }

    @Test
    void allowsWithoutResolvingReportsTheCheckWithoutThrowing() {
        assertFalse(guard.allowsWithoutResolving(URI.create("http://10.0.0.5/")));
        assertTrue(guard.allowsWithoutResolving(URI.create("https://no-such-host.invalid/")));
    }
}
