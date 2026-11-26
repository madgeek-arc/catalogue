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

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.netty.http.client.HttpClient;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Connects a real client to a loopback server. Any request that arrives means a non-public address was reached
 * past the connect-time check, which is what DNS rebinding or a parser mismatch with the early check would do.
 */
class PublicAddressSelectorTest {

    private HttpServer server;
    private final AtomicInteger requests = new AtomicInteger();

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            requests.incrementAndGet();
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @ParameterizedTest
    @ValueSource(strings = {"127.0.0.1", "localhost", "[::ffff:127.0.0.1]"})
    void connectionToLoopbackIsRefusedBeforeAnyRequestIsSent(String host) {
        HttpClient client = new PublicAddressGuard(false).applyTo(HttpClient.create());

        Throwable error = assertThrows(Throwable.class, () -> get(client, host));

        assertBlocked(error);
        assertEquals(0, requests.get());
    }

    @Test
    void clientIsLeftUnchangedWhenPrivateAddressesAreAllowed() {
        HttpClient client = new PublicAddressGuard(true).applyTo(HttpClient.create());

        get(client, "127.0.0.1");

        assertEquals(1, requests.get());
    }

    @Test
    void publicAddressesAreKeptAsResolved() throws Exception {
        List<SocketAddress> addresses = List.of(
                new InetSocketAddress(InetAddress.getByName("8.8.8.8"), 443),
                new InetSocketAddress(InetAddress.getByName("2001:4860:4860::8888"), 443));

        assertSame(addresses, PublicAddressSelector.INSTANCE.apply(null, addresses));
    }

    @Test
    void anyNonPublicAddressRefusesTheWholeHost() throws Exception {
        List<SocketAddress> addresses = List.of(
                new InetSocketAddress(InetAddress.getByName("8.8.8.8"), 443),
                new InetSocketAddress(InetAddress.getByName("10.0.0.1"), 443));

        assertThrows(BlockedUrlException.class, () -> PublicAddressSelector.INSTANCE.apply(null, addresses));
    }

    @Test
    void unresolvedAddressIsRefused() {
        List<SocketAddress> addresses = List.of(InetSocketAddress.createUnresolved("example.org", 443));

        assertThrows(BlockedUrlException.class, () -> PublicAddressSelector.INSTANCE.apply(null, addresses));
    }

    private void get(HttpClient client, String host) {
        client.get()
                .uri("http://" + host + ":" + server.getAddress().getPort() + "/")
                .responseSingle((response, body) -> body.asString().defaultIfEmpty(""))
                .block(Duration.ofSeconds(10));
    }

    private static void assertBlocked(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof BlockedUrlException) {
                assertTrue(t.getMessage().contains("non-public"), t.getMessage());
                return;
            }
        }
        fail("Expected a BlockedUrlException in the cause chain, got " + error);
    }
}
