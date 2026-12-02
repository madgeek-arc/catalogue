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

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import gr.uoa.di.madgik.catalogue.config.CatalogueLibProperties;
import gr.uoa.di.madgik.catalogue.config.CatalogueLibProperties.OnUnavailable;
import gr.uoa.di.madgik.catalogue.domain.*;
import gr.uoa.di.madgik.catalogue.domain.types.UrlProperties;
import gr.uoa.di.madgik.catalogue.exception.ValidationException;
import gr.uoa.di.madgik.catalogue.exception.ValidationException.Reason;
import gr.uoa.di.madgik.catalogue.http.PublicAddressGuard;
import gr.uoa.di.madgik.registry.domain.FacetFilter;
import gr.uoa.di.madgik.registry.domain.Paging;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.OutputStream;
import java.net.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Strict URL checks under load, against local servers that answer late, never answer, refuse HEAD, stream endless
 * bodies, redirect in a loop, refuse, drop or reset connections, or answer with error statuses. Checks that every
 * URL gets the expected outcome and the expected requests under both {@code on-unavailable} settings, that the
 * requests of one submission stay within the configured concurrency, that a submission whose checks outlast its
 * time budget fails within it and closes its connections, that endless bodies are left unread, that concurrent
 * submissions through one validator don't affect each other, and that no connection stays open afterwards.
 *
 * <p>Requests in flight are counted on the client, as logical requests: a closed socket can outlive its request
 * briefly.
 *
 * <p>Tagged {@code stress} and left out of the default build; run with {@code mvn test -Pstress}.
 */
@Tag("stress")
class ModelResponseValidatorStressTest {

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(1);
    private static final Duration RESPONSE_TIMEOUT = Duration.ofSeconds(1);
    private static final int CONCURRENCY = 8;
    private static final long ENDLESS_BODY_MAX_BYTES = 8 * 1024 * 1024;

    private static final List<String> HEAD = List.of("HEAD");
    private static final List<String> HEAD_THEN_GET = List.of("HEAD", "GET bytes=0-0");

    /**
     * A kind of URL behaviour, the reason its check fails with under {@code reject} ({@code null} if it passes), and
     * the requests the server receives for it ({@code null} if the server isn't an HTTP server). Under
     * {@code accept}, {@link Reason#UNAVAILABLE} passes too.
     */
    private enum Kind {
        OK(null, HEAD),
        SLOW_WITHIN_TIMEOUT(null, HEAD),
        SLOW_PAST_TIMEOUT(Reason.UNAVAILABLE, HEAD),
        NEVER_ANSWERS(Reason.UNAVAILABLE, HEAD),
        NOT_FOUND(Reason.STATUS, HEAD_THEN_GET),
        GONE(Reason.STATUS, HEAD_THEN_GET),
        FORBIDDEN(Reason.STATUS, HEAD_THEN_GET),
        SERVER_ERROR(Reason.UNAVAILABLE, HEAD_THEN_GET),
        BAD_GATEWAY(Reason.UNAVAILABLE, HEAD_THEN_GET),
        SERVICE_UNAVAILABLE(Reason.UNAVAILABLE, HEAD_THEN_GET),
        TOO_MANY_REQUESTS(Reason.UNAVAILABLE, HEAD),
        HEAD_405(null, HEAD_THEN_GET),
        HEAD_501(null, HEAD_THEN_GET),
        HEAD_403(null, HEAD_THEN_GET),
        HEAD_405_GET_404(Reason.STATUS, HEAD_THEN_GET),
        HEAD_405_ENDLESS_BODY(null, HEAD_THEN_GET),
        // the first request and max-redirects (5) hops, all HEAD; the last redirect is the answer
        REDIRECT_LOOP(Reason.STATUS, Collections.nCopies(6, "HEAD")),
        CONNECTION_REFUSED(Reason.UNAVAILABLE, null),
        ACCEPTS_BUT_SILENT(Reason.UNAVAILABLE, null),
        CLOSES_WITHOUT_ANSWER(Reason.UNAVAILABLE, null),
        RESETS_CONNECTION(Reason.UNAVAILABLE, null);

        private final Reason reasonUnderReject;
        private final List<String> requests;

        Kind(Reason reasonUnderReject, List<String> requests) {
            this.reasonUnderReject = reasonUnderReject;
            this.requests = requests;
        }

