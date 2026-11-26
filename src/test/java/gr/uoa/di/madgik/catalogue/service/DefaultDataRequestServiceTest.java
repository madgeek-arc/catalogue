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

package gr.uoa.di.madgik.catalogue.service;

import com.sun.net.httpserver.HttpServer;
import gr.uoa.di.madgik.catalogue.config.CatalogueLibProperties;
import gr.uoa.di.madgik.catalogue.domain.DataRequest;
import gr.uoa.di.madgik.catalogue.domain.Request;
import gr.uoa.di.madgik.catalogue.http.PublicAddressGuard;
import gr.uoa.di.madgik.registry.exception.ResourceException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.util.unit.DataSize;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class DefaultDataRequestServiceTest {

    private HttpServer server;
    private final AtomicReference<String> lastRequest = new AtomicReference<>();
    private final AtomicReference<com.sun.net.httpserver.Headers> lastHeaders = new AtomicReference<>();
    private volatile long delayMillis;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            lastRequest.set(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            lastHeaders.set(exchange.getRequestHeaders());
            try {
                Thread.sleep(delayMillis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (exchange.getRequestURI().getPath().equals("/redirect")) {
                exchange.getResponseHeaders().add("Location", "http://127.0.0.1:" + server.getAddress().getPort() + "/target");
                exchange.sendResponseHeaders(302, -1);
                exchange.close();
                return;
            }
            if (exchange.getRequestURI().getPath().equals("/error")) {
                exchange.sendResponseHeaders(500, -1);
                exchange.close();
                return;
            }
            if (exchange.getRequestURI().getPath().equals("/large")) {
                byte[] large = ("\"" + "x".repeat(4096) + "\"").getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, large.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(large);
                }
                return;
            }
            byte[] body = "{\"name\":\"value\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    void requestToPrivateAddressIsRejectedWith400WithoutBeingSent() throws Exception {
        DefaultDataRequestService service = new DefaultDataRequestService(new CatalogueLibProperties());

        ResourceException e = assertThrows(ResourceException.class,
                () -> service.retrieve(dataRequest(url("/data"), null)));

        assertEquals(HttpStatus.BAD_REQUEST, e.getStatus());
        assertEquals(null, lastRequest.get());
    }

    @Test
    void cloudMetadataAddressIsRejected() {
        DefaultDataRequestService service = new DefaultDataRequestService(new CatalogueLibProperties());

        assertThrows(ResourceException.class,
                () -> service.retrieve(dataRequest("http://169.254.169.254/latest/meta-data/", null)));
    }

    @Test
    void allowedRequestExpandsParametersAndExtractsTheValue() throws Exception {
        DefaultDataRequestService service = new DefaultDataRequestService(allowingPrivateAddresses());
        DataRequest request = dataRequest(url("/items/{id}"), "$.name");
        request.setParams(Map.of("id", "42"));

        Object value = service.retrieve(request).block(Duration.ofSeconds(5));

        assertEquals("value", value);
        assertEquals("GET /items/42", lastRequest.get());
    }

    @Test
    void redirectsAreNotFollowed() throws Exception {
        DefaultDataRequestService service = new DefaultDataRequestService(allowingPrivateAddresses());

        service.retrieve(dataRequest(url("/redirect"), null)).onErrorComplete().block(Duration.ofSeconds(5));

        assertEquals("GET /redirect", lastRequest.get());
    }

    @Test
    void slowResponseFailsAfterResponseTimeout() throws Exception {
        CatalogueLibProperties properties = allowingPrivateAddresses();
        properties.getDataRequest().setResponseTimeout(Duration.ofMillis(200));
        DefaultDataRequestService service = new DefaultDataRequestService(properties);
        delayMillis = 2_000;

        assertThrows(Exception.class, () -> service.retrieve(dataRequest(url("/data"), null)).block(Duration.ofSeconds(5)));
    }

    @Test
    void nonGetRequestIsRejectedWithoutBeingSent() throws Exception {
        DefaultDataRequestService service = new DefaultDataRequestService(allowingPrivateAddresses());
        DataRequest request = dataRequest(url("/data"), null);
        request.getRequest().setMethod(HttpMethod.DELETE);

        ResourceException e = assertThrows(ResourceException.class, () -> service.retrieve(request));

        assertEquals(HttpStatus.BAD_REQUEST, e.getStatus());
        assertNull(lastRequest.get());
    }

    @Test
    void requestWithBodyIsRejectedWithoutBeingSent() throws Exception {
        DefaultDataRequestService service = new DefaultDataRequestService(allowingPrivateAddresses());
        DataRequest request = dataRequest(url("/data"), null);
        request.getRequest().setBody("{}");

        ResourceException e = assertThrows(ResourceException.class, () -> service.retrieve(request));

        assertEquals(HttpStatus.BAD_REQUEST, e.getStatus());
        assertNull(lastRequest.get());
    }

    @Test
    void missingMethodMeansGet() throws Exception {
        DefaultDataRequestService service = new DefaultDataRequestService(allowingPrivateAddresses());
        DataRequest request = dataRequest(url("/data"), null);
        request.getRequest().setMethod(null);

        service.retrieve(request).block(Duration.ofSeconds(5));

        assertEquals("GET /data", lastRequest.get());
    }

    @Test
    void onlyAllowedHeadersAreForwarded() throws Exception {
        DefaultDataRequestService service = new DefaultDataRequestService(allowingPrivateAddresses());
        DataRequest request = dataRequest(url("/data"), null);
        request.getRequest().setHeaders(Map.of(
                "accept", List.of("application/json"),
                "Authorization", List.of("Bearer secret"),
                "Cookie", List.of("SESSION=1")));

        service.retrieve(request).block(Duration.ofSeconds(5));

        assertEquals("application/json", lastHeaders.get().getFirst("Accept"));
        assertNull(lastHeaders.get().getFirst("Authorization"));
        assertNull(lastHeaders.get().getFirst("Cookie"));
    }

    @Test
    void hostOutsideAllowlistIsRejectedWithoutBeingSent() throws Exception {
        CatalogueLibProperties properties = allowingPrivateAddresses();
        properties.getDataRequest().setAllowedHosts(Set.of("api.example.org"));
        DefaultDataRequestService service = new DefaultDataRequestService(properties);

        ResourceException e = assertThrows(ResourceException.class,
                () -> service.retrieve(dataRequest(url("/data"), null)));

        assertEquals(HttpStatus.BAD_REQUEST, e.getStatus());
        assertNull(lastRequest.get());
    }

    @Test
    void hostInAllowlistIsMatchedIgnoringCase() throws Exception {
        CatalogueLibProperties properties = allowingPrivateAddresses();
        properties.getDataRequest().setAllowedHosts(Set.of("127.0.0.1", "API.Example.org"));
        DefaultDataRequestService service = new DefaultDataRequestService(properties);

        service.retrieve(dataRequest(url("/data"), null)).block(Duration.ofSeconds(5));

        assertEquals("GET /data", lastRequest.get());
    }

    @Test
    void upstreamServerErrorBecomesBadGateway() throws Exception {
        DefaultDataRequestService service = new DefaultDataRequestService(allowingPrivateAddresses());

        ResourceException e = assertThrows(ResourceException.class,
                () -> service.retrieve(dataRequest(url("/error"), null)).block(Duration.ofSeconds(5)));

        assertEquals(HttpStatus.BAD_GATEWAY, e.getStatus());
    }

    @Test
    void responseLargerThanTheLimitBecomesBadGateway() throws Exception {
        CatalogueLibProperties properties = allowingPrivateAddresses();
        properties.getDataRequest().setMaxResponseSize(DataSize.ofKilobytes(1));
        DefaultDataRequestService service = new DefaultDataRequestService(properties);

        ResourceException e = assertThrows(ResourceException.class,
                () -> service.retrieve(dataRequest(url("/large"), null)).block(Duration.ofSeconds(5)));

        assertEquals(HttpStatus.BAD_GATEWAY, e.getStatus());
    }

    @Test
    void privateAddressReachedAfterThePreRequestCheckIsRefusedWith400WithoutBeingSent() throws Exception {
        DefaultDataRequestService service =
                new DefaultDataRequestService(new CatalogueLibProperties(), passingPreRequestCheck());

        ResourceException e = assertThrows(ResourceException.class,
                () -> service.retrieve(dataRequest(url("/data"), null)).block(Duration.ofSeconds(5)));

        assertEquals(HttpStatus.BAD_REQUEST, e.getStatus());
        assertNull(lastRequest.get());
    }

    /**
     * A guard whose pre-request check passes, standing in for a host that resolved to a public address when
     * checked and to a private one when connected to (DNS rebinding).
     */
    private static PublicAddressGuard passingPreRequestCheck() {
        return new PublicAddressGuard(false) {
            @Override
            public void check(URI uri) {
                // the connect-time check still applies
            }
        };
    }

    private CatalogueLibProperties allowingPrivateAddresses() {
        CatalogueLibProperties properties = new CatalogueLibProperties();
        properties.getDataRequest().setAllowPrivateAddresses(true);
        return properties;
    }

    private String url(String path) {
        return "http://127.0.0.1:" + server.getAddress().getPort() + path;
    }

    @SuppressWarnings("deprecation") // java.net.URL keeps {variable} templates, which java.net.URI rejects
    private static DataRequest dataRequest(String url, String expression) throws Exception {
        Request request = new Request();
        request.setMethod(HttpMethod.GET);
        request.setUrl(new URL(url));
        DataRequest dataRequest = new DataRequest();
        dataRequest.setRequest(request);
        dataRequest.setParams(Map.of());
        dataRequest.setContentType("application/json");
        dataRequest.setExpression(expression);
        return dataRequest;
    }
}
