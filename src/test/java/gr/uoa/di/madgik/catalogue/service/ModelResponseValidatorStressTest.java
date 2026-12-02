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
import org.springframework.http.HttpMethod;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Mono;
import java.net.URI;
import java.util.function.BiFunction;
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
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Strict URL checks under load, against local servers that answer late, never answer, refuse HEAD, stream endless
 * bodies, redirect in a loop, refuse connections, or answer with error statuses. Checks that every URL gets the
 * expected outcome under both {@code on-unavailable} settings, that checks of one submission stay within the
 * configured concurrency, that a submission never takes much longer than its time budget, and that concurrent
 * submissions through one validator don't affect each other.
 *
 * <p>Tagged {@code stress} and left out of the default build; run with
 * {@code mvn test -Dgroups=stress -DexcludedGroups=}.
 */
@Tag("stress")
class ModelResponseValidatorStressTest {

    private static final Duration CONNECT_TIMEOUT = Duration.ofMillis(500);
    private static final Duration RESPONSE_TIMEOUT = Duration.ofMillis(500);
    private static final int CONCURRENCY = 8;

    /**
     * A kind of URL behaviour and the reason its check fails with under {@code reject}, or {@code null} if it
     * passes. Under {@code accept}, {@link Reason#UNAVAILABLE} passes too.
     */
    private enum Kind {
        OK(null),
        SLOW_WITHIN_TIMEOUT(null),
        SLOW_PAST_TIMEOUT(Reason.UNAVAILABLE),
        NEVER_ANSWERS(Reason.UNAVAILABLE),
        NOT_FOUND(Reason.STATUS),
        GONE(Reason.STATUS),
        FORBIDDEN(Reason.STATUS),
        SERVER_ERROR(Reason.UNAVAILABLE),
        BAD_GATEWAY(Reason.UNAVAILABLE),
        SERVICE_UNAVAILABLE(Reason.UNAVAILABLE),
        TOO_MANY_REQUESTS(Reason.UNAVAILABLE),
        HEAD_405(null),
        HEAD_501(null),
        HEAD_403(null),
        HEAD_405_GET_404(Reason.STATUS),
        HEAD_405_ENDLESS_BODY(null),
        REDIRECT_LOOP(Reason.STATUS),
        CONNECTION_REFUSED(Reason.UNAVAILABLE),
        ACCEPTS_BUT_SILENT(Reason.UNAVAILABLE),
        CLOSES_WITHOUT_ANSWER(Reason.UNAVAILABLE);

        private final Reason reasonUnderReject;

        Kind(Reason reasonUnderReject) {
            this.reasonUnderReject = reasonUnderReject;
        }

        Reason expected(OnUnavailable policy) {
            return policy == OnUnavailable.ACCEPT && reasonUnderReject == Reason.UNAVAILABLE ? null : reasonUnderReject;
        }
    }

    private record CheckedUrl(String field, String url, Kind kind) {
    }

    private final ModelService modelService = mock(ModelService.class);
    private final CountDownLatch release = new CountDownLatch(1);
    private final List<Socket> heldSockets = new CopyOnWriteArrayList<>();
    private final AtomicInteger endlessBodiesAbandoned = new AtomicInteger();
    private final AtomicInteger inFlight = new AtomicInteger();
    private final AtomicInteger maxInFlight = new AtomicInteger();
    private final Map<String, AtomicInteger> inFlightBySubmission = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> maxInFlightBySubmission = new ConcurrentHashMap<>();

    private HttpServer server;
    private ServerSocket silentSocket;
    private ServerSocket closingSocket;
    private int closedPort;
    private ExecutorService socketThreads;