        Reason expected(OnUnavailable policy) {
            return policy == OnUnavailable.ACCEPT && reasonUnderReject == Reason.UNAVAILABLE ? null : reasonUnderReject;
        }
    }

    private record CheckedUrl(String field, String url, Kind kind) {
    }

    /** An endless body the client stopped reading: bytes the server wrote, and how long it kept writing. */
    private record AbandonedBody(long bytes, Duration writing) {
    }

    private final ModelService modelService = mock(ModelService.class);
    private final CountDownLatch release = new CountDownLatch(1);
    private final List<Socket> heldSockets = new CopyOnWriteArrayList<>();
    private final List<AbandonedBody> abandonedBodies = new CopyOnWriteArrayList<>();
    /** Requests received by the HTTP server, by submission and URL index. */
    private final Map<String, List<String>> requestsByUrl = new ConcurrentHashMap<>();
    private final AtomicInteger inFlight = new AtomicInteger();
    private final AtomicInteger maxInFlight = new AtomicInteger();
    private final Map<String, AtomicInteger> inFlightBySubmission = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> maxInFlightBySubmission = new ConcurrentHashMap<>();
    private final AtomicInteger openChannels = new AtomicInteger();

    private HttpServer server;
    private ExecutorService serverThreads;
    private ExecutorService socketThreads;
    private ServerSocket silentSocket;
    private ServerSocket closingSocket;
    private ServerSocket resettingSocket;
    /** Bound but not listening, so connections to its port are refused and the port can't be reused meanwhile. */
    private Socket closedPortHolder;

    @BeforeEach
    void startServers() throws IOException {
        serverThreads = Executors.newVirtualThreadPerTaskExecutor();
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 1024);
        server.setExecutor(serverThreads);
        server.createContext("/", this::handle);
        server.start();

