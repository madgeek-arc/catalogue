/*
 * Copyright 2021-2026 OpenAIRE AMKE
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package gr.uoa.di.madgik.catalogue.service;

import gr.uoa.di.madgik.catalogue.config.CatalogueLibProperties;
import gr.uoa.di.madgik.catalogue.domain.*;
import gr.uoa.di.madgik.catalogue.domain.types.*;
import gr.uoa.di.madgik.registry.service.ResourceValidator;
import gr.uoa.di.madgik.catalogue.dto.IdLabel;
import gr.uoa.di.madgik.catalogue.exception.ValidationException;
import gr.uoa.di.madgik.registry.domain.FacetFilter;
import io.netty.channel.ChannelOption;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Lazy;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import org.springframework.web.util.UriComponentsBuilder;
import org.springframework.web.util.UriUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import io.netty.handler.ssl.SslHandshakeTimeoutException;
import io.netty.resolver.dns.DnsNameResolverTimeoutException;
import reactor.netty.http.client.PrematureCloseException;
import javax.net.ssl.SSLException;
import gr.uoa.di.madgik.catalogue.http.BlockedUrlException;
import gr.uoa.di.madgik.catalogue.http.PublicAddressGuard;
import reactor.netty.http.client.HttpClientRequest;
import reactor.netty.http.client.HttpClientResponse;
import reactor.netty.http.Http11SslContextSpec;
import reactor.netty.http.client.HttpClient;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.core.type.TypeReference;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeoutException;
import java.util.function.BiFunction;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

public class ModelResponseValidator implements ResourceValidator {

    private static final Logger logger = LoggerFactory.getLogger(ModelResponseValidator.class);

    private final ModelService modelService;
    private final CatalogueLibProperties properties;
    private final ObjectMapper objectMapper;

    /**
     * State of the validation run by the current thread. The validator is a shared singleton, so this can't be kept
     * in plain fields.
     */
    private final ThreadLocal<ValidationContext> context = new ThreadLocal<>();

    /**
     * The strict URL checks collected while walking the fields of a resource, keyed by URL so each distinct URL is
     * checked once. It also locates every field of the resource's model, by id and by name, and keeps the resource
     * root and the composite entries enclosing the field being validated, so the value of any other field can be
     * read relative to it.
     */
    private static final class ValidationContext {
        private final Map<String, PendingUrlCheck> pendingUrlChecks = new LinkedHashMap<>();
        private final Map<String, List<FieldLocation>> fieldsById = new HashMap<>();
        private final Map<String, List<FieldLocation>> fieldsByName = new HashMap<>();
        /** Innermost entry first. */
        private final Deque<EntryScope> scopes = new ArrayDeque<>();
        private Object root;

        private ValidationContext(Model model) {
            if (model.getSections() != null) {
                indexSections(model.getSections(), List.of());
            }
        }

        private void indexSections(List<Section> sections, List<Section> enclosing) {
            for (Section section : sections) {
                List<Section> chain = append(enclosing, section);
                if (section.getFields() != null) {
                    indexFields(section.getFields(), chain, List.of());
                }
                if (section.getSubSections() != null) {
                    indexSections(section.getSubSections(), chain);
                }
            }
        }

        private void indexFields(List<UiField> fields, List<Section> sections, List<UiField> composites) {
            for (UiField field : fields) {
                FieldLocation location = new FieldLocation(field, sections, composites);
                if (field.getId() != null) {
                    fieldsById.computeIfAbsent(field.getId(), _ -> new ArrayList<>()).add(location);
                }
                if (field.getName() != null) {
                    fieldsByName.computeIfAbsent(field.getName(), _ -> new ArrayList<>()).add(location);
                }
                if (field.getSubFields() != null && !field.getSubFields().isEmpty()) {
                    indexFields(field.getSubFields(), sections, append(composites, field));
                }
            }
        }

        private static <E> List<E> append(List<E> list, E element) {
            List<E> appended = new ArrayList<>(list);
            appended.add(element);
            return List.copyOf(appended);
        }
    }

    /**
     * Where a field sits in the model: the sections and the composite fields enclosing it, outermost first.
     */
    private record FieldLocation(UiField field, List<Section> sections, List<UiField> composites) {
    }

    /**
     * A composite entry being validated: the composite field and the entry object.
     */
    private record EntryScope(UiField composite, Object entry) {
    }

    /**
     * A strict URL to check, parsed but not yet checked against the address guard.
     */
    private record PendingUrlCheck(UiField field, String url, URI uri) {
    }

    private enum UrlCheckOutcome { OK, INVALID_STATUS, UNKNOWN_HOST, BLOCKED, UNAVAILABLE, NOT_CHECKED, ERROR }

    private record UrlCheckResult(PendingUrlCheck check, UrlCheckOutcome outcome, Integer status, String detail) {
    }

    private final PublicAddressGuard urlGuard;
    private final HttpClient urlCheckClient;
    /**
     * Requests a URL with the given method and returns its status code, after any redirects followed.
     */
    private final BiFunction<HttpMethod, URI, Mono<Integer>> statusRequest;
    private final WebClient vocabularyClient;

    public ModelResponseValidator(@Lazy ModelService modelService,
                                  CatalogueLibProperties properties,
                                  ObjectMapper objectMapper) {
        this(modelService, properties, objectMapper,
                new PublicAddressGuard(properties.getModel().getValidation().isAllowPrivateAddresses()));
    }

    ModelResponseValidator(ModelService modelService,
                           CatalogueLibProperties properties,
                           ObjectMapper objectMapper,
                           PublicAddressGuard urlGuard) {
        this(modelService, properties, objectMapper, urlGuard, UnaryOperator.identity());
    }

    /**
     * @param urlClientCustomizer applied to the HTTP client of URL checks before the timeouts, the redirect policy
     *                            and the address guard
     */
    ModelResponseValidator(ModelService modelService,
                           CatalogueLibProperties properties,
                           ObjectMapper objectMapper,
                           PublicAddressGuard urlGuard,
                           UnaryOperator<HttpClient> urlClientCustomizer) {
        this(modelService, properties, objectMapper, urlGuard, urlClientCustomizer, UnaryOperator.identity());
    }

    /**
     * @param urlClientCustomizer     applied to the HTTP client of URL checks before the timeouts, the redirect
     *                                policy and the address guard
     * @param statusRequestDecorator  wraps the function that requests a URL with a method and returns its status
     */
    ModelResponseValidator(ModelService modelService,
                           CatalogueLibProperties properties,
                           ObjectMapper objectMapper,
                           PublicAddressGuard urlGuard,
                           UnaryOperator<HttpClient> urlClientCustomizer,
                           UnaryOperator<BiFunction<HttpMethod, URI, Mono<Integer>>> statusRequestDecorator) {
        this.modelService = modelService;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.urlGuard = urlGuard;
        // Redirects are followed only to URLs the guard allows, and every connection, including redirect hops,
        // is refused unless it goes to a public address. Every connection is closed once the status is read, so
        // connections aren't pooled.
        CatalogueLibProperties.UrlCheckProperties urlChecks = properties.getModel().getValidation().getUrl();
        this.urlCheckClient = urlGuard.applyTo(urlClientCustomizer.apply(HttpClient.newConnection())
                .followRedirect((request, response) -> isAllowedRedirect(request, response))
                .responseTimeout(urlChecks.getResponseTimeout())
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, Math.toIntExact(urlChecks.getConnectTimeout().toMillis()))
                .secure(spec -> spec.sslContext(Http11SslContextSpec.forClient())
                        .handshakeTimeout(urlChecks.getConnectTimeout()))
                .headers(headers -> headers
                        .set(HttpHeaders.USER_AGENT, urlChecks.getUserAgent())
                        .set(HttpHeaders.ACCEPT, "*/*")));
        this.statusRequest = statusRequestDecorator.apply(this::requestStatusLine);
        // Vocabulary hosts come from the model or catalogue-lib.model.validation.base-url, not from submitted values,
        // and may be private. Redirects are followed within the same origin, or to URLs the guard allows.
        this.vocabularyClient = WebClient.builder()
                .clientConnector(new ReactorClientHttpConnector(
                        HttpClient.create()
                                .followRedirect((request, response) -> isAllowedVocabularyRedirect(request, response))
                                .responseTimeout(Duration.ofSeconds(10))
                                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 10000)
                ))
                .build();
    }

    private boolean isAllowedRedirect(HttpClientRequest request, HttpClientResponse response) {
        if (request.redirectedFrom().length >= properties.getModel().getValidation().getUrl().getMaxRedirects()) {
            return false;
        }
        URI target = redirectTarget(request, response);
        // runs on an event loop, so without a DNS lookup; the target's addresses are checked when connecting
        return target != null && urlGuard.allowsWithoutResolving(target);
    }

    private boolean isAllowedVocabularyRedirect(HttpClientRequest request, HttpClientResponse response) {
        URI target = redirectTarget(request, response);
        return target != null
                && (isSameOrigin(URI.create(request.resourceUrl()), target) || urlGuard.allows(target));
    }

    /**
     * Returns the absolute URL a redirect response points to, or {@code null} if the response is not a redirect
     * or its location is malformed.
     */
    private static URI redirectTarget(HttpClientRequest request, HttpClientResponse response) {
        int status = response.status().code();
        String location = response.responseHeaders().get(HttpHeaders.LOCATION);
        if (status < 300 || status >= 400 || location == null) {
            return null;
        }
        try {
            return URI.create(request.resourceUrl()).resolve(location);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    static boolean isSameOrigin(URI a, URI b) {
        return a.getScheme() != null && a.getScheme().equalsIgnoreCase(b.getScheme())
                && a.getHost() != null && a.getHost().equalsIgnoreCase(b.getHost())
                && effectivePort(a) == effectivePort(b);
    }

    private static int effectivePort(URI uri) {
        if (uri.getPort() != -1) {
            return uri.getPort();
        }
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    // Email regex pattern (RFC 5322 simplified)
    private static final Pattern URL_SCHEME = Pattern.compile("[A-Za-z][A-Za-z0-9+.-]*:");
    private static final int MAX_ECHOED_VALUE_LENGTH = 100;

    private static final Pattern EMAIL_PATTERN = Pattern.compile(
            "^[a-zA-Z0-9_+&*-]+(?:\\.[a-zA-Z0-9_+&*-]+)*@(?:[a-zA-Z0-9-]+\\.)+[a-zA-Z]{2,7}$"
    );

    // Phone number pattern (supports various formats)
    // Matches: +30 123 456 7890, (123) 456-7890, 123-456-7890, 1234567890, etc.
    private static final Pattern PHONE_PATTERN = Pattern.compile(
            "^(((\\+)|(00))[1-9]\\d{0,2}( )?)?((\\(\\d{2,4}\\))|\\d{2,4})[- .]?\\d{2,4}[- .]?\\d{3,5}$"
    );

    private static final Pattern URL_PATTERN = Pattern.compile(
            "^https?://[^\\s/$.?#][^\\s]*$"
    );

    private static final String[] DATE_FORMATS = {
            "yyyy-MM-dd",
            "dd/MM/yyyy",
//          "MM/dd/yyyy",   // American format - ambiguous with dd/MM/yyyy for inputs like "01/03/1995"
            "dd-MM-yyyy",
            "yyyy/MM/dd",
            "dd.MM.yyyy",
    };

    /**
     * Validates a {@link T resource} based on its {@link Model}.
     *
     * @param resource         The {@link Object resource} to validate.
     * @param resourceTypeName The resourceType name to search for the resource's {@link Model}.
     * @return {@link T}
     */
    public <T> T validate(T resource, String resourceTypeName) {
        if (properties.getModel().getValidation().isEnabled()) {

            if (logger.isDebugEnabled()) {
                try {
                    logger.debug("Validating resource: {}", objectMapper.writeValueAsString(resource));
                } catch (JacksonException _) {
                    // ignore
                }
            }

            FacetFilter ff = new FacetFilter();
            ff.addFilter("resourceType", resourceTypeName);
            List<Model> models = modelService.browse(ff).getResults();
            if (models == null || models.isEmpty()) {
                logger.warn("Could not find model to validate resource : [resourceType={}]", resourceTypeName);
                return resource;
            } else if (models.size() != 1) {
                // multiple Models can legitimately share a resourceType (e.g. configuration_template_instance);
                // there's no reliable discriminator yet, so skip validation rather than rejecting the write
                logger.warn("Found more than one models, skipping validation : [resourceType={}]", resourceTypeName);
                return resource;
            }
            return validate(resource, models.getFirst());
        }
        return resource;
    }

    /**
     * Validates a {@link T resource} against an explicitly given {@link Model}, instead of looking the model up by
     * resource type. Use this when several models share the same resourceType and the caller knows which one applies
     * (e.g. configuration template instances).
     *
     * @param resource the {@link Object resource} to validate.
     * @param model    the {@link Model} to validate the resource against.
     * @return {@link T}
     */
    public <T> T validate(T resource, Model model) {
        if (!properties.getModel().getValidation().isEnabled()) {
            return resource;
        }
        ValidationContext previous = context.get();
        ValidationContext current = new ValidationContext(model);
        context.set(current);
        try {
            validateResourceAgainstModel(resource, model.getSections());
            T validated = validateSections(resource, model.getSections());
            runUrlChecks(current.pendingUrlChecks.values());
            return validated;
        } finally {
            if (previous == null) {
                context.remove();
            } else {
                context.set(previous);
            }
        }
    }

    /**
     * Validates the given {@link Object obj} against the model defined by the provided sections,
     * ensuring that no extra or unexpected fields are present.
     *
     * @param obj      The {@link Object object} to validate.
     * @param sections the {@link List}<{@link Section}> defining the allowed fields in the model
     * @param <T>      the type of the object being validated
     */
    private <T> void validateResourceAgainstModel(T obj, List<Section> sections) {
        resourceToModelValidation(objectMapper.convertValue(obj, LinkedHashMap.class), sections);
    }

    /**
     * Validates the {@link Object obj} against a list of sections.
     *
     * @param obj      The {@link Object object} to validate.
     * @param sections {@link List}<{@link Section}>
     * @param <T>
     * @return {@link T}
     */
    private <T> T validateSections(T obj, List<Section> sections) {
        LinkedHashMap<?, ?> root = objectMapper.convertValue(obj, LinkedHashMap.class);
        ValidationContext ctx = context.get();
        if (ctx != null) {
            ctx.root = root;
        }
        return objectMapper.convertValue(validateSections(root, sections, null), new TypeReference<T>() {});
    }

    /**
     * Validates the {@link Object obj} against a list of sections, keeping track of the current path followed.
     *
     * @param obj      The {@link Object object} to validate.
     * @param sections {@link List}<{@link Section}>
     * @param path     keeps track of the path followed in the {@link Object obj} (for displaying more detailed errors).
     * @param <T>
     * @return {@link T}
     */
    private <T> T validateSections(T obj, List<Section> sections, Deque<String> path) {
        if (path == null) {
            path = new ArrayDeque<>();
        }
        for (Section section : sections) {
            path.push(section.getName());
            if (section.getSubSections() != null) {
                // if section is contained as a field in the data object
                if (obj instanceof LinkedHashMap<?, ?> data && data.get(section.getName()) != null) {
                    validateSections(data.get(section.getName()), section.getSubSections(), path);
                } else {
                    validateSections(obj, section.getSubSections(), path);
                }
            }
            if (section.getFields() != null) {
                validateFields(obj, section.getFields(), true, path);
            }
            path.pop();
        }
        return obj;
    }

    /**
     * Validates the fields of an object against their definitions.
     * <p>
     * A composite field holds a single entry or a list of entries, each one an object of its subfields.
     * Mandatory subfields are enforced only in entries where at least one subfield holds a value, so an optional
     * composite may be left empty while a partly filled entry is rejected. {@code false} and {@code 0} count as
     * values; a subfield that is absent, null, blank, or an empty list or object does not, and neither do keys that
     * are not subfields. An entry that holds a value but is not an object is rejected. Entries without any value are
     * removed, and a composite left without entries is set to null.
     *
     * @param object    The {@link Object object} to validate.
     * @param fields    {@link List}<{@link UiField}>
     * @param mandatory whether mandatory fields are enforced in this object.
     * @param path      keeps track of the path of every field for displaying errors.
     * @return true if every field is empty
     */
    private boolean validateFields(Object object, List<UiField> fields, boolean mandatory, Deque<String> path) {
        boolean empty = true;
        if (object == null) {
            return true;
        }

        for (UiField field : fields) {
            boolean fieldEmpty = true;
            path.push(fieldDisplayName(field));
            Object value = null;
            if (object instanceof LinkedHashMap<?, ?> map) {
                value = map.get(field.getName());
            }
            if (field.getSubFields() != null && !field.getSubFields().isEmpty()) {
                if (value instanceof List<?> entries) {
                    List<Object> filledEntries = new ArrayList<>();
                    for (Object entry : entries) {
                        boolean entryEmpty = validateEntry(field, entry, path);
                        if (!entryEmpty) {
                            filledEntries.add(entry);
                        }
                    }
                    fieldEmpty = filledEntries.isEmpty();
                    if (fieldEmpty || filledEntries.size() < entries.size()) {
                        replaceFieldValue(object, field, fieldEmpty ? null : filledEntries);
                    }
                } else {
                    fieldEmpty = validateEntry(field, value, path);
                    if (fieldEmpty) {
                        replaceFieldValue(object, field, null);
                    }
                }
            }
            if (mandatory && Boolean.TRUE.equals(field.getForm().getMandatory())) {
                checkMandatoryField(object, field, path);
            }
            if (containsAndValidatesValue(object, field, path)) {
                fieldEmpty = false;
            }

            empty = empty && fieldEmpty;
            path.pop();
        }
        return empty;
    }

    /**
     * Validates one entry of a composite field, enforcing its mandatory subfields only if one of its subfields
     * holds a value.
     *
     * @return true if the entry holds no value
     * @throws ValidationException if the entry holds a value but is not an object
     */
    private boolean validateEntry(UiField composite, Object entry, Deque<String> path) {
        if (entry != null && !(entry instanceof Map<?, ?>) && isMeaningful(entry)) {
            throw new ValidationException(String.format(
                    "Field '%s' is invalid. Expected an object of its subfields, found '%s'",
                    prettyPrintPath(path), abbreviate(entry)));
        }
        ValidationContext ctx = context.get();
        if (ctx != null) {
            ctx.scopes.push(new EntryScope(composite, entry));
        }
        try {
            return validateFields(entry, composite.getSubFields(), holdsValue(composite, entry), path);
        } finally {
            if (ctx != null) {
                ctx.scopes.pop();
            }
        }
    }

    /**
     * The name under which a field appears in validation error paths. Fields such as the checkboxes of a composite
     * field have no label text (it is kept in their type properties), and a {@link Deque} rejects null elements.
     */
    private static String fieldDisplayName(UiField field) {
        String text = field.getLabel() != null ? field.getLabel().getText() : null;
        if (text != null && !text.isBlank()) {
            return text;
        }
        return field.getName() != null ? field.getName() : field.getId();
    }

    private Object getFieldValue(Object object, UiField field) throws NoSuchFieldException, IllegalAccessException {
        // Check if object is a LinkedHashMap
        if (object instanceof LinkedHashMap) {
            @SuppressWarnings("unchecked")
            LinkedHashMap<String, Object> data = (LinkedHashMap<String, Object>) object;

            // Check if key exists in map
            if (!data.containsKey(field.getName())) {
                throw new NoSuchFieldException("Field '" + field.getName() + "' not found in map");
            }

            return data.get(field.getName());
        } else if (object instanceof List) {
            for (Object item : (List<?>) object) {
                return getFieldValue(item, field);
            }
        }
        return object;
    }

    /**
     * Replaces the value found in {@link Object object}[{@link UiField field}.getName()], if the object is a map.
     *
     * @param object the object to modify
     * @param field  the field information
     * @param value  the new value
     */
    @SuppressWarnings("unchecked")
    private void replaceFieldValue(Object object, UiField field, Object value) {
        if (object instanceof LinkedHashMap<?, ?> map) {
            ((Map<String, Object>) map).put(field.getName(), value);
        }
    }

    //TODO: test me that I work as intended

    /**
     * Checks if a specific field exists in {@link Object obj}.
     * In case {@link Object obj} is a {@link List}, the method checks if every list entry contains a value for this field.
     *
     * @param obj   the object to check
     * @param field information about the field
     * @param path  the complete access path to find the field, saved as a {@link Deque}
     * @throws ValidationException containing a detailed message for the missing field
     */
    private void checkMandatoryField(Object obj, UiField field, Deque<String> path) throws ValidationException {
        if (!isMeaningful(obj)) {
            throw new ValidationException(String.format("Mandatory field '%s' is empty.", prettyPrintPath(path)));
        }
        if (obj instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> entry) {
                    Object value = entry.get(field.getName());
                    if (!isMeaningful(value)) {
                        throw new ValidationException(String.format("Mandatory field '%s' is missing.",
                                prettyPrintPath(path)));
                    }
                }
            }
        }
        if (obj instanceof Map<?, ?> map) {
            Object value = map.get(field.getName());
            if (!isMeaningful(value)) {
                throw new ValidationException(String.format("Mandatory field '%s' is empty.",
                        prettyPrintPath(path)));
            }
        }
    }

    /**
     * Whether a value of the field holds a value: for a composite, whether one of its subfields does, at any depth;
     * keys that are not subfields are ignored.
     */
    private boolean holdsValue(UiField field, Object value) {
        if (field.getSubFields() == null || field.getSubFields().isEmpty()) {
            return isMeaningful(value);
        }
        if (value instanceof List<?> entries) {
            return entries.stream().anyMatch(entry -> holdsValue(field, entry));
        }
        if (value instanceof Map<?, ?> map) {
            return field.getSubFields().stream()
                    .anyMatch(subField -> holdsValue(subField, map.get(subField.getName())));
        }
        return isMeaningful(value);
    }

    /**
     * The value as text, without control characters and cut to {@value #MAX_ECHOED_VALUE_LENGTH} characters, to
     * repeat it in an error message.
     */
    private static String abbreviate(Object value) {
        String text = sanitize(String.valueOf(value));
        return text.length() <= MAX_ECHOED_VALUE_LENGTH ? text : text.substring(0, MAX_ECHOED_VALUE_LENGTH) + "...";
    }

    private boolean isMeaningful(Object value) {
        if (value == null) return false;
        if (value instanceof String s) {
            return !s.isBlank();
        }
        if (value instanceof List<?> list) {
            return list.stream().anyMatch(this::isMeaningful);
        }
        if (value instanceof Map<?, ?> map) {
            return map.values().stream().anyMatch(this::isMeaningful);
        }
        return true;
    }

    /**
     * Creates a prettified representation of an object's access path.
     * Transforms a {@link Deque} of entries to a path. (e.g. Deque [object, to, path] becomes 'path -> to -> object')
     *
     * @param path a {@link Deque} containing entries of each relative location (in reverse order)
     * @return {@link String}
     */
    private String prettyPrintPath(Deque<String> path) {
        StringBuilder pathBuilder = new StringBuilder();
        // iterate using descending iterator because elements in the deck are added using the push() method.
        for (Iterator<String> iter = path.descendingIterator(); iter.hasNext(); ) {
            pathBuilder.append(iter.next());
            if (iter.hasNext()) {
                pathBuilder.append(" -> ");
            }
        }
        return pathBuilder.toString();
    }

    /**
     * Checks whether an {@link Object obj} contains anything other than null value/values.
     *
     * @param obj the object to validate
     * @return {@link Boolean}
     */
    private boolean containsAndValidatesValue(Object obj, UiField field, Deque<String> path) {
        if (obj instanceof Map<?, ?> map) {
            Object value = map.get(field.getName());
            if (value == null) {
                return false;
            }
            return validateValueRecursive(value, field, path);
        }
        if (obj instanceof List<?> list) {
            boolean foundAny = false;

            for (Object item : list) {
                boolean validated = validateValueRecursive(item, field, path);
                foundAny |= validated;
            }
            return foundAny;
        }
        return false;
    }

    private boolean validateValueRecursive(Object value, UiField field, Deque<String> path) {
        if (value instanceof Map<?, ?> || value instanceof List<?>) {
            return containsAndValidatesValue(value, field, path);
        }

        if (value != null && !value.toString().isBlank()) {
            checkValidation(value, field, path); // must throw or record error
            return true;
        }
        return false;
    }

    private void checkValidation(Object value, UiField field, Deque<String> path) throws ValidationException {
        TypeInfo typeInfo = field.getTypeInfo();
        switch (typeInfo.getType()) {
            case email -> validatePattern(value, getPatternOrDefault(typeInfo, EMAIL_PATTERN), path);
            case phone -> validatePattern(value, getPatternOrDefault(typeInfo, PHONE_PATTERN), path);
            case url -> {
                validatePattern(value, URL_PATTERN, path);
                if (((UrlProperties) typeInfo.getProperties()).isStrictValidation()) {
                    String url = value.toString().trim();
                    ValidationContext ctx = context.get();
                    if (ctx == null) {
                        validateUrl(field, url);
                    } else {
                        queueUrlCheck(ctx, field, url);
                    }
                }
            }
            // TODO: Vocabulary is scheduled to change
            case vocabulary -> validateVocabulary(value, field, path);
            case string, largeText -> validateText(value, typeInfo, path);
            case number -> validateNumber(value, typeInfo, path);
            case date -> validateDate(value, typeInfo, path);
            // Comment: When the field is not mandatory, it'll never reach here and the possible null default value will be sent normally, which is wrong
            case bool, checkbox -> validateBoolean(value, path);
            case radio, select, scale -> validateSelection(value, typeInfo, path);
        }
    }

    private Pattern getPatternOrDefault(TypeInfo typeInfo, Pattern defaultPattern) {
        if (typeInfo.getProperties() instanceof PatternProperties patternProps && patternProps.getPattern() != null) {
            try {
                return Pattern.compile(patternProps.getPattern());
            } catch (PatternSyntaxException e) {
                logger.warn("Invalid expression: \"{}\", default value was used", patternProps.getPattern());
                return defaultPattern;
            }
        }
        return defaultPattern;
    }

    private void validateText(Object value, TypeInfo typeInfo, Deque<String> path) throws ValidationException {
        if (typeInfo.getProperties() instanceof TextProperties textProps && value instanceof String str) {
            Integer minLength = textProps.getMinLength();
            Integer maxLength = textProps.getMaxLength();

            if (minLength == null && maxLength == null) {
                return;
            }

            int length = str.length();

            if (minLength != null && maxLength != null) {
                if (length < minLength || length > maxLength) {
                    throw new ValidationException(
                            String.format("Field '%s' is invalid. Text length %d is outside valid range [%d, %d]", prettyPrintPath(path), length, minLength, maxLength)
                    );
                }
            } else {
                if (minLength != null && length < minLength) {
                    throw new ValidationException(
                            String.format("Field '%s' is invalid. Text length %d is less than minimum %d", prettyPrintPath(path), length, minLength)
                    );
                }
                if (maxLength != null && length > maxLength) {
                    throw new ValidationException(
                            String.format("Field '%s' is invalid. Text length %d exceeds maximum %d", prettyPrintPath(path), length, maxLength)
                    );
                }
            }
        }
    }

    private void validateNumber(Object value, TypeInfo typeInfo, Deque<String> path) throws ValidationException {
        if (typeInfo.getProperties() instanceof NumberProperties numProps) {
            Number num = null;

            if (value instanceof Number) {
                num = (Number) value;
            } else if (value instanceof String str) {
                try {
                    num = Double.parseDouble(str);
                } catch (NumberFormatException e) {
                    throw new ValidationException(
                            String.format("Field '%s' is invalid. Value '%s' is not a valid number", prettyPrintPath(path), str)
                    );
                }
            } else {
                return;
            }

            Number min = numProps.getMin();
            Number max = numProps.getMax();
            Integer decimals = numProps.getDecimals();
            String pattern = numProps.getPattern();

            if (min != null || max != null) {
                double numValue = num.doubleValue();

                if (min != null && max != null) {
                    if (numValue < min.doubleValue() || numValue > max.doubleValue()) {
                        throw new ValidationException(
                                String.format("Field '%s' is invalid. Value %s is outside valid range [%s, %s]", prettyPrintPath(path), numValue, min, max)
                        );
                    }
                } else {
                    if (min != null && numValue < min.doubleValue()) {
                        throw new ValidationException(
                                String.format("Field '%s' is invalid. Value %s is less than minimum %s", prettyPrintPath(path), numValue, min)
                        );
                    }

                    if (max != null && numValue > max.doubleValue()) {
                        throw new ValidationException(
                                String.format("Field '%s' is invalid. Value %s exceeds maximum %s", prettyPrintPath(path), numValue, max)
                        );
                    }
                }
            }

            if (decimals != null) {
                BigDecimal bd = new BigDecimal(num.toString());
                int scale = Math.max(0, bd.stripTrailingZeros().scale());

                if (scale > decimals) {
                    throw new ValidationException(
                            String.format("Field '%s' is invalid. Number has %d decimal places, maximum allowed is %d", prettyPrintPath(path), scale, decimals)
                    );
                }
            }

            if (pattern != null) {
                String numStr = getNumericString(num);
                if (!Pattern.compile(pattern).matcher(numStr).matches()) {
                    throw new ValidationException(
                            String.format("Field '%s' is invalid. Number '%s' does not match pattern '%s'", prettyPrintPath(path), numStr, pattern)
                    );
                }
            }
        }
    }

    private String getNumericString(Number num) {
        if (num instanceof Double || num instanceof Float) {
            BigDecimal bd = new BigDecimal(num.toString());
            return bd.stripTrailingZeros().toPlainString();
        }
        return num.toString();
    }

    private void validateDate(Object value, TypeInfo typeInfo, Deque<String> path) {
        if (!(typeInfo.getProperties() instanceof DateProperties dateProps)) {
            return;
        }

        if (dateProps.isFormatToString()) {
            if (!(value instanceof String dateStr)) {
                throw new ValidationException(
                        String.format("Field '%s' is invalid. Expected String but got %s", prettyPrintPath(path), value.getClass().getSimpleName())
                );
            }

            if (isInvalidDate(dateStr)) {
                throw new ValidationException(
                        String.format("Field '%s' is invalid. String '%s' cannot be parsed as a valid date", prettyPrintPath(path), dateStr)
                );
            }

        } else {
            switch (value) {
                case Long l -> { /* Any long is a valid epoch millisecond */ }
                case Date d -> { /* Already a valid Date */ }
                case String str -> {
                    if (isInvalidDateTime(str)) {
                        throw new ValidationException(
                                String.format("Field '%s' is invalid. String '%s' cannot be parsed as a valid date", prettyPrintPath(path), str)
                        );
                    }
                }
                default -> throw new ValidationException(
                        String.format("Field '%s' is invalid. Expected Date, Long, or String but got %s", prettyPrintPath(path), value.getClass().getSimpleName())
                );
            }
        }
    }

    private boolean isInvalidDate(String dateStr) {
        for (String format : DATE_FORMATS) {
            try {
                DateTimeFormatter.ofPattern(format).parse(dateStr);
                return false;
            } catch (DateTimeParseException ignored) {
            }
        }
        return true;
    }

    private boolean isInvalidDateTime(String dateStr) {
        try {
            OffsetDateTime.parse(dateStr);
            return false;
        } catch (DateTimeParseException ignored) {
        }
        try {
            LocalDateTime.parse(dateStr);
            return false;
        } catch (DateTimeParseException ignored) {
        }
        try {
            LocalDate.parse(dateStr);
            return false;
        } catch (DateTimeParseException ignored) {
        }
        for (String format : DATE_FORMATS) {
            try {
                DateTimeFormatter.ofPattern(format).parse(dateStr);
                return false;
            } catch (DateTimeParseException ignored) {
            }
        }
        return true;
    }

    private void validateBoolean(Object value, Deque<String> path) throws ValidationException {
        if (!(value instanceof Boolean)) {
            throw new ValidationException(
                    String.format("Field '%s' is invalid. Value should be true or false", prettyPrintPath(path))
            );
        }
    }

    private void validateSelection(Object value, TypeInfo typeInfo, Deque<String> path) throws ValidationException {
        List<IdLabel> valuesList = typeInfo.getValues();

        if (valuesList == null || valuesList.isEmpty()) {
            throw new ValidationException(
                    String.format("Field '%s' has invalid configuration: no selection values defined", prettyPrintPath(path))
            );
        }

        List<String> validIds = new ArrayList<>();
        for (IdLabel item : valuesList) {
            String id = item.id();
            if (id != null) {
                validIds.add(id);
            }
        }

        String valueStr = value.toString();
        if (!validIds.contains(valueStr)) {
            throw new ValidationException(
                    String.format("Field '%s' is invalid. Value '%s' is not in allowed values: %s", prettyPrintPath(path), valueStr, validIds)
            );
        }
    }

    private void validatePattern(Object value, Pattern pattern, Deque<String> path) {
        String stringValue = value.toString().trim();
        if (!stringValue.isEmpty() && !pattern.matcher(stringValue).matches()) {
            throw new ValidationException(
                    String.format("Field '%s' is invalid.", prettyPrintPath(path))
            );
        }
    }


    /**
     * Checks that the URL may be fetched and answers with a success status, following allowed redirects. A URL
     * whose host is unavailable is handled according to {@code catalogue-lib.model.validation.url.on-unavailable};
     * a URL pointing to an address the guard refuses is always rejected.
     *
     * @throws ValidationException if the URL fails the check
     */
    public void validateUrl(UiField field, String url) {
        runUrlChecks(List.of(new PendingUrlCheck(field, url, parseUrl(url))));
    }

    private void queueUrlCheck(ValidationContext ctx, UiField field, String url) {
        if (!ctx.pendingUrlChecks.containsKey(url)) {
            ctx.pendingUrlChecks.put(url, new PendingUrlCheck(field, url, parseUrl(url)));
        }
    }

    private static URI parseUrl(String url) {
        try {
            return new URI(url);
        } catch (URISyntaxException e) {
            throw new ValidationException("Failed to parse URI: " + url);
        }
    }

    /**
     * Checks the URLs concurrently, within the configured concurrency and total time limit, then rejects the
     * submission if any of them failed. URLs not checked when the time limit expires always fail, so the limit
     * can't be used to have URLs accepted without a check.
     */
    private void runUrlChecks(Collection<PendingUrlCheck> checks) {
        if (checks.isEmpty()) {
            return;
        }
        CatalogueLibProperties.UrlCheckProperties config = properties.getModel().getValidation().getUrl();
        Map<String, UrlCheckResult> results = new ConcurrentHashMap<>();
        long start = System.nanoTime();
        Flux.fromIterable(checks)
                .flatMap(check -> checkUrl(check).doOnNext(result -> results.put(check.url(), result)),
                        config.getConcurrency())
                .then()
                .timeout(config.getTotalTimeout(), Mono.empty())
                .block();
        logger.debug("Checked {} URL(s) in {} ms", checks.size(), (System.nanoTime() - start) / 1_000_000);

        List<UrlCheckResult> ordered = new ArrayList<>();
        for (PendingUrlCheck check : checks) {
            ordered.add(results.getOrDefault(check.url(),
                    new UrlCheckResult(check, UrlCheckOutcome.NOT_CHECKED, null, null)));
        }
        evaluate(ordered);
    }

    /**
     * Checks the URL's scheme and host form against the address guard, then requests it with HEAD, falling back to
     * GET for servers that reject HEAD. The HTTP client resolves the host, and the guard checks the resolved
     * addresses when connecting. The returned result never signals an error.
     */
    private Mono<UrlCheckResult> checkUrl(PendingUrlCheck check) {
        long start = System.nanoTime();
        return Mono.fromRunnable(() -> urlGuard.checkWithoutResolving(check.uri()))
                .then(Mono.defer(() -> requestStatus(check.uri())))
                .map(status -> classify(check, status))
                .onErrorResume(e -> Mono.just(classify(check, e)))
                .doOnNext(result -> logger.debug("URL check '{}' -> {} in {} ms", sanitize(check.url()),
                        result.outcome(), (System.nanoTime() - start) / 1_000_000));
    }

    /**
     * Requests the URL with HEAD and, when HEAD gets an answer other than success, a redirect or throttling, with GET
     * for the first byte: some servers refuse HEAD or answer it differently.
     */
    private Mono<HttpStatusCode> requestStatus(URI uri) {
        return statusRequest.apply(HttpMethod.HEAD, uri)
                .flatMap(status -> isConclusiveHeadStatus(status)
                        ? Mono.just(status)
                        : statusRequest.apply(HttpMethod.GET, uri)
                                // an empty resource can't satisfy the range but does exist
                                .map(s -> s == HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE.value() ? HttpStatus.OK.value() : s))
                .map(HttpStatusCode::valueOf);
    }

    private static boolean isConclusiveHeadStatus(int status) {
        return (status >= 200 && status < 400) || status == HttpStatus.TOO_MANY_REQUESTS.value();
    }

    /**
     * Sends the request and returns the status of the final response, then closes the connection without reading
     * the body.
     */
    private Mono<Integer> requestStatusLine(HttpMethod method, URI uri) {
        HttpClient client = method == HttpMethod.GET
                // only the status is needed, so ask for as little of the body as possible
                ? urlCheckClient.headers(headers -> headers.set(HttpHeaders.RANGE, "bytes=0-0"))
                : urlCheckClient;
        return client.request(io.netty.handler.codec.http.HttpMethod.valueOf(method.name()))
                .uri(uri)
                .responseConnection((response, connection) -> Mono.just(response.status().code())
                        .doFinally(signal -> connection.dispose()))
                .next();
    }

    private static UrlCheckResult classify(PendingUrlCheck check, HttpStatusCode status) {
        if (status.is2xxSuccessful()) {
            return new UrlCheckResult(check, UrlCheckOutcome.OK, status.value(), null);
        }
        if (isUnavailableStatus(status)) {
            return new UrlCheckResult(check, UrlCheckOutcome.UNAVAILABLE, status.value(),
                    "responded with " + status.value());
        }
        return new UrlCheckResult(check, UrlCheckOutcome.INVALID_STATUS, status.value(), null);
    }

    /**
     * Classifies a failed request. A refusal by the address guard is checked first, so no other cause found in
     * the chain can turn it into a lenient outcome.
     */
    private static UrlCheckResult classify(PendingUrlCheck check, Throwable error) {
        BlockedUrlException blocked = findCause(error, BlockedUrlException.class);
        if (blocked != null) {
            return new UrlCheckResult(check, UrlCheckOutcome.BLOCKED, null, blocked.getMessage());
        }
        if (isUnknownHost(error)) {
            return new UrlCheckResult(check, UrlCheckOutcome.UNKNOWN_HOST, null, null);
        }
        if (isUnavailable(error)) {
            return new UrlCheckResult(check, UrlCheckOutcome.UNAVAILABLE, null, error.getMessage());
        }
        logger.debug("URL check '{}' failed", sanitize(check.url()), error);
        return new UrlCheckResult(check, UrlCheckOutcome.ERROR, null, null);
    }

    /**
     * Whether the request failed because its host does not exist. A DNS lookup that timed out says nothing
     * about the host, so it doesn't count.
     */
    static boolean isUnknownHost(Throwable error) {
        return findCause(error, UnknownHostException.class) != null
                && findCause(error, DnsNameResolverTimeoutException.class) == null;
    }

    /**
     * Failures that say the remote end could not be reached or did not answer in time, not that the requested URL
     * or value is wrong. {@link SocketException} covers refused connections, connect timeouts, unreachable hosts
     * and, with the NIO transport, reset connections.
     */
    private static final List<Class<? extends Throwable>> UNAVAILABLE_CAUSES = List.of(
            SocketException.class,
            io.netty.handler.timeout.TimeoutException.class,
            TimeoutException.class,
            PrematureCloseException.class,
            DnsNameResolverTimeoutException.class);

    /**
     * Whether the request failed because the remote end was unavailable: a timeout (including a TLS handshake
     * that timed out), a refused, reset or prematurely closed connection, or a DNS lookup that timed out. A
     * refusal by the address guard, an unknown host, a failed TLS handshake and any other failure are not
     * unavailability.
     */
    static boolean isUnavailable(Throwable error) {
        if (findCause(error, BlockedUrlException.class) != null || isUnknownHost(error)) {
            return false;
        }
        // a handshake timeout is an SSLException too, so it is checked first
        if (findCause(error, SslHandshakeTimeoutException.class) != null) {
            return true;
        }
        if (findCause(error, SSLException.class) != null) {
            return false;
        }
        return UNAVAILABLE_CAUSES.stream().anyMatch(type -> findCause(error, type) != null) || isConnectionReset(error);
    }

    /**
     * Whether the cause chain holds a reset or broken connection. The native epoll transport reports these as a
     * plain {@link IOException} that only its message identifies.
     */
    private static boolean isConnectionReset(Throwable error) {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable cause = error; cause != null && seen.add(cause); cause = cause.getCause()) {
            if (cause instanceof IOException && cause.getMessage() != null
                    && (cause.getMessage().contains("Connection reset by peer") || cause.getMessage().contains("Broken pipe"))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Server errors, request timeouts and throttling describe the state of the remote service, not whether the
     * requested URL or value is wrong.
     */
    private static boolean isUnavailableStatus(HttpStatusCode status) {
        return status.is5xxServerError()
                || status.isSameCodeAs(HttpStatus.REQUEST_TIMEOUT)
                || status.isSameCodeAs(HttpStatus.TOO_MANY_REQUESTS);
    }

    /**
     * Throws a {@link ValidationException} listing every failed check, in the given order. Unavailable URLs fail
     * only when {@code url.on-unavailable} is {@code reject}; otherwise they are logged and accepted.
     */
    private void evaluate(List<UrlCheckResult> results) {
        boolean acceptUnavailable = properties.getModel().getValidation().getUrl().getOnUnavailable()
                == CatalogueLibProperties.OnUnavailable.ACCEPT;
        List<UrlCheckResult> failed = new ArrayList<>();
        for (UrlCheckResult result : results) {
            if (result.outcome() == UrlCheckOutcome.OK) {
                continue;
            }
            if (result.outcome() == UrlCheckOutcome.UNAVAILABLE && acceptUnavailable) {
                logger.warn("URL '{}' is unavailable ({}); accepting it without a check",
                        sanitize(result.check().url()), sanitize(result.detail()));
                continue;
            }
            failed.add(result);
        }
        if (failed.size() == 1) {
            throw invalidUrl(failed.getFirst());
        }
        if (!failed.isEmpty()) {
            StringJoiner message = new StringJoiner("; ", failed.size() + " URLs failed validation: ", "");
            failed.forEach(result -> message.add(message(result)));
            throw new ValidationException(message.toString(), failed.stream().map(ModelResponseValidator::invalidUrlOf).toList());
        }
    }

    private static ValidationException invalidUrl(UrlCheckResult result) {
        return new ValidationException(message(result), List.of(invalidUrlOf(result)));
    }

    private static String message(UrlCheckResult result) {
        String field = fieldName(result.check().field());
        String url = result.check().url();
        return switch (result.outcome()) {
            case BLOCKED -> String.format("Field [%s]: the URL you provided '%s' is not allowed. %s",
                    field, url, result.detail());
            case INVALID_STATUS -> String.format("Field [%s]: the URL you provided '%s' responded with error code: %d",
                    field, url, result.status());
            case UNKNOWN_HOST -> String.format("Field [%s]: the host of the URL you provided '%s' does not exist",
                    field, url);
            case UNAVAILABLE -> String.format("Field [%s]: the URL you provided '%s' could not be reached",
                    field, url);
            case NOT_CHECKED -> String.format("Field [%s]: the URL you provided '%s' could not be checked in time",
                    field, url);
            case ERROR, OK -> String.format("Field [%s]: failed to validate URL '%s'", field, url);
        };
    }

    private static ValidationException.InvalidUrl invalidUrlOf(UrlCheckResult result) {
        ValidationException.Reason reason = switch (result.outcome()) {
            case BLOCKED -> ValidationException.Reason.NOT_ALLOWED;
            case INVALID_STATUS -> ValidationException.Reason.STATUS;
            case UNKNOWN_HOST -> ValidationException.Reason.UNKNOWN_HOST;
            case UNAVAILABLE -> ValidationException.Reason.UNAVAILABLE;
            case NOT_CHECKED -> ValidationException.Reason.TIMEOUT;
            case ERROR, OK -> ValidationException.Reason.ERROR;
        };
        Integer status = result.outcome() == UrlCheckOutcome.INVALID_STATUS
                || result.outcome() == UrlCheckOutcome.UNAVAILABLE ? result.status() : null;
        return new ValidationException.InvalidUrl(fieldName(result.check().field()), result.check().url(), reason, status);
    }

    private static String fieldName(UiField field) {
        return field != null ? field.getName() : "unknown";
    }

    /**
     * Returns the first throwable of the given type in the cause chain, stopping at a cycle.
     */
    private static <E extends Throwable> E findCause(Throwable error, Class<E> type) {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable cause = error; cause != null && seen.add(cause); cause = cause.getCause()) {
            if (type.isInstance(cause)) {
                return type.cast(cause);
            }
        }
        return null;
    }

    /**
     * Replaces control characters, so a submitted value can't forge log lines.
     */
    private static String sanitize(String value) {
        return value == null ? null : value.replaceAll("\\p{Cntrl}", "_");
    }

    private void validateVocabulary(Object value, UiField field, Deque<String> path) {
        String stringValue = value.toString().trim();
        if (isValidUrl(stringValue)) {
            return;
        }

        if (!stringValue.isEmpty()) {
            if (!(field.getTypeInfo().getProperties() instanceof VocabularyProperties vocabProps)) {
                return;
            }

            URI uriToCall = vocabularyLookupUri(vocabProps, stringValue, urlParameterValues(vocabProps, path), path);
            // only vocabularies with an absolute URL may be skipped while unavailable; lookups resolved against
            // the base url always fail when they can't be completed
            boolean acceptUnavailable = vocabProps.getUrl() != null && vocabProps.getUrl().isAbsolute()
                    && properties.getModel().getValidation().getVocabulary().getOnUnavailable()
                    == CatalogueLibProperties.OnUnavailable.ACCEPT;
            HttpStatusCode statusCode;
            try {
                statusCode = vocabularyClient.get()
                        .uri(uriToCall)
                        .exchangeToMono(response -> Mono.just(response.statusCode()))
                        .block();
            } catch (WebClientRequestException e) {
                if (acceptUnavailable && isUnavailable(e)) {
                    logger.warn("Vocabulary '{}' is unreachable ({}); accepting value '{}' without a check",
                            vocabProps.getUrl(), e.getMessage(), sanitize(stringValue));
                    return;
                }
                throw new ValidationException(
                        String.format("Field '%s' is invalid. Vocabulary service is unreachable for value '%s'", prettyPrintPath(path), stringValue)
                );
            }

            if (statusCode == null) {
                throw new ValidationException(
                        String.format("Field '%s' is invalid. Vocabulary validation received no response for value '%s'", prettyPrintPath(path), stringValue)
                );
            }
            if (statusCode.isSameCodeAs(HttpStatus.OK)) {
                return;
            }
            if (statusCode.isSameCodeAs(HttpStatus.NOT_FOUND)) {
                throw new ValidationException(
                        String.format("Field '%s' is invalid. Vocabulary value '%s' was not found (404)", prettyPrintPath(path), stringValue)
                );
            }
            if (acceptUnavailable && isUnavailableStatus(statusCode)) {
                logger.warn("Vocabulary '{}' responded with {}; accepting value '{}' without a check",
                        vocabProps.getUrl(), statusCode.value(), sanitize(stringValue));
                return;
            }
            throw new ValidationException(
                    String.format("Field '%s' is invalid. Vocabulary validation failed for value '%s' with status %d", prettyPrintPath(path), stringValue, statusCode.value())
            );
        }
    }

    /**
     * The value of a vocabulary url parameter, null when its field is empty, and the label of that field.
     */
    record UrlParameterValue(String value, String source) {
    }

    /**
     * Resolves the value of every url parameter of a vocabulary whose placeholder appears in its url, from the
     * field the parameter names ({@code valueFromField}, a field id or name anywhere in the model). An empty field
     * gives no value: whether it must be filled is decided by its own mandatory flag.
     *
     * @return the values keyed by placeholder
     * @throws ValidationException if a parameter names no single field of the model, or its field has more than
     *                             one value or a value that is not plain
     */
    private Map<String, UrlParameterValue> urlParameterValues(VocabularyProperties vocabulary, Deque<String> path) {
        Map<String, UrlParameter> parameters = new LinkedHashMap<>();
        if (vocabulary.getUrlParams() != null) {
            for (UrlParameter parameter : vocabulary.getUrlParams()) {
                if (parameter.getPlaceholder() != null && !parameter.getPlaceholder().isEmpty()
                        && parameter.getValueFromField() != null) {
                    parameters.putIfAbsent(parameter.getPlaceholder(), parameter);
                }
            }
        }
        Map<String, UrlParameterValue> values = new LinkedHashMap<>();
        if (parameters.isEmpty()) {
            return values;
        }
        ValidationContext ctx = context.get();
        Matcher placeholders = placeholderPattern(parameters.keySet()).matcher(vocabulary.getUrl().toString());
        while (placeholders.find()) {
            UrlParameter parameter = parameters.get(placeholders.group());
            String source = parameter.getValueFromField();
            if (values.containsKey(parameter.getPlaceholder())) {
                continue;
            }
            FieldLocation location = locateField(ctx, source);
            if (location == null) {
                throw new ValidationException(String.format(
                        "Field '%s' is invalid. Its vocabulary depends on '%s', which is not a single field of the model",
                        prettyPrintPath(path), source));
            }
            String label = fieldDisplayName(location.field());
            List<Object> found = fieldValues(ctx, location);
            if (found.size() > 1) {
                throw new ValidationException(String.format(
                        "Field '%s' is invalid. It depends on '%s', which has more than one value", prettyPrintPath(path), label));
            }
            if (!found.isEmpty() && (found.getFirst() instanceof Map<?, ?> || found.getFirst() instanceof List<?>)) {
                throw new ValidationException(String.format(
                        "Field '%s' is invalid. It depends on '%s', which is not a plain value",
                        prettyPrintPath(path), label));
            }
            String value = found.isEmpty() ? null : found.getFirst().toString().trim();
            values.put(parameter.getPlaceholder(), new UrlParameterValue(value, label));
        }
        return values;
    }

    /**
     * Matches any of the placeholders, the longest first, so a placeholder that begins another one never matches
     * inside it.
     */
    private static Pattern placeholderPattern(Collection<String> placeholders) {
        return Pattern.compile(placeholders.stream()
                .sorted(Comparator.comparingInt(String::length).reversed())
                .map(Pattern::quote)
                .collect(Collectors.joining("|")));
    }

    /**
     * Finds a field of the model by id, or else by name. Of several fields sharing the id or name, the closest one
     * is chosen: walking outwards from the innermost composite entry being validated, the first entry that
     * encloses any of them decides, and the least nested of those it encloses is chosen; when no entry being
     * validated encloses any of them, the least nested of all is chosen.
     *
     * @return the field's location, or null if none matches or the closest is not unique
     */
    private static FieldLocation locateField(ValidationContext ctx, String reference) {
        List<FieldLocation> candidates = ctx.fieldsById.getOrDefault(reference, List.of());
        if (candidates.isEmpty()) {
            candidates = ctx.fieldsByName.getOrDefault(reference, List.of());
        }
        if (candidates.size() == 1) {
            return candidates.getFirst();
        }
        for (EntryScope scope : ctx.scopes) {
            List<FieldLocation> inScope = candidates.stream()
                    .filter(location -> containsSame(location.composites(), scope.composite()))
                    .toList();
            if (!inScope.isEmpty()) {
                return leastNested(inScope);
            }
        }
        return leastNested(candidates);
    }

    /**
     * @return the location with the fewest enclosing composites, or null if several share that depth
     */
    private static FieldLocation leastNested(List<FieldLocation> locations) {
        int depth = locations.stream().mapToInt(location -> location.composites().size()).min().orElse(0);
        List<FieldLocation> shallowest = locations.stream()
                .filter(location -> location.composites().size() == depth)
                .toList();
        return shallowest.size() == 1 ? shallowest.getFirst() : null;
    }

    /**
     * Reads the values of a field relative to the field being validated. The walk starts at the innermost
     * composite entry that also encloses the target, so a field of the same entry resolves to that entry's value;
     * otherwise it starts at the resource root, stepping into section objects where the resource has them.
     *
     * @return the distinct values found that are not blank
     */
    private List<Object> fieldValues(ValidationContext ctx, FieldLocation target) {
        List<UiField> composites = target.composites();
        List<Object> current = null;
        int next = 0;
        for (EntryScope scope : ctx.scopes) {
            int index = indexOfSame(composites, scope.composite());
            if (index >= 0) {
                current = Collections.singletonList(scope.entry());
                next = index + 1;
                break;
            }
        }
        if (current == null) {
            Object object = ctx.root;
            List<Section> sections = target.sections();
            // a field's own section is not an object of the resource; only the sections enclosing it may be
            for (int i = 0; i < sections.size() - 1; i++) {
                if (object instanceof Map<?, ?> map && map.get(sections.get(i).getName()) != null) {
                    object = map.get(sections.get(i).getName());
                }
            }
            current = Collections.singletonList(object);
        }
        for (UiField composite : composites.subList(next, composites.size())) {
            current = valuesOf(current, composite);
        }
        return valuesOf(current, target.field()).stream().filter(this::isMeaningful).distinct().toList();
    }

    /**
     * The values of a field in each of the given objects, with list values flattened.
     */
    private static List<Object> valuesOf(List<Object> objects, UiField field) {
        List<Object> values = new ArrayList<>();
        for (Object object : objects) {
            if (object instanceof Map<?, ?> map) {
                Object value = map.get(field.getName());
                if (value instanceof List<?> list) {
                    values.addAll(list);
                } else if (value != null) {
                    values.add(value);
                }
            }
        }
        return values;
    }

    private static int indexOfSame(List<UiField> fields, UiField field) {
        for (int i = 0; i < fields.size(); i++) {
            if (fields.get(i) == field) {
                return i;
            }
        }
        return -1;
    }

    private static boolean containsSame(List<UiField> fields, UiField field) {
        return indexOfSame(fields, field) >= 0;
    }

    /**
     * Builds the URL that resolves {@code value} in the field's vocabulary: the vocabulary URL (resolved against
     * {@code catalogue-lib.model.validation.base-url} when relative) with {@code value} appended to its path, before
     * any query string. The value is split on {@code '/'} and each part is percent-encoded as a path segment, so
     * PIDs keep their {@code prefix/suffix} shape while characters such as {@code ?}, {@code #} and {@code %} stay
     * inside the path. Each url parameter placeholder in {@code parameters} is replaced by its value, fully encoded,
     * in a single pass. A query parameter whose whole value is a placeholder without a value is left out, so the
     * lookup is made without it. A {@code #fragment} is never part of the query. Placeholders may not appear in the
     * scheme or host of the vocabulary URL, so a submitted value never decides where the lookup is sent.
     *
     * @throws ValidationException if the value contains a {@code .} or {@code ..} segment, a placeholder appears in
     *                             the scheme or host, or a placeholder without a value is not the whole value of a
     *                             query parameter
     */
    URI vocabularyLookupUri(VocabularyProperties vocabulary, String value, Map<String, UrlParameterValue> parameters,
                            Deque<String> path) {
        String vocabularyUrl = vocabulary.getUrl().toString();
        if (!parameters.isEmpty()) {
            Matcher placeholder = placeholderPattern(parameters.keySet()).matcher(vocabularyUrl);
            if (placeholder.find() && placeholder.start() < authorityEnd(vocabularyUrl)) {
                throw new ValidationException(String.format(
                        "Field '%s' is invalid. Its vocabulary url takes the parameter '%s' into its scheme or host",
                        prettyPrintPath(path), placeholder.group()));
            }
            vocabularyUrl = substituteParameters(vocabularyUrl, parameters, path);
        }
        if (!URI.create(vocabularyUrl).isAbsolute()) {
            String baseUrl = properties.getModel().getValidation().getBaseUrl();
            if (!baseUrl.endsWith("/") && !vocabularyUrl.startsWith("/")) {
                vocabularyUrl = "/" + vocabularyUrl;
            }
            vocabularyUrl = baseUrl + vocabularyUrl;
        }

        UriComponentsBuilder builder = UriComponentsBuilder.fromUri(URI.create(vocabularyUrl));
        for (String segment : value.split("/")) {
            if (segment.equals(".") || segment.equals("..")) {
                throw new ValidationException(String.format(
                        "Field '%s' is invalid. Vocabulary value '%s' may not contain '.' or '..' segments",
                        prettyPrintPath(path), value));
            }
            builder.pathSegment(UriUtils.encodePathSegment(segment, StandardCharsets.UTF_8));
        }
        return builder.build(true).toUri();
    }

    /**
     * @return the index where the scheme and authority of the url end: 0 for a relative url, the whole url for one
     * with a scheme but no authority
     */
    private static int authorityEnd(String url) {
        Matcher scheme = URL_SCHEME.matcher(url);
        int end = scheme.lookingAt() ? scheme.end() : 0;
        if (!url.startsWith("//", end)) {
            return end == 0 ? 0 : url.length();
        }
        end += 2;
        while (end < url.length() && "/?#".indexOf(url.charAt(end)) < 0) {
            end++;
        }
        return end;
    }

    /**
     * Replaces the placeholders of the url with their values. Query parameters whose whole value is a placeholder
     * without a value are left out; the fragment, if any, is handled apart from the query.
     */
    private String substituteParameters(String url, Map<String, UrlParameterValue> parameters, Deque<String> path) {
        Pattern placeholders = placeholderPattern(parameters.keySet());
        int fragmentStart = url.indexOf('#');
        if (fragmentStart >= 0) {
            return substituteParameters(url.substring(0, fragmentStart), parameters, path)
                    + substitute(url.substring(fragmentStart), placeholders, parameters, path);
        }
        int queryStart = url.indexOf('?');
        if (queryStart < 0) {
            return substitute(url, placeholders, parameters, path);
        }
        List<String> query = new ArrayList<>();
        for (String pair : url.substring(queryStart + 1).split("&")) {
            UrlParameterValue parameter = parameters.get(pair.substring(pair.indexOf('=') + 1));
            if (pair.contains("=") && parameter != null && parameter.value() == null) {
                continue;
            }
            query.add(substitute(pair, placeholders, parameters, path));
        }
        String substituted = substitute(url.substring(0, queryStart), placeholders, parameters, path);
        return query.isEmpty() ? substituted : substituted + "?" + String.join("&", query);
    }

    /**
     * Replaces every placeholder in the text with its encoded value.
     *
     * @throws ValidationException if a placeholder has no value
     */
    private String substitute(String text, Pattern placeholders, Map<String, UrlParameterValue> parameters,
                              Deque<String> path) {
        Matcher matcher = placeholders.matcher(text);
        StringBuilder substituted = new StringBuilder();
        while (matcher.find()) {
            UrlParameterValue parameter = parameters.get(matcher.group());
            if (parameter.value() == null) {
                throw new ValidationException(String.format(
                        "Field '%s' is invalid. It cannot be looked up without a value for '%s'",
                        prettyPrintPath(path), parameter.source()));
            }
            matcher.appendReplacement(substituted,
                    Matcher.quoteReplacement(UriUtils.encode(parameter.value(), StandardCharsets.UTF_8)));
        }
        matcher.appendTail(substituted);
        return substituted.toString();
    }

    public static boolean isValidUrl(String value) {
        try {
            URI uri = new URI(value);
            return uri.getScheme() != null && uri.getHost() != null;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Converts the given resource object into a structure suitable for validation
     * against the model defined by the provided sections.
     *
     * @param obj      the resource object to validate
     * @param sections the list of {@link Section}s defining the allowed model structure
     * @param <T>      the type of the resource object
     * @return a {@link LinkedHashMap} representation of the resource for validation
     * @throws ValidationException if extra fields are found in the resource object
     */
    private <T> LinkedHashMap resourceToModelValidation(T obj, List<Section> sections) {
        Map<String, Object> modelFields = new HashMap<>();
        for (Section section : sections) {
            for (Section subSection : section.getSubSections() == null ? List.<Section>of() : section.getSubSections()) {
                modelFields.putAll(buildModelFieldTree(subSection.getFields()));
            }
        }

        String resourceTypeName = sections.getFirst().getName(); //FIXME: works correctly only for forms with 1 section
        if (obj instanceof LinkedHashMap<?, ?> mapObj) {
            boolean found = false;
            for (Object key : mapObj.keySet()) {
                if (key.equals(resourceTypeName)) {
                    found = true;
                    Object innerFields = mapObj.get(key);
                    Map<String, Object> resourceTree = buildResourceFieldTree(innerFields);
                    validateTrees(modelFields, resourceTree, resourceTypeName + ".");
                }
            }
            if (!found) {
                logger.warn("Could not find model to validate resource : [resourceType={}]", resourceTypeName);
            }
        }
        return null;
    }

    /**
     * Recursively builds a tree representation of the model fields.
     *
     * @param fields the list of {@link UiField}s to convert into a tree structure
     * @return a {@link Map} representing the hierarchical structure of the model fields
     */
    private Map<String, Object> buildModelFieldTree(List<UiField> fields) {
        Map<String, Object> result = new HashMap<>();
        for (UiField field : fields) {
            if (field.getSubFields() == null || field.getSubFields().isEmpty()) {
                result.put(field.getName(), null);
            } else {
                result.put(field.getName(), buildModelFieldTree(field.getSubFields()));
            }
        }
        return result;
    }

    /**
     * Recursively builds a tree representation of the resource fields.
     *
     * @param resource the resource object to convert
     * @return a {@link Map} representing the hierarchical structure of the resource fields
     */
    private Map<String, Object> buildResourceFieldTree(Object resource) {
        Map<String, Object> result = new HashMap<>();

        if (resource instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String key = String.valueOf(entry.getKey());
                Object value = entry.getValue();

                if (value instanceof Map<?, ?>) {
                    result.put(key, buildResourceFieldTree(value));
                } else if (value instanceof List<?> list) {
                    result.put(key, extractListTree(list));
                } else if (value == null) {
                    continue;
                } else {
                    result.put(key, null);
                }
            }
            return result;
        }
        return result;
    }

    /**
     * Converts a list of resource elements into a tree structure for validation.
     *
     * @param list the list of resource elements
     * @return a {@link Map} representing the merged tree structure of the list
     */
    private Map<String, Object> extractListTree(List<?> list) {
        Map<String, Object> merged = new HashMap<>();
        for (Object element : list) {
            if (element instanceof Map<?, ?>) {
                Map<String, Object> subtree = buildResourceFieldTree(element);
                subtree.forEach(merged::putIfAbsent);
            } else {
                merged.put("value", null);
            }
        }
        return merged;
    }

    /**
     * Recursively validates the resource tree against the model tree.
     * Throws a {@link ValidationException} if any extra fields are found
     * in the resource that are not defined in the model.
     *
     * @param model    the model tree defining allowed fields
     * @param resource the resource tree to validate
     * @param path     the path prefix used for building error messages for nested fields
     * @throws ValidationException if an extra field is detected
     */
    private void validateTrees(Map<String, Object> model, Map<String, Object> resource, String path) {
        for (String field : resource.keySet()) {
            if (!model.containsKey(field)) {
                throw new ValidationException("Extra field found: " + path + field);
            }
        }
        for (Map.Entry<String, Object> modelEntry : model.entrySet()) {
            String field = modelEntry.getKey();
            Object modelChild = modelEntry.getValue();
            Object resourceChild = resource.get(field);
            if (modelChild instanceof Map && resourceChild instanceof Map) {
                validateTrees(
                        (Map<String, Object>) modelChild,
                        (Map<String, Object>) resourceChild,
                        path + field + "."
                );
            }
        }
    }

}