    @BeforeEach
    void startServers() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 1024);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", this::handle);
        server.start();

        socketThreads = Executors.newVirtualThreadPerTaskExecutor();
        silentSocket = new ServerSocket(0, 1024, InetAddress.getLoopbackAddress());
        socketThreads.submit(() -> acceptLoop(silentSocket, heldSockets::add));
        closingSocket = new ServerSocket(0, 1024, InetAddress.getLoopbackAddress());
        socketThreads.submit(() -> acceptLoop(closingSocket, socket -> {
            try {
                socket.close();
            } catch (IOException ignored) {
                // closed either way
            }
        }));
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            closedPort = socket.getLocalPort();
        }
    }

    @AfterEach
    void stopServers() throws IOException {
        release.countDown();
        server.stop(0);
        silentSocket.close();
        closingSocket.close();
        for (Socket socket : heldSockets) {
            socket.close();
        }
        socketThreads.shutdownNow();
    }

    @Test
    void largeMixedSubmissionGetsTheExpectedOutcomeForEveryUrl() {
        for (OnUnavailable policy : OnUnavailable.values()) {
            List<CheckedUrl> urls = urls("mixed-" + policy, 6);
            ModelResponseValidator validator = validator(policy, Duration.ofSeconds(20));
            stubModel(urls.size());

            long start = System.nanoTime();
            Map<String, Reason> reported = reportedFailures(validator, urls);
            long elapsed = millisSince(start);

            assertEquals(expectedFailures(urls, policy), reported, policy.name());
            assertTrue(elapsed < 10_000, policy + " took " + elapsed + " ms");
            assertTrue(maxInFlightBySubmission.get("mixed-" + policy).get() <= CONCURRENCY,
                    "in flight: " + maxInFlightBySubmission.get("mixed-" + policy));
            System.out.printf("%s: %d URLs checked in %d ms, %d failed, at most %d requests in flight%n", policy, urls.size(),
                    elapsed, reported.size(), maxInFlightBySubmission.get("mixed-" + policy).get());
        }
        awaitEndlessBodiesAbandoned(2 * 6);
    }

    @Test
    void urlsBeyondTheTimeBudgetFailUnderEitherPolicy() {
        for (OnUnavailable policy : OnUnavailable.values()) {
            // each check outlasts the budget, so none completes
            List<CheckedUrl> urls = new ArrayList<>();
            for (int i = 0; i < 40; i++) {
                urls.add(new CheckedUrl("u" + i, httpUrl("/slow/3000", "budget-" + policy, i), Kind.SLOW_PAST_TIMEOUT));
            }
            ModelResponseValidator validator = validator(policy, Duration.ofSeconds(1), p ->
                    p.getModel().getValidation().getUrl().setResponseTimeout(Duration.ofSeconds(5)));
            stubModel(urls.size());

            long start = System.nanoTime();
            Map<String, Reason> reported = reportedFailures(validator, urls);
            long elapsed = millisSince(start);

            assertEquals(40, reported.size(), policy.name());
            assertTrue(reported.values().stream().allMatch(reason -> reason == Reason.TIMEOUT), reported.toString());
            assertTrue(elapsed < 2_000, policy + " took " + elapsed + " ms");
            assertTrue(maxInFlightBySubmission.get("budget-" + policy).get() <= CONCURRENCY);
            System.out.printf("budget %s: 40 URLs failed as timeout after %d ms%n", policy, elapsed);
        }
    }

    @Test
    void concurrentSubmissionsDontAffectEachOther() throws Exception {
        int submissions = 16;
        ModelResponseValidator validator = validator(OnUnavailable.REJECT, Duration.ofSeconds(20));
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
                assertEquals(expectedFailures(submitted.get(s), OnUnavailable.REJECT), results.get(s).get(30, TimeUnit.SECONDS),
                        "submission " + s);
            }
        }
        long elapsed = millisSince(start);

        for (int s = 0; s < submissions; s++) {
            assertTrue(maxInFlightBySubmission.get("concurrent-" + s).get() <= CONCURRENCY,
                    "submission " + s + " in flight: " + maxInFlightBySubmission.get("concurrent-" + s));
        }
        assertTrue(elapsed < 15_000, "took " + elapsed + " ms");
        awaitEndlessBodiesAbandoned(submissions * 2);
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
            case SLOW_WITHIN_TIMEOUT -> httpUrl("/slow/100", submission, i);
            case SLOW_PAST_TIMEOUT -> httpUrl("/slow/1500", submission, i);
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
            case CONNECTION_REFUSED -> "http://127.0.0.1:" + closedPort + "/" + submission + "/" + i;
            case ACCEPTS_BUT_SILENT -> "http://127.0.0.1:" + silentSocket.getLocalPort() + "/" + submission + "/" + i;
            case CLOSES_WITHOUT_ANSWER -> "http://127.0.0.1:" + closingSocket.getLocalPort() + "/" + submission + "/" + i;
        };
    }

    private String httpUrl(String path, String submission, int i) {
        return "http://127.0.0.1:" + server.getAddress().getPort() + path + "?submission=" + submission + "&i=" + i;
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
        ModelResponseValidator validator = new ModelResponseValidator(modelService, properties,
                JsonMapper.builder().build(), new PublicAddressGuard(true));
        countRequestsInFlight(validator);
        return validator;
    }

    /**
     * Counts the validator's requests in flight, per submission, as the client sees them. A server can't tell
     * when a client gives up on a request, so it would count abandoned requests too.
     */
    @SuppressWarnings("unchecked")
    private void countRequestsInFlight(ModelResponseValidator validator) {
        BiFunction<HttpMethod, URI, Mono<Integer>> request =
                (BiFunction<HttpMethod, URI, Mono<Integer>>) ReflectionTestUtils.getField(validator, "statusRequest");
        BiFunction<HttpMethod, URI, Mono<Integer>> counted = (method, uri) -> Mono.defer(() -> {
            String submission = submissionOf(uri);
            enter(submission);
            AtomicBoolean left = new AtomicBoolean();
            Runnable leave = () -> {
                if (left.compareAndSet(false, true)) {
                    leave(submission);
                }
            };
            // counted out before the result moves on, since the next check may start as soon as it does
            return request.apply(method, uri).doOnEach(signal -> leave.run()).doOnCancel(leave);
        });
        ReflectionTestUtils.setField(validator, "statusRequest", counted);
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

    private void handle(HttpExchange exchange) throws IOException {
        try {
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

    private void streamEndlessBody(HttpExchange exchange) {
        byte[] chunk = new byte[64 * 1024];
        try {
            exchange.sendResponseHeaders(200, 0);
            OutputStream body = exchange.getResponseBody();
            while (release.getCount() > 0) {
                body.write(chunk);
            }
        } catch (IOException e) {
            endlessBodiesAbandoned.incrementAndGet();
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

    private static void acceptLoop(ServerSocket socket, Consumer<Socket> onAccept) {
        while (!socket.isClosed()) {
            try {
                onAccept.accept(socket.accept());
            } catch (IOException e) {
                return;
            }
        }
    }

    private void awaitEndlessBodiesAbandoned(int expected) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (endlessBodiesAbandoned.get() < expected && System.nanoTime() < deadline) {
            sleep(50);
        }
        assertEquals(expected, endlessBodiesAbandoned.get(), "endless bodies whose connection was closed");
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