        socketThreads = Executors.newVirtualThreadPerTaskExecutor();
        silentSocket = listen(heldSockets::add);
        closingSocket = listen(ModelResponseValidatorStressTest::close);
        resettingSocket = listen(socket -> {
            try {
                // reads the request line, then resets the connection instead of answering
                socket.getInputStream().read(new byte[64]);
                socket.setSoLinger(true, 0);
            } catch (IOException ignored) {
                // closed below either way
            }
            close(socket);
        });
        closedPortHolder = new Socket();
        closedPortHolder.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));

        warmUp();
    }

    @AfterEach
    void stopServers() throws IOException {
        release.countDown();
        server.stop(0);
        serverThreads.shutdownNow();
        silentSocket.close();
        closingSocket.close();
        resettingSocket.close();
        closedPortHolder.close();
        for (Socket socket : heldSockets) {
            socket.close();
        }
        socketThreads.shutdownNow();
    }

    /**
     * Loads and compiles the client and server paths before the measured runs, so the first requests of a test
     * don't pay for it, then resets what the tests measure.
     */
    private void warmUp() {
        List<CheckedUrl> urls = new ArrayList<>();
        int i = 0;
        for (Kind kind : List.of(Kind.OK, Kind.SLOW_WITHIN_TIMEOUT, Kind.NOT_FOUND, Kind.HEAD_405, Kind.REDIRECT_LOOP,
                Kind.CONNECTION_REFUSED, Kind.CLOSES_WITHOUT_ANSWER, Kind.RESETS_CONNECTION)) {
            for (int copy = 0; copy < CONCURRENCY; copy++, i++) {
                urls.add(new CheckedUrl("u" + i, url(kind, "warm-up", i), kind));
            }
        }
        stubModel(urls.size());
        reportedFailures(validator(OnUnavailable.REJECT, Duration.ofSeconds(20)), urls);
        awaitNoOpenChannels();
        requestsByUrl.clear();
        inFlightBySubmission.clear();
        maxInFlightBySubmission.clear();
        maxInFlight.set(0);
    }

    @Test
    void largeMixedSubmissionGetsTheExpectedOutcomeForEveryUrl() {
        for (OnUnavailable policy : OnUnavailable.values()) {
            String submission = "mixed-" + policy;
            List<CheckedUrl> urls = urls(submission, 6);
            ModelResponseValidator validator = validator(policy, Duration.ofSeconds(30));
            stubModel(urls.size());

            long start = System.nanoTime();
            Map<String, Reason> reported = reportedFailures(validator, urls);
            long elapsed = millisSince(start);

            assertEquals(expectedFailures(urls, policy), reported, policy.name());
            assertExpectedRequests(submission, urls);
            assertTrue(elapsed < 20_000, policy + " took " + elapsed + " ms");
            assertTrue(maxInFlightBySubmission.get(submission).get() <= CONCURRENCY,
                    "in flight: " + maxInFlightBySubmission.get(submission));
            System.out.printf("%s: %d URLs checked in %d ms, %d failed, at most %d requests in flight%n", policy,
                    urls.size(), elapsed, reported.size(), maxInFlightBySubmission.get(submission).get());
        }
        assertEndlessBodiesAbandoned(2 * 6);
        awaitNoOpenChannels();
    }

    @Test
    void urlsBeyondTheTimeBudgetFailWithinItAndTheirConnectionsAreClosed() throws IOException {
        for (OnUnavailable policy : OnUnavailable.values()) {
            String submission = "budget-" + policy;
            // the silent server never answers, and the response timeout outlasts the budget
            List<CheckedUrl> urls = new ArrayList<>();
            for (int i = 0; i < 40; i++) {
                urls.add(new CheckedUrl("u" + i, url(Kind.ACCEPTS_BUT_SILENT, submission, i), Kind.ACCEPTS_BUT_SILENT));
            }
            ModelResponseValidator validator = validator(policy, Duration.ofSeconds(1), p ->
                    p.getModel().getValidation().getUrl().setResponseTimeout(Duration.ofSeconds(30)));
            stubModel(urls.size());
            int heldBefore = heldSockets.size();

            long start = System.nanoTime();
            Map<String, Reason> reported = reportedFailures(validator, urls);
            long elapsed = millisSince(start);

            assertEquals(40, reported.size(), policy.name());
            assertTrue(reported.values().stream().allMatch(reason -> reason == Reason.TIMEOUT), reported.toString());
            assertTrue(elapsed < 3_000, policy + " took " + elapsed + " ms");
            assertTrue(maxInFlightBySubmission.get(submission).get() <= CONCURRENCY);
            // the budget cancelled every request in flight, and the client closed their connections
            assertEquals(0, inFlightBySubmission.get(submission).get());
            List<Socket> held = List.copyOf(heldSockets.subList(heldBefore, heldSockets.size()));
            assertFalse(held.isEmpty());
            for (Socket socket : held) {
                assertClosedByClient(socket);
            }
            System.out.printf("budget %s: 40 URLs failed as timeout after %d ms, %d connections closed%n", policy,
                    elapsed, held.size());
        }
        awaitNoOpenChannels();
    }

    @Test
    void concurrentSubmissionsDontAffectEachOther() throws Exception {
        int submissions = 16;
        ModelResponseValidator validator = validator(OnUnavailable.REJECT, Duration.ofSeconds(30));
        int urlsPerSubmission = Kind.values().length * 2;
        stubModel(urlsPerSubmission);

        List<Future<Map<String, Reason>>> results = new ArrayList<>();
        List<List<CheckedUrl>> submitted = new ArrayList<>();
        long start = System.nanoTime();
        try (ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int s = 0; s < submissions; s++) {
                List<CheckedUrl> urls = urls("concurrent-" + s, 2);
                submitted.add(urls);
                results.add(callers.submit(() -> reportedFailures(validator, urls)));
            }
            for (int s = 0; s < submissions; s++) {
                assertEquals(expectedFailures(submitted.get(s), OnUnavailable.REJECT),
                        results.get(s).get(60, TimeUnit.SECONDS), "submission " + s);
            }
        }
        long elapsed = millisSince(start);

        for (int s = 0; s < submissions; s++) {
            assertExpectedRequests("concurrent-" + s, submitted.get(s));
            assertTrue(maxInFlightBySubmission.get("concurrent-" + s).get() <= CONCURRENCY,
                    "submission " + s + " in flight: " + maxInFlightBySubmission.get("concurrent-" + s));
        }
        assertTrue(elapsed < 30_000, "took " + elapsed + " ms");
        assertEndlessBodiesAbandoned(submissions * 2);
        awaitNoOpenChannels();
        System.out.printf("%d concurrent submissions of %d URLs in %d ms, at most %d requests in flight%n",
                submissions, urlsPerSubmission, elapsed, maxInFlight.get());
    }

    // -------------------------------------------------------------------------
    // URLs and expectations
    // -------------------------------------------------------------------------

    /** {@code copies} URLs of every kind, each distinct, tagged with the submission. */
    private List<CheckedUrl> urls(String submission, int copies) {
        List<CheckedUrl> urls = new ArrayList<>();
        int i = 0;
        for (int copy = 0; copy < copies; copy++) {
            for (Kind kind : Kind.values()) {
                urls.add(new CheckedUrl("u" + i, url(kind, submission, i), kind));
                i++;
            }
        }
        return urls;
    }

    private String url(Kind kind, String submission, int i) {
        return switch (kind) {
            case OK -> httpUrl("/status/200", submission, i);
            case SLOW_WITHIN_TIMEOUT -> httpUrl("/slow/50", submission, i);
            case SLOW_PAST_TIMEOUT -> httpUrl("/slow/3000", submission, i);
            case NEVER_ANSWERS -> httpUrl("/hang", submission, i);
            case NOT_FOUND -> httpUrl("/status/404", submission, i);
            case GONE -> httpUrl("/status/410", submission, i);
            case FORBIDDEN -> httpUrl("/status/403", submission, i);
            case SERVER_ERROR -> httpUrl("/status/500", submission, i);
            case BAD_GATEWAY -> httpUrl("/status/502", submission, i);
            case SERVICE_UNAVAILABLE -> httpUrl("/status/503", submission, i);
            case TOO_MANY_REQUESTS -> httpUrl("/status/429", submission, i);
            case HEAD_405 -> httpUrl("/head/405/206", submission, i);
            case HEAD_501 -> httpUrl("/head/501/200", submission, i);
            case HEAD_403 -> httpUrl("/head/403/200", submission, i);
            case HEAD_405_GET_404 -> httpUrl("/head/405/404", submission, i);
            case HEAD_405_ENDLESS_BODY -> httpUrl("/endless", submission, i);
            case REDIRECT_LOOP -> httpUrl("/loop", submission, i);
            case CONNECTION_REFUSED -> socketUrl(closedPortHolder.getLocalPort(), submission, i);
            case ACCEPTS_BUT_SILENT -> socketUrl(silentSocket.getLocalPort(), submission, i);
            case CLOSES_WITHOUT_ANSWER -> socketUrl(closingSocket.getLocalPort(), submission, i);
            case RESETS_CONNECTION -> socketUrl(resettingSocket.getLocalPort(), submission, i);
        };
    }

    private String httpUrl(String path, String submission, int i) {
        return "http://127.0.0.1:" + server.getAddress().getPort() + path + "?" + key(submission, i);
    }

    private static String socketUrl(int port, String submission, int i) {
        return "http://127.0.0.1:" + port + "/" + submission + "/" + i;
    }

    private static String key(String submission, int i) {
        return "submission=" + submission + "&i=" + i;
    }

    private static Map<String, Reason> expectedFailures(List<CheckedUrl> urls, OnUnavailable policy) {
        Map<String, Reason> expected = new LinkedHashMap<>();
        for (CheckedUrl url : urls) {
            Reason reason = url.kind().expected(policy);
            if (reason != null) {
                expected.put(url.url(), reason);
            }
        }
        return expected;
    }

    private void assertExpectedRequests(String submission, List<CheckedUrl> urls) {
        for (int i = 0; i < urls.size(); i++) {
            Kind kind = urls.get(i).kind();
            if (kind.requests != null) {
                assertEquals(kind.requests, requestsByUrl.get(key(submission, i)), submission + " " + i + " " + kind);
            }
        }
    }

    /** Validates a resource holding the URLs and returns the reported failures by URL, in field order. */
    private static Map<String, Reason> reportedFailures(ModelResponseValidator validator, List<CheckedUrl> urls) {
        LinkedHashMap<String, Object> resource = new LinkedHashMap<>();
        urls.forEach(url -> resource.put(url.field(), url.url()));
        Map<String, Reason> reported = new LinkedHashMap<>();
        try {
            validator.validate(resource, "stress-model");
        } catch (ValidationException e) {
            assertNotNull(e.getInvalidUrls(), e.getMessage());
            e.getInvalidUrls().forEach(invalid -> reported.put(invalid.url(), invalid.reason()));
        }
        return reported;
    }

    private void assertEndlessBodiesAbandoned(int expected) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (abandonedBodies.size() < expected && System.nanoTime() < deadline) {
            sleep(50);
        }
        assertEquals(expected, abandonedBodies.size(), "endless bodies whose connection was closed");
        for (AbandonedBody body : abandonedBodies) {
            assertTrue(body.bytes() < ENDLESS_BODY_MAX_BYTES, "bytes written before the close: " + body.bytes());
            assertTrue(body.writing().toMillis() < 1_000, "kept writing for " + body.writing().toMillis() + " ms");
        }
    }

    /** Reads past the unanswered request; the client closed the connection if the stream then ends. */
    private static void assertClosedByClient(Socket socket) throws IOException {
        socket.setSoTimeout(1_000);
        try {
            byte[] buffer = new byte[4096];
            int read;
            do {
                read = socket.getInputStream().read(buffer);
            } while (read > 0);
            assertEquals(-1, read);
        } catch (SocketException e) {
            // a reset closes it too
            assertTrue(String.valueOf(e.getMessage()).contains("reset"), e.toString());
        }
    }

    private void awaitNoOpenChannels() {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (openChannels.get() > 0 && System.nanoTime() < deadline) {
            sleep(20);
        }
        assertEquals(0, openChannels.get(), "client connections still open");
    }

    // -------------------------------------------------------------------------
    // Validator and model
    // -------------------------------------------------------------------------

    private ModelResponseValidator validator(OnUnavailable policy, Duration totalTimeout) {
        return validator(policy, totalTimeout, p -> {
        });
    }

    private ModelResponseValidator validator(OnUnavailable policy, Duration totalTimeout,
                                             Consumer<CatalogueLibProperties> customizer) {
        CatalogueLibProperties properties = new CatalogueLibProperties();
        properties.getModel().getValidation().setBaseUrl("http://localhost:8080");
        properties.getModel().getValidation().setAllowPrivateAddresses(true);
        CatalogueLibProperties.UrlCheckProperties url = properties.getModel().getValidation().getUrl();
        url.setConnectTimeout(CONNECT_TIMEOUT);
        url.setResponseTimeout(RESPONSE_TIMEOUT);
        url.setConcurrency(CONCURRENCY);
        url.setTotalTimeout(totalTimeout);
        url.setOnUnavailable(policy);
        customizer.accept(properties);
        return new ModelResponseValidator(modelService, properties, JsonMapper.builder().build(),
                new PublicAddressGuard(true), this::countChannels, this::countRequestsInFlight);
    }

    private HttpClient countChannels(HttpClient client) {
        return client.doOnChannelInit((observer, channel, address) -> {
            openChannels.incrementAndGet();
            channel.closeFuture().addListener(future -> openChannels.decrementAndGet());
        });
    }

    /**
     * Counts requests in flight, per submission, as the client sees them. A server can't tell when a client gives up
     * on a request, so it would count abandoned requests too. A request is counted out as soon as it ends, before
     * its result reaches the caller, which may start the next request right away.
     */
    private BiFunction<HttpMethod, URI, Mono<Integer>> countRequestsInFlight(
            BiFunction<HttpMethod, URI, Mono<Integer>> request) {
        return (method, uri) -> Mono.defer(() -> {
            String submission = submissionOf(uri);
            enter(submission);
            AtomicBoolean left = new AtomicBoolean();
            Runnable leave = () -> {
                if (left.compareAndSet(false, true)) {
                    leave(submission);
                }
            };
            return request.apply(method, uri).doOnEach(signal -> leave.run()).doOnCancel(leave);
        });
    }

    @SuppressWarnings("unchecked")
    private void stubModel(int fieldCount) {
        List<UiField> fields = new ArrayList<>();
        for (int i = 0; i < fieldCount; i++) {
            UrlProperties strict = new UrlProperties();
            strict.setStrictValidation(true);
            TypeInfo typeInfo = new TypeInfo();
            typeInfo.setType(FieldType.url);
            typeInfo.setProperties(strict);
            UiField field = new UiField();
            field.setName("u" + i);
            field.setLabel(StyledString.of("u" + i));
            field.setTypeInfo(typeInfo);
            field.setSubFields(List.of());
            fields.add(field);
        }
        Section group = new Section();
        group.setName("group");
        group.setFields(fields);
        Section section = new Section();
        section.setName("section");
        section.setSubSections(List.of(group));
        Model model = new Model();
        model.setId("stress-model");
        model.setSections(List.of(section));

        Paging<Model> browsing = mock(Paging.class);
        when(browsing.getResults()).thenReturn(List.of(model));
        when(modelService.browse(any(FacetFilter.class))).thenReturn(browsing);
    }

    // -------------------------------------------------------------------------
    // Server behaviours
    // -------------------------------------------------------------------------

    private void handle(HttpExchange exchange) {
        try {
            String query = exchange.getRequestURI().getQuery();
            if (query != null) {
                String range = exchange.getRequestHeaders().getFirst("Range");
                requestsByUrl.computeIfAbsent(query, k -> new CopyOnWriteArrayList<>())
                        .add(range == null ? exchange.getRequestMethod() : exchange.getRequestMethod() + " " + range);
            }
            String[] path = exchange.getRequestURI().getPath().substring(1).split("/");
            boolean head = exchange.getRequestMethod().equals("HEAD");
            switch (path[0]) {
                case "status" -> respond(exchange, Integer.parseInt(path[1]));
                case "slow" -> {
                    sleep(Long.parseLong(path[1]));
                    respond(exchange, 200);
                }
                case "hang" -> {
                    awaitRelease();
                    respond(exchange, 200);
                }
                case "head" -> respond(exchange, Integer.parseInt(head ? path[1] : path[2]));
                case "endless" -> {
                    if (head) {
                        respond(exchange, 405);
                    } else {
                        streamEndlessBody(exchange);
                    }
                }
                case "loop" -> {
                    exchange.getResponseHeaders().add("Location", exchange.getRequestURI().toString());
                    respond(exchange, 302);
                }
                default -> respond(exchange, 404);
            }
        } catch (IOException e) {
            // the client went away
        } finally {
            exchange.close();
        }
    }

    private void streamEndlessBody(HttpExchange exchange) throws IOException {
        byte[] chunk = new byte[64 * 1024];
        long written = 0;
        exchange.sendResponseHeaders(200, 0);
        long start = System.nanoTime();
        try {
            OutputStream body = exchange.getResponseBody();
            // stops on its own far beyond the bound the test asserts, in case the client did read it
            while (release.getCount() > 0 && written < 1024L * ENDLESS_BODY_MAX_BYTES) {
                body.write(chunk);
                written += chunk.length;
            }
        } catch (IOException e) {
            abandonedBodies.add(new AbandonedBody(written, Duration.ofNanos(System.nanoTime() - start)));
        }
    }

    private static void respond(HttpExchange exchange, int status) throws IOException {
        exchange.sendResponseHeaders(status, -1);
    }

    /** The submission a URL belongs to: its {@code submission} parameter, or else its first path segment. */
    private static String submissionOf(URI uri) {
        String query = uri.getQuery();
        if (query != null) {
            for (String parameter : query.split("&")) {
                if (parameter.startsWith("submission=")) {
                    return parameter.substring("submission=".length());
                }
            }
        }
        return uri.getPath().substring(1).split("/")[0];
    }

    private void enter(String submission) {
        maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
        int current = inFlightBySubmission.computeIfAbsent(submission, s -> new AtomicInteger()).incrementAndGet();
        maxInFlightBySubmission.computeIfAbsent(submission, s -> new AtomicInteger()).accumulateAndGet(current, Math::max);
    }

    private void leave(String submission) {
        inFlight.decrementAndGet();
        inFlightBySubmission.get(submission).decrementAndGet();
    }

    /** Listens on a loopback port and hands every accepted connection to {@code onAccept}. */
    private ServerSocket listen(Consumer<Socket> onAccept) throws IOException {
        ServerSocket socket = new ServerSocket(0, 1024, InetAddress.getLoopbackAddress());
        socketThreads.submit(() -> {
            while (!socket.isClosed()) {
                try {
                    Socket connection = socket.accept();
                    socketThreads.submit(() -> onAccept.accept(connection));
                } catch (IOException | RejectedExecutionException e) {
                    return;
                }
            }
        });
        return socket;
    }

    private static void close(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
            // closed either way
        }
    }

    private void awaitRelease() {
        try {
            release.await(60, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static long millisSince(long start) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
