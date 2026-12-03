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

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import gr.uoa.di.madgik.catalogue.config.CatalogueLibProperties;
import gr.uoa.di.madgik.catalogue.dto.IdLabel;
import gr.uoa.di.madgik.catalogue.exception.ValidationException;
import gr.uoa.di.madgik.catalogue.domain.*;
import gr.uoa.di.madgik.catalogue.domain.types.*;
import gr.uoa.di.madgik.catalogue.http.PublicAddressGuard;
import com.sun.net.httpserver.HttpServer;
import io.netty.handler.codec.dns.DefaultDnsQuestion;
import io.netty.handler.codec.dns.DnsRecordType;
import io.netty.resolver.dns.DnsNameResolverTimeoutException;
import java.net.ConnectException;
import java.net.UnknownHostException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import com.sun.net.httpserver.HttpHandler;
import gr.uoa.di.madgik.catalogue.http.BlockedUrlException;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.function.BiFunction;
import java.util.concurrent.CompletableFuture;
import java.net.SocketException;
import javax.net.ssl.SSLHandshakeException;
import io.netty.handler.codec.DecoderException;
import io.netty.handler.ssl.SslHandshakeTimeoutException;
import io.netty.handler.timeout.ReadTimeoutException;
import reactor.netty.http.client.PrematureCloseException;
import java.util.function.UnaryOperator;
import java.util.concurrent.TimeUnit;
import io.netty.resolver.AddressResolver;
import io.netty.resolver.AddressResolverGroup;
import io.netty.resolver.InetNameResolver;
import io.netty.util.concurrent.EventExecutor;
import io.netty.util.concurrent.Promise;
import reactor.netty.http.client.HttpClient;
import gr.uoa.di.madgik.registry.domain.Paging;
import gr.uoa.di.madgik.registry.domain.FacetFilter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ModelResponseValidatorTest {

    @Mock
    private ModelService modelService;

    private ModelResponseValidator validator;
    private ObjectMapper objectMapper;
    private Model testModel;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        objectMapper = JsonMapper.builder().findAndAddModules().build();

        // Load test model from classpath
        try (InputStream is = getClass().getClassLoader().getResourceAsStream("test-model.json")) {
            testModel = objectMapper.readValue(is, Model.class);
        }

        // Build properties manually — @PostConstruct is not triggered outside Spring context
        CatalogueLibProperties properties = new CatalogueLibProperties();
        properties.getModel().getValidation().setEnabled(true);
        properties.getModel().getValidation().setBaseUrl("http://localhost:8080");
        // HTTP is mocked below; skip DNS resolution of the fictitious hosts used by the test data
        properties.getModel().getValidation().setAllowPrivateAddresses(true);

        // Every URL check gets HTTP 200, avoiding real network calls.
        BiFunction<HttpMethod, URI, Mono<Integer>> ok = (method, uri) -> Mono.just(200);
        validator = new ModelResponseValidator(modelService, properties, objectMapper,
                new PublicAddressGuard(true), UnaryOperator.identity(), request -> ok);

        // Every vocabulary lookup gets HTTP 200.
        WebClient mockWebClient = mock(WebClient.class, RETURNS_DEEP_STUBS);
        WebClient.RequestHeadersSpec<?> getSpec = mockWebClient.get().uri(any(URI.class));
        lenient().doReturn(Mono.just(HttpStatus.OK)).when(getSpec).exchangeToMono(any());

        ReflectionTestUtils.setField(validator, "vocabularyClient", mockWebClient);
    }

    // -------------------------------------------------------------------------
    // Integration test: full model loaded from JSON files
    // -------------------------------------------------------------------------

    @Nested
    class IntegrationTest {

        @Test
        @SuppressWarnings("unchecked")
        void validate_resourceAgainstTestModel_shouldSucceed() throws Exception {
            Paging<Model> browsing = mock(Paging.class);
            when(browsing.getResults()).thenReturn(List.of(testModel));
            when(modelService.browse(any(FacetFilter.class))).thenReturn(browsing);

            LinkedHashMap<String, Object> resource;
            try (InputStream is = getClass().getClassLoader().getResourceAsStream("test-resource.json")) {
                resource = objectMapper.readValue(is, LinkedHashMap.class);
            }

            Object result = validator.validate(resource, "test-model");

            assertNotNull(result);
            verify(modelService).browse(any(FacetFilter.class));
        }
    }

    // -------------------------------------------------------------------------
    // Per-type unit tests — each builds a minimal single-field model on the fly
    // -------------------------------------------------------------------------

    @Nested
    class PhoneType {

        @Test
        void validPhoneNumber_passes() {
            UiField field = buildField("phone", FieldType.phone, new PatternProperties());
            stubSingleFieldModel(field);
            assertDoesNotThrow(() -> validator.validate(resource("phone", "+30 210 123 4567"), "test"));
        }

        @Test
        void invalidPhoneNumber_throws() {
            UiField field = buildField("phone", FieldType.phone, new PatternProperties());
            stubSingleFieldModel(field);
            assertThrows(ValidationException.class,
                    () -> validator.validate(resource("phone", "not-a-phone"), "test"));
        }

        @Test
        void customPatternOverridesDefault_validValue_passes() {
            PatternProperties props = new PatternProperties();
            props.setPattern("\\d{4}");
            UiField field = buildField("phone", FieldType.phone, props);
            stubSingleFieldModel(field);
            assertDoesNotThrow(() -> validator.validate(resource("phone", "1234"), "test"));
        }

        @Test
        void customPatternOverridesDefault_invalidValue_throws() {
            PatternProperties props = new PatternProperties();
            props.setPattern("\\d{4}");
            UiField field = buildField("phone", FieldType.phone, props);
            stubSingleFieldModel(field);
            assertThrows(ValidationException.class,
                    () -> validator.validate(resource("phone", "abcd"), "test"));
        }
    }

    @Nested
    class SelectType {

        private static final List<IdLabel> OPTIONS =
                List.of(new IdLabel("opt-a", "Option A"), new IdLabel("opt-b", "Option B"));

        @Test
        void knownValue_passes() {
            UiField field = buildSelectField("choice", FieldType.select, OPTIONS);
            stubSingleFieldModel(field);
            assertDoesNotThrow(() -> validator.validate(resource("choice", "opt-a"), "test"));
        }

        @Test
        void unknownValue_throws() {
            UiField field = buildSelectField("choice", FieldType.select, OPTIONS);
            stubSingleFieldModel(field);
            assertThrows(ValidationException.class,
                    () -> validator.validate(resource("choice", "opt-z"), "test"));
        }

        @Test
        void emptyValuesList_throws() {
            UiField field = buildSelectField("choice", FieldType.select, List.of());
            stubSingleFieldModel(field);
            assertThrows(ValidationException.class,
                    () -> validator.validate(resource("choice", "opt-a"), "test"));
        }
    }

    @Nested
    class RadioType {

        private static final List<IdLabel> OPTIONS =
                List.of(new IdLabel("yes", "Yes"), new IdLabel("no", "No"));

        @Test
        void knownValue_passes() {
            UiField field = buildSelectField("answer", FieldType.radio, OPTIONS);
            stubSingleFieldModel(field);
            assertDoesNotThrow(() -> validator.validate(resource("answer", "yes"), "test"));
        }

        @Test
        void unknownValue_throws() {
            UiField field = buildSelectField("answer", FieldType.radio, OPTIONS);
            stubSingleFieldModel(field);
            assertThrows(ValidationException.class,
                    () -> validator.validate(resource("answer", "maybe"), "test"));
        }
    }

    @Nested
    class ScaleType {

        private static final List<IdLabel> LEVELS = List.of(
                new IdLabel("1", "Level 1"), new IdLabel("2", "Level 2"), new IdLabel("3", "Level 3"));

        @Test
        void knownValue_passes() {
            UiField field = buildSelectField("level", FieldType.scale, LEVELS);
            stubSingleFieldModel(field);
            assertDoesNotThrow(() -> validator.validate(resource("level", "2"), "test"));
        }

        @Test
        void unknownValue_throws() {
            UiField field = buildSelectField("level", FieldType.scale, LEVELS);
            stubSingleFieldModel(field);
            assertThrows(ValidationException.class,
                    () -> validator.validate(resource("level", "9"), "test"));
        }
    }

    @Nested
    class NumberType {

        @Test
        void numberInRange_passes() {
            NumberProperties props = new NumberProperties();
            props.setMin(1);
            props.setMax(100);
            UiField field = buildField("count", FieldType.number, props);
            stubSingleFieldModel(field);
            assertDoesNotThrow(() -> validator.validate(resource("count", 42), "test"));
        }

        @Test
        void numberBelowMin_throws() {
            NumberProperties props = new NumberProperties();
            props.setMin(10);
            props.setMax(100);
            UiField field = buildField("count", FieldType.number, props);
            stubSingleFieldModel(field);
            assertThrows(ValidationException.class,
                    () -> validator.validate(resource("count", 5), "test"));
        }

        @Test
        void numberAboveMax_throws() {
            NumberProperties props = new NumberProperties();
            props.setMin(1);
            props.setMax(10);
            UiField field = buildField("count", FieldType.number, props);
            stubSingleFieldModel(field);
            assertThrows(ValidationException.class,
                    () -> validator.validate(resource("count", 99), "test"));
        }

        @Test
        void tooManyDecimals_throws() {
            NumberProperties props = new NumberProperties();
            props.setDecimals(2);
            UiField field = buildField("ratio", FieldType.number, props);
            stubSingleFieldModel(field);
            assertThrows(ValidationException.class,
                    () -> validator.validate(resource("ratio", 3.14159), "test"));
        }

        @Test
        void decimalsWithinLimit_passes() {
            NumberProperties props = new NumberProperties();
            props.setDecimals(2);
            UiField field = buildField("ratio", FieldType.number, props);
            stubSingleFieldModel(field);
            assertDoesNotThrow(() -> validator.validate(resource("ratio", 3.14), "test"));
        }

        @Test
        void numberMatchesPattern_passes() {
            NumberProperties props = new NumberProperties();
            props.setPattern("\\d{3}");
            UiField field = buildField("code", FieldType.number, props);
            stubSingleFieldModel(field);
            assertDoesNotThrow(() -> validator.validate(resource("code", 123), "test"));
        }

        @Test
        void numberDoesNotMatchPattern_throws() {
            NumberProperties props = new NumberProperties();
            props.setPattern("\\d{3}");
            UiField field = buildField("code", FieldType.number, props);
            stubSingleFieldModel(field);
            assertThrows(ValidationException.class,
                    () -> validator.validate(resource("code", 12), "test"));
        }

        @Test
        void numberAsString_parsedAndValidated() {
            NumberProperties props = new NumberProperties();
            props.setMin(0);
            props.setMax(100);
            UiField field = buildField("score", FieldType.number, props);
            stubSingleFieldModel(field);
            assertDoesNotThrow(() -> validator.validate(resource("score", "75"), "test"));
        }

        @Test
        void nonNumericString_throws() {
            UiField field = buildField("score", FieldType.number, new NumberProperties());
            stubSingleFieldModel(field);
            assertThrows(ValidationException.class,
                    () -> validator.validate(resource("score", "not-a-number"), "test"));
        }
    }

    @Nested
    class BoolType {

        @Test
        void trueBoolean_passes() {
            UiField field = buildField("active", FieldType.bool, new CustomProperties());
            stubSingleFieldModel(field);
            assertDoesNotThrow(() -> validator.validate(resource("active", true), "test"));
        }

        @Test
        void falseBoolean_passes() {
            UiField field = buildField("active", FieldType.bool, new CustomProperties());
            stubSingleFieldModel(field);
            assertDoesNotThrow(() -> validator.validate(resource("active", false), "test"));
        }

        @Test
        void stringInsteadOfBoolean_throws() {
            UiField field = buildField("active", FieldType.bool, new CustomProperties());
            stubSingleFieldModel(field);
            assertThrows(ValidationException.class,
                    () -> validator.validate(resource("active", "true"), "test"));
        }
    }

    @Nested
    class CheckboxType {

        @Test
        void trueCheckbox_passes() {
            UiField field = buildField("agreed", FieldType.checkbox, new CustomProperties());
            stubSingleFieldModel(field);
            assertDoesNotThrow(() -> validator.validate(resource("agreed", true), "test"));
        }

        @Test
        void stringInsteadOfBoolean_throws() {
            UiField field = buildField("agreed", FieldType.checkbox, new CustomProperties());
            stubSingleFieldModel(field);
            assertThrows(ValidationException.class,
                    () -> validator.validate(resource("agreed", "yes"), "test"));
        }
    }

    @Nested
    class LargeTextType {

        @Test
        void textWithinBounds_passes() {
            TextProperties props = new TextProperties();
            props.setMinLength(5);
            props.setMaxLength(50);
            UiField field = buildField("bio", FieldType.largeText, props);
            stubSingleFieldModel(field);
            assertDoesNotThrow(() -> validator.validate(resource("bio", "Hello world"), "test"));
        }

        @Test
        void textTooShort_throws() {
            TextProperties props = new TextProperties();
            props.setMinLength(10);
            UiField field = buildField("bio", FieldType.largeText, props);
            stubSingleFieldModel(field);
            assertThrows(ValidationException.class,
                    () -> validator.validate(resource("bio", "Hi"), "test"));
        }

        @Test
        void textTooLong_throws() {
            TextProperties props = new TextProperties();
            props.setMaxLength(5);
            UiField field = buildField("bio", FieldType.largeText, props);
            stubSingleFieldModel(field);
            assertThrows(ValidationException.class,
                    () -> validator.validate(resource("bio", "This is too long"), "test"));
        }

        @Test
        void noLengthConstraint_anyTextPasses() {
            UiField field = buildField("bio", FieldType.largeText, new TextProperties());
            stubSingleFieldModel(field);
            assertDoesNotThrow(() -> validator.validate(
                    resource("bio", "x".repeat(10_000)), "test"));
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    /**
     * Builds a UiField with the given name, type and properties.
     * The label is set to the name so path messages are readable.
     * subFields is set to an empty list so validateFields skips composite logic.
     */
    private static Form optionalForm() {
        Form form = new Form();
        form.setMandatory(false);
        return form;
    }

    private UiField buildField(String name, FieldType type, TypeProperties properties) {
        TypeInfo typeInfo = new TypeInfo();
        typeInfo.setType(type);
        typeInfo.setProperties(properties);

        UiField field = new UiField();
        field.setName(name);
        field.setLabel(StyledString.of(name));
        field.setTypeInfo(typeInfo);
        field.setSubFields(List.of());
        return field;
    }

    /**
     * Builds a select/radio/scale UiField whose allowed values come from a List<IdLabel>
     * rather than TypeProperties (the validator reads them from TypeInfo.getValues()).
     */
    private UiField buildSelectField(String name, FieldType type, List<IdLabel> values) {
        UiField field = buildField(name, type, new CustomProperties());
        field.getTypeInfo().setValues(values);
        return field;
    }

    /**
     * Wraps a single UiField in a two-level section hierarchy and stubs ModelService
     * to return that model for any browse call.
     *
     * Structure mirroring what validateSections expects:
     *   Section("testSection")
     *     └─ SubSection("testGroup", fields=[field])
     */
    @SuppressWarnings("unchecked")
    private void stubSingleFieldModel(UiField field) {
        stubModel(field);
    }

    @SuppressWarnings("unchecked")
    private void stubModel(UiField... fields) {
        Section subSection = new Section();
        subSection.setName("testGroup");
        subSection.setFields(List.of(fields));

        Section topSection = new Section();
        topSection.setName("testSection");
        topSection.setSubSections(List.of(subSection));

        Model model = new Model();
        model.setId("test-model");
        model.setSections(List.of(topSection));

        Paging<Model> browsing = mock(Paging.class);
        when(browsing.getResults()).thenReturn(List.of(model));
        when(modelService.browse(any(FacetFilter.class))).thenReturn(browsing);
    }

    /** Creates a flat single-entry resource map. */
    private LinkedHashMap<String, Object> resource(String fieldName, Object value) {
        LinkedHashMap<String, Object> map = new LinkedHashMap<>();
        map.put(fieldName, value);
        return map;
    }

    private VocabularyProperties vocabulary(String url) {
        VocabularyProperties vocabulary = new VocabularyProperties();
        vocabulary.setUrl(URI.create(url));
        return vocabulary;
    }

    /** A vocabulary with url parameters given as "PLACEHOLDER=sourceField". */
    private VocabularyProperties vocabulary(String url, String... placeholderFromField) {
        VocabularyProperties vocabulary = vocabulary(url);
        List<UrlParameter> parameters = new java.util.ArrayList<>();
        for (String mapping : placeholderFromField) {
            UrlParameter parameter = new UrlParameter();
            parameter.setPlaceholder(mapping.substring(0, mapping.indexOf('=')));
            parameter.setValueFromField(mapping.substring(mapping.indexOf('=') + 1));
            parameters.add(parameter);
        }
        vocabulary.setUrlParams(parameters);
        return vocabulary;
    }

    private UiField labelled(UiField field, String label) {
        field.setLabel(StyledString.of(label));
        return field;
    }

    private UiField composite(String name, String label, boolean mandatory, UiField... subFields) {
        UiField field = labelled(buildField(name, FieldType.composite, new CustomProperties()), label);
        field.getForm().setMandatory(mandatory);
        field.setSubFields(List.of(subFields));
        return field;
    }

    private UiField mandatoryString(String name) {
        UiField field = buildField(name, FieldType.string, new TextProperties());
        field.getForm().setMandatory(true);
        return field;
    }

    @SuppressWarnings("unchecked")
    private LinkedHashMap<String, Object> json(String json) {
        return objectMapper.readValue(json, LinkedHashMap.class);
    }

    @SuppressWarnings("unchecked")
    private LinkedHashMap<String, Object> validate(String json) {
        return (LinkedHashMap<String, Object>) validator.validate(json(json), "test-model");
    }

    private String rejection(String json) {
        return assertThrows(ValidationException.class, () -> validate(json)).getMessage();
    }

    /** The URIs of the vocabulary lookups made, without the one recorded while stubbing the client. */
    private List<String> vocabularyLookups() {
        WebClient client = (WebClient) ReflectionTestUtils.getField(validator, "vocabularyClient");
        ArgumentCaptor<URI> uris = ArgumentCaptor.forClass(URI.class);
        verify(client.get(), atLeast(0)).uri(uris.capture());
        return uris.getAllValues().stream().filter(Objects::nonNull).map(URI::toString).toList();
    }

    // -------------------------------------------------------------------------
    // Validation against an explicitly given model (several models per resourceType)
    // -------------------------------------------------------------------------

    @Nested
    class ExplicitModel {

        private static final String SECTION = "configurationTemplateInstance";

        private Model modelWithFields(String id, boolean nullSubSections, UiField... fields) {
            Section section = new Section();
            section.setName(SECTION);
            if (nullSubSections) {
                section.setFields(List.of(fields));
            } else {
                Section subSection = new Section();
                subSection.setName("group");
                subSection.setFields(List.of(fields));
                section.setSubSections(List.of(subSection));
            }
            Model model = new Model();
            model.setId(id);
            model.setResourceType("configuration_template_instance");
            model.setSections(List.of(section));
            return model;
        }

        private LinkedHashMap<String, Object> wrapped(String key, Object value) {
            LinkedHashMap<String, Object> inner = new LinkedHashMap<>();
            inner.put(key, value);
            LinkedHashMap<String, Object> outer = new LinkedHashMap<>();
            outer.put(SECTION, inner);
            return outer;
        }

        @Test
        void validResource_passesWithoutLookingTheModelUp() {
            Model model = modelWithFields("m-a", false, buildField("title", FieldType.string, new CustomProperties()));

            assertNotNull(validator.validate(wrapped("title", "hello"), model));
            verifyNoInteractions(modelService);
        }

        @Test
        void extraField_throws() {
            Model model = modelWithFields("m-a", false, buildField("title", FieldType.string, new CustomProperties()));

            ValidationException e = assertThrows(ValidationException.class,
                    () -> validator.validate(wrapped("other", "x"), model));
            assertTrue(e.getMessage().contains("Extra field"));
        }

        @Test
        void sameResourceIsCheckedAgainstTheGivenModelOnly() {
            Model modelA = modelWithFields("m-a", false, buildField("a", FieldType.string, new CustomProperties()));
            Model modelB = modelWithFields("m-b", false, buildField("b", FieldType.string, new CustomProperties()));

            assertNotNull(validator.validate(wrapped("a", "x"), modelA));
            assertThrows(ValidationException.class, () -> validator.validate(wrapped("a", "x"), modelB));
        }

        @Test
        void missingMandatoryField_throws() {
            UiField field = buildField("title", FieldType.string, new CustomProperties());
            field.getForm().setMandatory(true);
            Model model = modelWithFields("m-a", false, field);

            assertThrows(ValidationException.class, () -> validator.validate(wrapped("title", ""), model));
        }

        @Test
        void emptySkeletonWithNullSubSections_doesNotThrowNullPointerException() {
            Model model = modelWithFields("m-a", true);
            LinkedHashMap<String, Object> resource = new LinkedHashMap<>();
            resource.put(SECTION, new LinkedHashMap<String, Object>());

            assertDoesNotThrow(() -> validator.validate(resource, model));
        }
    }

    @Nested
    class VocabularyUrlParameters {

        private UiField domain(String name) {
            return labelled(buildField(name, FieldType.vocabulary, vocabulary("/vocabularies/domains")), "Domain");
        }

        private UiField subdomain(String parameterSource) {
            return buildField("subdomain", FieldType.vocabulary,
                    vocabulary("/vocabularies/subdomains?parent=PARENT", "PARENT=" + parameterSource));
        }

        private static final String PHYSICS_IN_NATURAL_SCIENCES =
                "http://localhost:8080/vocabularies/subdomains/physics?parent=natural_sciences";

        @Test
        void topLevelFieldIsReadForAVocabularyInsideAComposite() {
            stubModel(domain("domain"), composite("entries", "Entries", false, subdomain("domain")));

            validate("""
                    {"domain": "natural_sciences", "entries": [{"subdomain": "physics"}]}""");

            assertTrue(vocabularyLookups().contains(PHYSICS_IN_NATURAL_SCIENCES));
            verify(modelService, never()).getAllFields(any());
        }

        @Test
        void fieldOfAnotherCompositeIsRead() {
            stubModel(composite("classification", "Classification", false, domain("domain")),
                    composite("details", "Details", false, subdomain("domain")));

            validate("""
                    {"classification": {"domain": "natural_sciences"}, "details": {"subdomain": "physics"}}""");

            assertTrue(vocabularyLookups().contains(PHYSICS_IN_NATURAL_SCIENCES));
        }

        @Test
        void fieldIsReadFromAResourceWrappedBySection() {
            stubModel(domain("domain"), subdomain("domain"));

            validate("""
                    {"testSection": {"domain": "natural_sciences", "subdomain": "physics"}}""");

            assertTrue(vocabularyLookups().contains(PHYSICS_IN_NATURAL_SCIENCES));
        }

        @Test
        void fieldIsFoundByIdBeforeName() {
            UiField domain = domain("domainCode");
            domain.setId("field-domain");
            stubModel(domain, subdomain("field-domain"));

            validate("""
                    {"domainCode": "natural_sciences", "subdomain": "physics"}""");

            assertTrue(vocabularyLookups().contains(PHYSICS_IN_NATURAL_SCIENCES));
        }

        @Test
        void everyParameterIsReplaced() {
            UiField item = buildField("item", FieldType.vocabulary,
                    vocabulary("/vocabularies/items?a=FIRST&b=SECOND", "FIRST=first", "SECOND=second"));
            stubModel(buildField("first", FieldType.string, new TextProperties()),
                    buildField("second", FieldType.string, new TextProperties()), item);

            validate("""
                    {"first": "x y", "second": "z", "item": "i"}""");

            assertEquals(List.of("http://localhost:8080/vocabularies/items/i?a=x%20y&b=z"), vocabularyLookups());
        }

        @Test
        void emptyParameterFieldIsLeftOutOfTheQuery() {
            stubModel(domain("domain"), composite("entries", "Entries", false, subdomain("domain")));

            validate("""
                    {"entries": [{"subdomain": "physics"}]}""");

            assertEquals(List.of("http://localhost:8080/vocabularies/subdomains/physics"), vocabularyLookups());
        }

        @Test
        void onlyTheQueryParameterOfTheEmptyFieldIsLeftOut() {
            UiField item = buildField("item", FieldType.vocabulary,
                    vocabulary("/vocabularies/items?a=FIRST&fixed=1&b=SECOND", "FIRST=first", "SECOND=second"));
            stubModel(buildField("first", FieldType.string, new TextProperties()),
                    buildField("second", FieldType.string, new TextProperties()), item);

            validate("""
                    {"second": "z", "item": "i"}""");

            assertEquals(List.of("http://localhost:8080/vocabularies/items/i?fixed=1&b=z"), vocabularyLookups());
        }

        @Test
        void emptyParameterFieldInThePathIsRejectedWithoutALookup() {
            UiField id = buildField("id", FieldType.vocabulary, vocabulary("/api/TYPE/list", "TYPE=type"));
            stubModel(labelled(buildField("type", FieldType.string, new TextProperties()), "Type"), id);

            assertEquals("Field 'testSection -> testGroup -> id' is invalid. It cannot be looked up without a value for 'Type'",
                    rejection("{\"id\": \"x\"}"));
            assertEquals(List.of(), vocabularyLookups());
        }

        @Test
        void parameterInThePathIsEncoded() {
            UiField id = buildField("id", FieldType.vocabulary, vocabulary("/api/TYPE/list", "TYPE=type"));
            stubModel(buildField("type", FieldType.string, new TextProperties()), id);

            validate("""
                    {"type": "a/b", "id": "21.T1/x"}""");

            assertEquals(List.of("http://localhost:8080/api/a%2Fb/list/21.T1/x"), vocabularyLookups());
        }

        @Test
        void vocabularyValueThatIsAUrlNeedsNoParameter() {
            UiField id = buildField("id", FieldType.vocabulary, vocabulary("/api/TYPE/list", "TYPE=type"));
            stubModel(buildField("type", FieldType.string, new TextProperties()), id);

            assertDoesNotThrow(() -> validate("{\"id\": \"https://vocab.example.org/x\"}"));
            assertEquals(List.of(), vocabularyLookups());
        }

        @Test
        void parameterWhosePlaceholderIsNotInTheUrlIsIgnored() {
            stubModel(buildField("item", FieldType.vocabulary, vocabulary("/vocabularies/items", "ABSENT=unknown")));

            validate("{\"item\": \"i\"}");

            assertEquals(List.of("http://localhost:8080/vocabularies/items/i"), vocabularyLookups());
        }

        @Test
        void placeholdersAreReplacedOnceLongestFirst() {
            UiField item = buildField("item", FieldType.vocabulary,
                    vocabulary("/vocabularies/items?a=P2&b=P", "P=first", "P2=second"));
            stubModel(buildField("first", FieldType.string, new TextProperties()),
                    buildField("second", FieldType.string, new TextProperties()), item);

            validate("""
                    {"first": "P2", "second": "2", "item": "i"}""");

            assertEquals(List.of("http://localhost:8080/vocabularies/items/i?a=2&b=P2"), vocabularyLookups());
        }

        @Test
        void parameterValueIsTrimmed() {
            stubModel(domain("domain"), subdomain("domain"));

            validate("""
                    {"domain": " natural_sciences ", "subdomain": "physics"}""");

            assertTrue(vocabularyLookups().contains(PHYSICS_IN_NATURAL_SCIENCES));
        }

        @Test
        void compositeAsParameterFieldIsRejected() {
            stubModel(composite("classification", "Classification", false, domain("domain")),
                    subdomain("classification"));

            assertEquals("Field 'testSection -> testGroup -> subdomain' is invalid. It depends on 'Classification', which is not a plain value",
                    rejection("""
                            {"classification": {"domain": "natural_sciences"}, "subdomain": "physics"}"""));
        }

        @Test
        void sharedNameOrIdIsResolvedInTheEnclosingEntry() {
            UiField otherCode = buildField("code", FieldType.string, new TextProperties());
            UiField code = buildField("code", FieldType.string, new TextProperties());
            UiField item = buildField("item", FieldType.vocabulary, vocabulary("/vocabularies/items?p=P", "P=code"));
            stubModel(composite("a", "A", false, otherCode), composite("b", "B", false, code, item));
            String resource = """
                    {"a": {"code": "x"}, "b": {"code": "y", "item": "i"}}""";

            validate(resource);
            otherCode.setId("code");
            code.setId("code");
            validate(resource);

            assertEquals(List.of("http://localhost:8080/vocabularies/items/i?p=y",
                    "http://localhost:8080/vocabularies/items/i?p=y"), vocabularyLookups());
        }

        @Test
        void fieldInsideNestedRepeatedCompositesIsReadFromItsOwnGroup() {
            stubModel(composite("groups", "Groups", false,
                    composite("domains", "Domains", false, domain("domain")), subdomain("domain")));

            validate("""
                    {"groups": [{"domains": [{"domain": "natural_sciences"}], "subdomain": "physics"},
                                {"domains": [{"domain": "humanities"}], "subdomain": "history"}]}""");

            List<String> lookups = vocabularyLookups();
            assertTrue(lookups.contains(PHYSICS_IN_NATURAL_SCIENCES));
            assertTrue(lookups.contains("http://localhost:8080/vocabularies/subdomains/history?parent=humanities"));
        }

        @Test
        void tieInsideAnEntryIsRejectedEvenWhenATopLevelFieldSharesTheName() {
            UiField item = buildField("item", FieldType.vocabulary, vocabulary("/vocabularies/items?p=P", "P=code"));
            stubModel(buildField("code", FieldType.string, new TextProperties()),
                    composite("c", "C", false,
                            composite("a", "A", false, buildField("code", FieldType.string, new TextProperties())),
                            composite("b", "B", false, buildField("code", FieldType.string, new TextProperties())),
                            item));

            assertEquals("Field 'testSection -> testGroup -> C -> item' is invalid. Its vocabulary depends on 'code', which is not a single field of the model",
                    rejection("""
                            {"code": "t", "c": {"a": {"code": "x"}, "b": {"code": "y"}, "item": "i"}}"""));
        }

        @Test
        void idIsMatchedBeforeACloserName() {
            UiField other = buildField("other", FieldType.string, new TextProperties());
            other.setId("ref");
            UiField item = buildField("item", FieldType.vocabulary, vocabulary("/vocabularies/items?p=P", "P=ref"));
            stubModel(other, composite("b", "B", false, buildField("ref", FieldType.string, new TextProperties()), item));

            validate("""
                    {"other": "t", "b": {"ref": "x", "item": "i"}}""");

            assertEquals(List.of("http://localhost:8080/vocabularies/items/i?p=t"), vocabularyLookups());
        }

        @Test
        void fieldWithSeveralValuesIsRejected() {
            stubModel(composite("domains", "Domains", false, domain("domain")), subdomain("domain"));

            assertEquals("Field 'testSection -> testGroup -> subdomain' is invalid. It depends on 'Domain', which has more than one value",
                    rejection("""
                            {"domains": [{"domain": "natural_sciences"}, {"domain": "humanities"}], "subdomain": "physics"}"""));
            assertDoesNotThrow(() -> validate("""
                    {"domains": [{"domain": "natural_sciences"}, {"domain": "natural_sciences"}], "subdomain": "physics"}"""));
        }

        @Test
        void parameterNamingNoFieldIsRejected() {
            stubModel(subdomain("unknown"));

            assertEquals("Field 'testSection -> testGroup -> subdomain' is invalid. Its vocabulary depends on 'unknown', which is not a single field of the model",
                    rejection("{\"subdomain\": \"physics\"}"));
        }

        @Test
        void fieldsWithoutSubFieldsAreIndexed() {
            UiField domain = domain("domain");
            domain.setSubFields(null);
            stubModel(domain, subdomain("domain"));

            validate("""
                    {"domain": "natural_sciences", "subdomain": "physics"}""");

            assertTrue(vocabularyLookups().contains(PHYSICS_IN_NATURAL_SCIENCES));
        }

        @Test
        void whitespaceOnlyParameterFieldIsLeftOutOfTheQuery() {
            stubModel(domain("domain"), subdomain("domain"));

            validate("""
                    {"domain": "  ", "subdomain": "physics"}""");

            assertEquals(List.of("http://localhost:8080/vocabularies/subdomains/physics"), vocabularyLookups());
        }

        @Test
        void numericParameterFieldIsUsedAsText() {
            stubModel(buildField("level", FieldType.number, new NumberProperties()), subdomain("level"));

            validate("""
                    {"level": 3, "subdomain": "physics"}""");

            assertEquals(List.of("http://localhost:8080/vocabularies/subdomains/physics?parent=3"), vocabularyLookups());
        }

        @Test
        void listFieldWithOneNonBlankValueIsUsed() {
            stubModel(domain("domain"), subdomain("domain"));

            validate("""
                    {"domain": ["natural_sciences", " "], "subdomain": "physics"}""");

            assertTrue(vocabularyLookups().contains(PHYSICS_IN_NATURAL_SCIENCES));
        }

        @Test
        void blankDependentValueNeedsNoParameterInThePath() {
            UiField id = buildField("id", FieldType.vocabulary, vocabulary("/api/TYPE/list", "TYPE=type"));
            stubModel(buildField("type", FieldType.string, new TextProperties()), id);

            assertDoesNotThrow(() -> validate("{\"id\": \" \"}"));
            assertEquals(List.of(), vocabularyLookups());
        }

        @Test
        void sharedNameOfSubfieldsIsAmbiguousOutsideTheirEntries() {
            UiField item = buildField("item", FieldType.vocabulary, vocabulary("/vocabularies/items?p=P", "P=code"));
            stubModel(composite("a", "A", false, buildField("code", FieldType.string, new TextProperties())),
                    composite("b", "B", false, buildField("code", FieldType.string, new TextProperties())), item);

            assertEquals("Field 'testSection -> testGroup -> item' is invalid. Its vocabulary depends on 'code', which is not a single field of the model",
                    rejection("""
                            {"a": {"code": "x"}, "b": {"code": "y"}, "item": "i"}"""));
        }

        @Test
        void topLevelFieldIsChosenOverASubfieldSharingItsName() {
            UiField item = buildField("item", FieldType.vocabulary, vocabulary("/vocabularies/items?p=P", "P=code"));
            stubModel(buildField("code", FieldType.string, new TextProperties()),
                    composite("b", "B", false, buildField("code", FieldType.string, new TextProperties())), item);

            validate("""
                    {"code": "x", "b": {"code": "y"}, "item": "i"}""");

            assertEquals(List.of("http://localhost:8080/vocabularies/items/i?p=x"), vocabularyLookups());
        }

        @Test
        void subfieldOfTheSameEntryIsChosenOverOneOfANestedComposite() {
            UiField item = buildField("item", FieldType.vocabulary, vocabulary("/vocabularies/items?p=P", "P=code"));
            stubModel(composite("b", "B", false, buildField("code", FieldType.string, new TextProperties()),
                    composite("inner", "Inner", false, buildField("code", FieldType.string, new TextProperties())), item));

            validate("""
                    {"b": {"code": "x", "inner": {"code": "y"}, "item": "i"}}""");

            assertEquals(List.of("http://localhost:8080/vocabularies/items/i?p=x"), vocabularyLookups());
        }
    }

    @Nested
    class VocabularyLookupUri {

        private final java.util.ArrayDeque<String> path = new java.util.ArrayDeque<>(List.of("field"));

        @Test
        void relativeVocabularyUrlIsResolvedAgainstTheBaseUrl() {
            URI uri = validator.vocabularyLookupUri(vocabulary("vocabularies/domains"), "physics", Map.of(), path);

            assertEquals("http://localhost:8080/vocabularies/domains/physics", uri.toString());
        }

        @Test
        void pidKeepsItsSlash() {
            URI uri = validator.vocabularyLookupUri(vocabulary("https://vocab.example.org/pids"), "21.T15999/EnMoNU00", Map.of(), path);

            assertEquals("https://vocab.example.org/pids/21.T15999/EnMoNU00", uri.toString());
        }

        @Test
        void valueIsAppendedBeforeTheVocabularyQueryString() {
            URI uri = validator.vocabularyLookupUri(vocabulary("/api/records/list?federation=true"), "abc", Map.of(), path);

            assertEquals("http://localhost:8080/api/records/list/abc?federation=true", uri.toString());
        }

        @Test
        void reservedCharactersOfTheValueStayInThePath() {
            URI uri = validator.vocabularyLookupUri(vocabulary("/vocabularies"), "a?admin=true#x %41", Map.of(), path);

            assertEquals("/vocabularies/a%3Fadmin=true%23x%20%2541", uri.getRawPath());
            assertNull(uri.getRawQuery());
            assertNull(uri.getRawFragment());
        }

        @Test
        void dotSegmentsAreRejected() {
            assertThrows(ValidationException.class,
                    () -> validator.vocabularyLookupUri(vocabulary("/vocabularies/domains"), "../../admin", Map.of(), path));
            assertThrows(ValidationException.class,
                    () -> validator.vocabularyLookupUri(vocabulary("/vocabularies/domains"), "a/./b", Map.of(), path));
        }

        @Test
        void parameterValueIsEncodedIntoItsPlaceholder() {
            URI uri = validator.vocabularyLookupUri(vocabulary("/vocabularies/subdomains?parent=PARENT"), "optics",
                    Map.of("PARENT", new ModelResponseValidator.UrlParameterValue("physics&admin=true/x", "parent")), path);

            assertEquals("/vocabularies/subdomains/optics", uri.getRawPath());
            assertEquals("parent=physics%26admin%3Dtrue%2Fx", uri.getRawQuery());
        }

        private Map<String, ModelResponseValidator.UrlParameterValue> parent(String value) {
            return Map.of("PARENT", new ModelResponseValidator.UrlParameterValue(value, "Parent"));
        }

        private String lookup(String url, Map<String, ModelResponseValidator.UrlParameterValue> parameters) {
            return validator.vocabularyLookupUri(vocabulary(url), "physics", parameters, path).toString();
        }

        private String rejectedLookup(String url, Map<String, ModelResponseValidator.UrlParameterValue> parameters) {
            return assertThrows(ValidationException.class, () -> lookup(url, parameters)).getMessage();
        }

        private static final String NO_PARENT = "Field 'field' is invalid. It cannot be looked up without a value for 'Parent'";

        @Test
        void encodedSpaceOfTheVocabularyPathIsKept() {
            String url = "/api/vocabulary/types/Scientific%20subdomain?parent_id=PARENT";

            assertEquals("http://localhost:8080/api/vocabulary/types/Scientific%20subdomain/physics?parent_id=natural%20sciences",
                    lookup(url, parent("natural sciences")));
            assertEquals("http://localhost:8080/api/vocabulary/types/Scientific%20subdomain/physics",
                    lookup(url, parent(null)));
        }

        @Test
        void leftOutParameterKeepsTheOtherPairsInOrder() {
            assertEquals("http://localhost:8080/v/physics?a=1&c=3", lookup("/v?a=1&b=PARENT&c=3", parent(null)));
            assertEquals("http://localhost:8080/v/physics?a=1", lookup("/v?a=1&b=PARENT", parent(null)));
            assertEquals("http://localhost:8080/v/physics?c=3", lookup("/v?b=PARENT&c=3", parent(null)));
        }

        @Test
        void trailingSeparatorDoesNotLeaveADanglingQuery() {
            assertEquals("http://localhost:8080/v/physics", lookup("/v?b=PARENT&", parent(null)));
        }

        @Test
        void pairsWithoutAValueAreKept() {
            assertEquals("http://localhost:8080/v/physics?flag&a=", lookup("/v?flag&a=&b=PARENT", parent(null)));
        }

        @Test
        void placeholderRepeatedInTheQueryIsReplacedOrLeftOutEverywhere() {
            assertEquals("http://localhost:8080/v/physics?a=x&b=x", lookup("/v?a=PARENT&b=PARENT", parent("x")));
            assertEquals("http://localhost:8080/v/physics?c=3", lookup("/v?a=PARENT&c=3&b=PARENT", parent(null)));
        }

        @Test
        void placeholderWithoutAValueThatIsNotAWholeQueryValueIsRejected() {
            assertEquals(NO_PARENT, rejectedLookup("/v?q=type:PARENT", parent(null)));
            assertEquals(NO_PARENT, rejectedLookup("/v?PARENT=1", parent(null)));
            assertEquals(NO_PARENT, rejectedLookup("/v?PARENT", parent(null)));
            assertEquals(NO_PARENT, rejectedLookup("/v/PARENT?parent=PARENT", parent(null)));
        }

        @Test
        void placeholderInPartOfAQueryValueOrKeyIsEncoded() {
            assertEquals("http://localhost:8080/v/physics?q=type:a%3Ab", lookup("/v?q=type:PARENT", parent("a:b")));
            assertEquals("http://localhost:8080/v/physics?x=1", lookup("/v?PARENT=1", parent("x")));
        }

        @Test
        void vocabularyUrlThatIsOnlyAQueryIsResolvedAgainstTheBaseUrl() {
            assertEquals("http://localhost:8080/physics?parent=x", lookup("?parent=PARENT", parent("x")));
            assertEquals("http://localhost:8080/physics", lookup("?parent=PARENT", parent(null)));
        }

        @Test
        void absoluteVocabularyUrlIsNotResolvedAgainstTheBaseUrl() {
            assertEquals("https://vocab.example.org/v/physics?parent=x",
                    lookup("https://vocab.example.org/v?parent=PARENT", parent("x")));
            assertEquals("https://vocab.example.org/v/physics",
                    lookup("https://vocab.example.org/v?parent=PARENT", parent(null)));
        }

        @Test
        void placeholderInTheSchemeOrHostIsRejected() {
            String rejected = "Field 'field' is invalid. Its vocabulary url takes the parameter 'PARENT' into its scheme or host";
            for (String url : List.of("https://PARENT.example.org/v", "https://PARENT/v", "PARENT://example.org/v",
                    "https://example.org:PARENT/v", "https://user@PARENT?q=1", "https://PARENT#x",
                    "//PARENT/v", "https:PARENT/v", "x:/PARENT")) {
                assertEquals(rejected, rejectedLookup(url, parent("169.254.169.254")), url);
                assertEquals(rejected, rejectedLookup(url, parent(null)), url);
            }
        }

        @Test
        void placeholderInThePathOfAnAbsoluteUrlIsReplaced() {
            assertEquals("https://example.org/v/x/physics", lookup("https://example.org/v/PARENT", parent("x")));
        }

        @Test
        void placeholderInTheFragmentIsReplacedOrRejectedWithoutAValue() {
            assertEquals("http://localhost:8080/v/physics#x", lookup("/v#PARENT", parent("x")));
            assertEquals(NO_PARENT, rejectedLookup("/v#PARENT", parent(null)));
        }

        @Test
        void parameterBeforeAFragmentIsLeftOut() {
            assertEquals("http://localhost:8080/v/physics#top", lookup("/v?parent=PARENT#top", parent(null)));
        }
    }

    @Nested
    class CompositeType {

        private UiField domain;
        private UiField subdomain;

        @BeforeEach
        void buildSubfields() {
            domain = labelled(buildField("scientificDomain", FieldType.vocabulary, vocabulary("/vocabularies/domains")),
                    "Scientific Domain");
            subdomain = labelled(buildField("scientificSubdomain", FieldType.vocabulary,
                    vocabulary("/vocabularies/subdomains?parent=PARENT", "PARENT=scientificDomain")),
                    "Scientific Subdomain");
            domain.getForm().setMandatory(true);
            subdomain.getForm().setMandatory(true);
        }

        private UiField scientificDomains(boolean mandatory) {
            UiField field = composite("scientificDomains", "Scientific Domains", mandatory, domain, subdomain);
            stubModel(field);
            return field;
        }

        private static Form mandatoryForm() {
            Form form = new Form();
            form.setMandatory(true);
            return form;
        }

        /** A mandatory, repeatable composite 'creators' with mandatory firstName and lastName subfields. */
        private void stubCreators() {
            UiField firstName = buildField("firstName", FieldType.string, new CustomProperties());
            firstName.setForm(mandatoryForm());
            UiField lastName = buildField("lastName", FieldType.string, new CustomProperties());
            lastName.setForm(mandatoryForm());
            UiField creators = buildField("creators", FieldType.composite, new CustomProperties());
            creators.setForm(mandatoryForm());
            creators.setSubFields(List.of(firstName, lastName));
            stubSingleFieldModel(creators);
        }

        private LinkedHashMap<String, Object> creator(String firstName, String lastName) {
            LinkedHashMap<String, Object> creator = new LinkedHashMap<>();
            creator.put("firstName", firstName);
            if (lastName != null) {
                creator.put("lastName", lastName);
            }
            return creator;
        }

        @Test
        void listComposite_missingMandatorySubfield_isRejected() {
            stubCreators();
            assertThrows(ValidationException.class, () -> validator.validate(
                    resource("creators", List.of(creator("Ada", null))), "test"));
        }

        @Test
        void listComposite_missingMandatorySubfieldInSecondEntry_isRejected() {
            stubCreators();
            assertThrows(ValidationException.class, () -> validator.validate(
                    resource("creators", List.of(creator("Ada", "Lovelace"), creator("Alan", null))), "test"));
        }

        @Test
        void listComposite_allSubfieldsPresent_passes() {
            stubCreators();
            assertDoesNotThrow(() -> validator.validate(
                    resource("creators", List.of(creator("Ada", "Lovelace"), creator("Alan", "Turing"))), "test"));
        }

        @Test
        void singleComposite_missingMandatorySubfield_isRejected() {
            stubCreators();
            assertThrows(ValidationException.class, () -> validator.validate(
                    resource("creators", creator("Ada", null)), "test"));
        }
        @Test
        void subFieldsWithoutLabel_doNotBreakValidation() {
            UiField checkbox = buildField("football", FieldType.checkbox, new CustomProperties());
            checkbox.setLabel(new StyledString()); // the builder keeps the label of a checkbox in its type properties, the label text is null
            checkbox.setForm(optionalForm());
            UiField composite = buildField("sport", FieldType.composite, new CustomProperties());
            composite.setForm(optionalForm());
            composite.setSubFields(List.of(checkbox));
            stubSingleFieldModel(composite);

            LinkedHashMap<String, Object> sport = new LinkedHashMap<>();
            sport.put("football", true);
            assertDoesNotThrow(() -> validator.validate(resource("sport", sport), "test"));
        }

        @Test
        void optionalListWithAnEntryMissingAMandatorySubfieldIsRejected() {
            scientificDomains(false);

            assertEquals("Mandatory field 'testSection -> testGroup -> Scientific Domains -> Scientific Subdomain' is empty.",
                    rejection("""
                            {"scientificDomains": [{"scientificDomain": "natural_sciences"}]}"""));
        }

        @Test
        void optionalListMayBeEmptyNullOrAbsent() {
            scientificDomains(false);

            assertDoesNotThrow(() -> validate("{\"scientificDomains\": []}"));
            assertDoesNotThrow(() -> validate("{\"scientificDomains\": null}"));
            assertDoesNotThrow(() -> validate("{}"));
        }

        @Test
        void optionalListWithCompleteEntriesPasses() {
            scientificDomains(false);

            LinkedHashMap<String, Object> validated = validate("""
                    {"scientificDomains": [{"scientificDomain": "natural_sciences", "scientificSubdomain": "physics"}]}""");

            assertEquals(List.of(Map.of("scientificDomain", "natural_sciences", "scientificSubdomain", "physics")),
                    validated.get("scientificDomains"));
        }

        @Test
        void entriesWithoutValuesAreRemovedAndAnEmptiedListBecomesNull() {
            scientificDomains(false);

            assertNull(validate("{\"scientificDomains\": []}").get("scientificDomains"));
            assertNull(validate("{\"scientificDomains\": [{}]}").get("scientificDomains"));
            assertNull(validate("{\"scientificDomains\": [{\"scientificDomain\": \" \"}]}").get("scientificDomains"));
            assertEquals(List.of(Map.of("scientificDomain", "natural_sciences", "scientificSubdomain", "physics")),
                    validate("""
                            {"scientificDomains": [{}, {"scientificDomain": "natural_sciences", "scientificSubdomain": "physics"}]}""")
                            .get("scientificDomains"));
        }

        @Test
        void mandatoryListWithAnEntryMissingAMandatorySubfieldIsRejected() {
            scientificDomains(true);

            assertEquals("Mandatory field 'testSection -> testGroup -> Scientific Domains -> Scientific Subdomain' is empty.",
                    rejection("""
                            {"scientificDomains": [{"scientificDomain": "natural_sciences", "scientificSubdomain": "physics"},
                                                   {"scientificDomain": "natural_sciences"}]}"""));
        }

        @Test
        void mandatoryListWithoutValuesIsRejected() {
            scientificDomains(true);

            String expected = "Mandatory field 'testSection -> testGroup -> Scientific Domains' is empty.";
            assertEquals(expected, rejection("{\"scientificDomains\": []}"));
            assertEquals(expected, rejection("{\"scientificDomains\": [{}]}"));
        }

        @Test
        void subfieldsOfListEntriesAreTypeValidated() {
            UiField count = buildField("count", FieldType.number, new NumberProperties());
            stubModel(composite("entries", "Entries", false, count));

            assertDoesNotThrow(() -> validate("{\"entries\": [{\"count\": \"3\"}]}"));
            assertEquals("Field 'testSection -> testGroup -> Entries -> count' is invalid. Value 'many' is not a valid number",
                    rejection("{\"entries\": [{\"count\": \"3\"}, {\"count\": \"many\"}]}"));
        }

        @Test
        void optionalSingleCompositeIsCheckedLikeAListEntry() {
            stubModel(composite("contact", "Contact", false,
                    mandatoryString("name"), mandatoryString("email")));

            assertEquals("Mandatory field 'testSection -> testGroup -> Contact -> email' is empty.",
                    rejection("{\"contact\": {\"name\": \"Jane\"}}"));
            assertDoesNotThrow(() -> validate("{\"contact\": {\"name\": \"Jane\", \"email\": \"jane@example.org\"}}"));
            assertNull(validate("{\"contact\": {\"name\": \"\"}}").get("contact"));
        }

        @Test
        void compositesNestedInEntriesFollowTheSameRule() {
            UiField identifier = composite("identifier", "Identifier", false,
                    mandatoryString("id"), mandatoryString("scheme"));
            stubModel(composite("affiliations", "Affiliations", false, mandatoryString("name"), identifier));

            assertDoesNotThrow(() -> validate("{\"affiliations\": [{\"name\": \"Lab\"}]}"));
            assertDoesNotThrow(() -> validate("""
                    {"affiliations": [{"name": "Lab", "identifier": {"id": "1", "scheme": "ror"}}]}"""));
            assertEquals("Mandatory field 'testSection -> testGroup -> Affiliations -> Identifier -> scheme' is empty.",
                    rejection("{\"affiliations\": [{\"name\": \"Lab\", \"identifier\": {\"id\": \"1\"}}]}"));
            assertEquals("Mandatory field 'testSection -> testGroup -> Affiliations -> name' is empty.",
                    rejection("{\"affiliations\": [{\"identifier\": {\"id\": \"1\", \"scheme\": \"ror\"}}]}"));
            assertNull(((Map<?, ?>) ((List<?>) validate("""
                    {"affiliations": [{"name": "Lab", "identifier": {"id": ""}}]}""")
                    .get("affiliations")).getFirst()).get("identifier"));
        }

        @Test
        void dependentVocabularyIsLookedUpWithTheDomainOfItsOwnEntry() {
            scientificDomains(false);

            validate("""
                    {"scientificDomains": [{"scientificDomain": "natural_sciences", "scientificSubdomain": "physics"},
                                           {"scientificDomain": "humanities", "scientificSubdomain": "history"}]}""");

            assertEquals(List.of(
                            "http://localhost:8080/vocabularies/domains/natural_sciences",
                            "http://localhost:8080/vocabularies/subdomains/physics?parent=natural_sciences",
                            "http://localhost:8080/vocabularies/domains/humanities",
                            "http://localhost:8080/vocabularies/subdomains/history?parent=humanities"),
                    vocabularyLookups());
        }

        @Test
        void mandatorySingleCompositeWithoutValuesIsRejected() {
            stubModel(composite("contact", "Contact", true, mandatoryString("name")));

            String expected = "Mandatory field 'testSection -> testGroup -> Contact' is empty.";
            assertEquals(expected, rejection("{\"contact\": {}}"));
            assertEquals(expected, rejection("{}"));
        }

        @Test
        void mandatoryCompositeNestedInAFilledEntryIsRequired() {
            UiField identifier = composite("identifier", "Identifier", true, mandatoryString("id"));
            stubModel(composite("affiliations", "Affiliations", false, mandatoryString("name"), identifier));

            assertEquals("Mandatory field 'testSection -> testGroup -> Affiliations -> Identifier' is empty.",
                    rejection("{\"affiliations\": [{\"name\": \"Lab\"}]}"));
            assertDoesNotThrow(() -> validate("{\"affiliations\": []}"));
        }

        @Test
        void mandatoryFlagsOfSubfieldsDecideWhatAFilledEntryNeeds() {
            String domainOnly = "{\"scientificDomains\": [{\"scientificDomain\": \"natural_sciences\"}]}";
            String subdomainOnly = "{\"scientificDomains\": [{\"scientificSubdomain\": \"physics\"}]}";
            String domainMissing = "Mandatory field 'testSection -> testGroup -> Scientific Domains -> Scientific Domain' is empty.";
            String subdomainMissing = "Mandatory field 'testSection -> testGroup -> Scientific Domains -> Scientific Subdomain' is empty.";

            scientificDomains(false);
            assertEquals(subdomainMissing, rejection(domainOnly));
            assertEquals(domainMissing, rejection(subdomainOnly));

            subdomain.getForm().setMandatory(false);
            scientificDomains(false);
            assertDoesNotThrow(() -> validate(domainOnly));
            assertEquals(domainMissing, rejection(subdomainOnly));

            domain.getForm().setMandatory(false);
            subdomain.getForm().setMandatory(true);
            scientificDomains(false);
            assertEquals(subdomainMissing, rejection(domainOnly));
            assertDoesNotThrow(() -> validate(subdomainOnly));

            subdomain.getForm().setMandatory(false);
            scientificDomains(false);
            assertDoesNotThrow(() -> validate(domainOnly));
            assertDoesNotThrow(() -> validate(subdomainOnly));
            assertTrue(vocabularyLookups().contains("http://localhost:8080/vocabularies/subdomains/physics"));
        }

        @Test
        void plainValueInPlaceOfAnEntryIsRejected() {
            stubModel(composite("contact", "Contact", false, mandatoryString("name")),
                    composite("entries", "Entries", false, mandatoryString("name")));

            String contact = "Field 'testSection -> testGroup -> Contact' is invalid. Expected an object of its subfields";
            assertEquals(contact + ", found 'MIT'", rejection("{\"contact\": \"MIT\"}"));
            assertEquals(contact + ", found '3'", rejection("{\"contact\": 3}"));
            assertEquals("Field 'testSection -> testGroup -> Entries' is invalid. Expected an object of its subfields, found 'MIT'",
                    rejection("{\"entries\": [{\"name\": \"a\"}, \"MIT\"]}"));
            assertNull(validate("{\"contact\": \" \", \"entries\": [\"\"]}").get("contact"));
        }

        @Test
        void booleanOrNumberInPlaceOfAnEntryIsRejected() {
            stubModel(composite("contact", "Contact", false, mandatoryString("name")));

            String expected = "Field 'testSection -> testGroup -> Contact' is invalid. Expected an object of its subfields, found ";
            assertEquals(expected + "'false'", rejection("{\"contact\": false}"));
            assertEquals(expected + "'0'", rejection("{\"contact\": 0}"));
            assertEquals(expected + "'true'", rejection("{\"contact\": [true]}"));
        }

        @Test
        void plainValueInPlaceOfAMandatoryEntryIsReportedAsSuch() {
            stubModel(composite("contact", "Contact", true, mandatoryString("name")));

            assertEquals("Field 'testSection -> testGroup -> Contact' is invalid. Expected an object of its subfields, found 'MIT'",
                    rejection("{\"contact\": \"MIT\"}"));
        }

        @Test
        void nestedListInPlaceOfAnEntryIsRejectedUnlessEmpty() {
            stubModel(composite("entries", "Entries", false, mandatoryString("name")));

            assertEquals("Field 'testSection -> testGroup -> Entries' is invalid. Expected an object of its subfields, found '[{name=a}]'",
                    rejection("{\"entries\": [[{\"name\": \"a\"}]]}"));
            assertNull(validate("{\"entries\": [[], [\" \"], {}]}").get("entries"));
        }

        @Test
        void plainValueInPlaceOfANestedEntryIsRejectedWithItsPath() {
            stubModel(composite("affiliations", "Affiliations", false,
                    composite("identifier", "Identifier", false, mandatoryString("id"))));

            assertEquals("Field 'testSection -> testGroup -> Affiliations -> Identifier' is invalid. Expected an object of its subfields, found 'ror'",
                    rejection("{\"affiliations\": [{\"identifier\": \"ror\"}]}"));
        }

        @Test
        void optionalListNestedInAFilledEntryFollowsTheSameRule() {
            UiField roles = composite("roles", "Roles", false, mandatoryString("role"),
                    buildField("note", FieldType.string, new TextProperties()));
            stubModel(composite("people", "People", false, mandatoryString("name"), roles));

            assertEquals("Mandatory field 'testSection -> testGroup -> People -> Roles -> role' is empty.",
                    rejection("{\"people\": [{\"name\": \"Jane\", \"roles\": [{\"note\": \"lead\"}]}]}"));
            assertEquals("Mandatory field 'testSection -> testGroup -> People -> name' is empty.",
                    rejection("{\"people\": [{\"roles\": [{\"role\": \"pi\"}]}]}"));
            Map<?, ?> person = (Map<?, ?>) ((List<?>) validate("""
                    {"people": [{"name": "Jane", "roles": [{}, {"note": " "}]}]}""").get("people")).getFirst();
            assertNull(person.get("roles"));
        }

        @Test
        void providedFalseFillsAnEntryButAnAbsentFieldDoesNot() {
            stubModel(composite("entries", "Entries", false, mandatoryString("name"),
                    buildField("active", FieldType.bool, new CustomProperties())));

            assertEquals("Mandatory field 'testSection -> testGroup -> Entries -> name' is empty.",
                    rejection("{\"entries\": [{\"active\": false}]}"));
            assertNull(validate("{\"entries\": [{}]}").get("entries"));
            assertNull(validate("{\"entries\": [{\"active\": null}]}").get("entries"));
        }

        @Test
        void nestedCompositeHoldingOnlyFalseFillsTheEntry() {
            stubModel(composite("entries", "Entries", false, mandatoryString("name"),
                    composite("flags", "Flags", false, buildField("active", FieldType.bool, new CustomProperties()))));

            assertEquals("Mandatory field 'testSection -> testGroup -> Entries -> name' is empty.",
                    rejection("{\"entries\": [{\"flags\": {\"active\": false}}]}"));
        }

        @Test
        void keysThatAreNotSubfieldsDoNotFillAnEntry() {
            stubModel(composite("entries", "Entries", false, mandatoryString("name"),
                    composite("inner", "Inner", false, mandatoryString("id"))));

            assertNull(validate("{\"entries\": [{\"_uiKey\": \"x\"}]}").get("entries"));
            assertNull(validate("{\"entries\": [{\"inner\": {\"_uiKey\": \"x\"}}]}").get("entries"));
        }

        @Test
        void longPlainValueIsCutInTheMessage() {
            stubModel(composite("contact", "Contact", false, mandatoryString("name")));
            String value = "a".repeat(300);

            assertEquals("Field 'testSection -> testGroup -> Contact' is invalid. Expected an object of its subfields, found '"
                    + "a".repeat(100) + "...'", rejection("{\"contact\": \"" + value + "\"}"));
        }

        @Test
        void mandatoryFalseInAFilledEntryIsAValue() {
            UiField accepted = buildField("accepted", FieldType.bool, new CustomProperties());
            accepted.getForm().setMandatory(true);
            stubModel(composite("entries", "Entries", false, mandatoryString("name"), accepted));

            assertDoesNotThrow(() -> validate("{\"entries\": [{\"name\": \"a\", \"accepted\": false}]}"));
        }

        @Test
        void nullEntriesAreRemoved() {
            scientificDomains(false);
            assertNull(validate("{\"scientificDomains\": [null]}").get("scientificDomains"));

            scientificDomains(true);
            assertEquals("Mandatory field 'testSection -> testGroup -> Scientific Domains' is empty.",
                    rejection("{\"scientificDomains\": [null]}"));
        }
    }

    @Nested
    class SameOrigin {

        @Test
        void comparesSchemeHostAndEffectivePort() {
            assertTrue(ModelResponseValidator.isSameOrigin(URI.create("https://Vocab.example.org/a"), URI.create("https://vocab.example.org:443/b")));
            assertFalse(ModelResponseValidator.isSameOrigin(URI.create("https://vocab.example.org/a"), URI.create("http://vocab.example.org/a")));
            assertFalse(ModelResponseValidator.isSameOrigin(URI.create("http://localhost:8080/a"), URI.create("http://localhost:9090/a")));
            assertFalse(ModelResponseValidator.isSameOrigin(URI.create("https://vocab.example.org/a"), URI.create("https://169.254.169.254/a")));
        }
    }

    @Nested
    class UrlAddressGuard {

        @Test
        void urlPointingToNonPublicAddressIsRejectedWithoutBeingFetched() {
            CatalogueLibProperties properties = new CatalogueLibProperties();
            properties.getModel().getValidation().setBaseUrl("http://localhost:8080");
            ModelResponseValidator guarded = new ModelResponseValidator(modelService, properties, objectMapper);
            UiField field = new UiField();
            field.setName("webpage");

            for (String url : List.of("http://127.0.0.1:8080/admin", "http://169.254.169.254/latest/meta-data/",
                    "http://[::1]/", "http://10.0.0.1/")) {
                ValidationException e = assertThrows(ValidationException.class, () -> guarded.validateUrl(field, url));
                assertTrue(e.getMessage().contains("not allowed"), e.getMessage());
            }
        }

        @Test
        void privateAddressReachedAfterThePreRequestCheckIsRejectedWithoutBeingFetched() throws Exception {
            AtomicInteger requests = new AtomicInteger();
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                requests.incrementAndGet();
                exchange.sendResponseHeaders(200, -1);
                exchange.close();
            });
            server.start();
            try {
                CatalogueLibProperties properties = new CatalogueLibProperties();
                properties.getModel().getValidation().setBaseUrl("http://localhost:8080");
                // The pre-request check passes, as it would for a host that resolved to a public address when
                // checked and to a private one when connected to (DNS rebinding).
                PublicAddressGuard passingPreRequestCheck = new PublicAddressGuard(false) {
                    @Override
                    public void checkWithoutResolving(URI uri) {
                        // the connect-time check still applies
                    }
                };
                ModelResponseValidator guarded =
                        new ModelResponseValidator(modelService, properties, objectMapper, passingPreRequestCheck);
                UiField field = new UiField();
                field.setName("webpage");

                ValidationException e = assertThrows(ValidationException.class, () -> guarded.validateUrl(field,
                        "http://127.0.0.1:" + server.getAddress().getPort() + "/"));

                assertTrue(e.getMessage().contains("not allowed"), e.getMessage());
                assertEquals(0, requests.get());
            } finally {
                server.stop(0);
            }
        }

        @Test
        void nonHttpUrlIsRejectedEvenWhenPrivateAddressesAreAllowed() {
            UiField field = new UiField();
            field.setName("webpage");

            assertThrows(ValidationException.class, () -> validator.validateUrl(field, "file:///etc/passwd"));
        }
    }

    // -------------------------------------------------------------------------
    // Strict URL checks and unavailable vocabularies, against a local HTTP server
    // -------------------------------------------------------------------------

    private static HttpServer startServer(HttpHandler handler) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", handler);
        server.start();
        return server;
    }

    private static HttpHandler status(int code) {
        return exchange -> {
            exchange.sendResponseHeaders(code, -1);
            exchange.close();
        };
    }

    private static String url(HttpServer server, String path) {
        return "http://127.0.0.1:" + server.getAddress().getPort() + path;
    }

    private static int closedPort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return socket.getLocalPort();
        }
    }

    /** A validator with real HTTP clients, allowed to reach the local test server. */
    private ModelResponseValidator realValidator(Consumer<CatalogueLibProperties> customizer) {
        return realValidator(customizer, null);
    }

    private ModelResponseValidator realValidator(Consumer<CatalogueLibProperties> customizer, PublicAddressGuard guard) {
        return realValidator(customizer, guard, UnaryOperator.identity());
    }

    private ModelResponseValidator realValidator(Consumer<CatalogueLibProperties> customizer, PublicAddressGuard guard,
                                                 UnaryOperator<HttpClient> urlClientCustomizer) {
        CatalogueLibProperties properties = new CatalogueLibProperties();
        properties.getModel().getValidation().setBaseUrl("http://localhost:8080");
        properties.getModel().getValidation().setAllowPrivateAddresses(guard == null);
        properties.getModel().getValidation().getUrl().setConnectTimeout(Duration.ofMillis(500));
        properties.getModel().getValidation().getUrl().setResponseTimeout(Duration.ofMillis(500));
        customizer.accept(properties);
        PublicAddressGuard urlGuard = guard != null ? guard
                : new PublicAddressGuard(properties.getModel().getValidation().isAllowPrivateAddresses());
        return new ModelResponseValidator(modelService, properties, objectMapper, urlGuard, urlClientCustomizer);
    }

    private interface HostAnswer {
        InetAddress resolve(String host) throws Exception;
    }

    /** URL checks resolve every host name with {@code answer}, after {@code delay}. */
    private static UnaryOperator<HttpClient> resolving(Duration delay, HostAnswer answer) {
        AddressResolverGroup<InetSocketAddress> group = new AddressResolverGroup<>() {
            @Override
            protected AddressResolver<InetSocketAddress> newResolver(EventExecutor executor) {
                return new InetNameResolver(executor) {
                    @Override
                    protected void doResolve(String host, Promise<InetAddress> promise) {
                        executor.schedule(() -> {
                            try {
                                promise.setSuccess(answer.resolve(host));
                            } catch (Exception e) {
                                promise.setFailure(e);
                            }
                        }, delay.toMillis(), TimeUnit.MILLISECONDS);
                    }

                    @Override
                    protected void doResolveAll(String host, Promise<List<InetAddress>> promise) {
                        executor.schedule(() -> {
                            try {
                                promise.setSuccess(List.of(answer.resolve(host)));
                            } catch (Exception e) {
                                promise.setFailure(e);
                            }
                        }, delay.toMillis(), TimeUnit.MILLISECONDS);
                    }
                }.asAddressResolver();
            }
        };
        return client -> client.resolver(group);
    }

    private static UnaryOperator<HttpClient> resolving(HostAnswer answer) {
        return resolving(Duration.ZERO, answer);
    }

    private static UnknownHostException dnsTimeout(String host) {
        UnknownHostException unknownHost = new UnknownHostException(host);
        unknownHost.initCause(new DnsNameResolverTimeoutException(new InetSocketAddress("127.0.0.1", 53),
                new DefaultDnsQuestion(host, DnsRecordType.A), "query timed out"));
        return unknownHost;
    }

    private static Consumer<CatalogueLibProperties> onUnavailable(CatalogueLibProperties.OnUnavailable policy) {
        return properties -> {
            properties.getModel().getValidation().getUrl().setOnUnavailable(policy);
            properties.getModel().getValidation().getVocabulary().setOnUnavailable(policy);
        };
    }

    private UiField strictUrlField(String name) {
        UrlProperties urlProperties = new UrlProperties();
        urlProperties.setStrictValidation(true);
        return buildField(name, FieldType.url, urlProperties);
    }

    private static LinkedHashMap<String, Object> resource(Map<String, Object> values) {
        return new LinkedHashMap<>(values);
    }

    @Nested
    class StrictUrlChecks {

        private final UiField field = strictUrlField("webpage");

        @Test
        void successIsAccepted() throws Exception {
            HttpServer server = startServer(status(200));
            try {
                realValidator(p -> {}).validateUrl(field, url(server, "/ok"));
            } finally {
                server.stop(0);
            }
        }

        @Test
        void clientErrorIsRejectedWithItsStatus() throws Exception {
            HttpServer server = startServer(exchange -> status(exchange.getRequestURI().getPath().equals("/gone") ? 404 : 403).handle(exchange));
            try {
                ModelResponseValidator validator = realValidator(onUnavailable(CatalogueLibProperties.OnUnavailable.ACCEPT));
                for (int code : List.of(404, 403)) {
                    String url = url(server, code == 404 ? "/gone" : "/forbidden");
                    ValidationException e = assertThrows(ValidationException.class, () -> validator.validateUrl(field, url));
                    assertEquals(List.of(new ValidationException.InvalidUrl("webpage", url, ValidationException.Reason.STATUS, code)),
                            e.getInvalidUrls());
                }
            } finally {
                server.stop(0);
            }
        }

        @Test
        void headRejectedFallsBackToGetForTheFirstByte() throws Exception {
            List<String> ranges = new CopyOnWriteArrayList<>();
            HttpServer server = startServer(exchange -> {
                if (exchange.getRequestMethod().equals("HEAD")) {
                    status(405).handle(exchange);
                } else {
                    ranges.add(exchange.getRequestHeaders().getFirst("Range"));
                    status(206).handle(exchange);
                }
            });
            try {
                realValidator(p -> {}).validateUrl(field, url(server, "/no-head"));
                assertEquals(List.of("bytes=0-0"), ranges);
            } finally {
                server.stop(0);
            }
        }

        @Test
        void headErrorFallsBackToGet() throws Exception {
            HttpServer server = startServer(exchange -> {
                int headStatus = Integer.parseInt(exchange.getRequestURI().getPath().substring(1));
                status(exchange.getRequestMethod().equals("HEAD") ? headStatus : 200).handle(exchange);
            });
            try {
                ModelResponseValidator validator = realValidator(onUnavailable(CatalogueLibProperties.OnUnavailable.REJECT));
                for (String headStatus : List.of("501", "404", "403", "400")) {
                    assertDoesNotThrow(() -> validator.validateUrl(field, url(server, "/" + headStatus)), headStatus);
                }
            } finally {
                server.stop(0);
            }
        }

        @Test
        void throttledHeadIsNotRetriedWithGet() throws Exception {
            List<String> methods = new CopyOnWriteArrayList<>();
            HttpServer server = startServer(exchange -> {
                methods.add(exchange.getRequestMethod());
                status(429).handle(exchange);
            });
            try {
                ValidationException e = assertThrows(ValidationException.class,
                        () -> realValidator(p -> {}).validateUrl(field, url(server, "/busy")));
                assertEquals(ValidationException.Reason.UNAVAILABLE, e.getInvalidUrls().getFirst().reason());
                assertEquals(List.of("HEAD"), methods);
            } finally {
                server.stop(0);
            }
        }

        @Test
        void getFallbackClosesTheConnectionWithoutReadingTheBody() throws Exception {
            CompletableFuture<IOException> writeFailure = new CompletableFuture<>();
            HttpServer server = startServer(exchange -> {
                if (exchange.getRequestMethod().equals("HEAD")) {
                    status(405).handle(exchange);
                    return;
                }
                // ignores the range and streams an endless body
                exchange.sendResponseHeaders(200, 0);
                byte[] chunk = new byte[64 * 1024];
                try (var body = exchange.getResponseBody()) {
                    while (true) {
                        body.write(chunk);
                    }
                } catch (IOException e) {
                    writeFailure.complete(e);
                }
            });
            try {
                ModelResponseValidator validator = realValidator(p -> {
                    p.getModel().getValidation().getUrl().setResponseTimeout(Duration.ofSeconds(5));
                    p.getModel().getValidation().getUrl().setTotalTimeout(Duration.ofSeconds(3));
                });
                long start = System.nanoTime();
                validator.validateUrl(field, url(server, "/large-file"));

                assertTrue(Duration.ofNanos(System.nanoTime() - start).toMillis() < 2000);
                assertNotNull(writeFailure.get(5, TimeUnit.SECONDS));
            } finally {
                server.stop(0);
            }
        }

        @Test
        void requestsCarryTheConfiguredUserAgent() throws Exception {
            List<String> userAgents = new CopyOnWriteArrayList<>();
            HttpServer server = startServer(exchange -> {
                userAgents.add(exchange.getRequestHeaders().getFirst("User-Agent"));
                status(200).handle(exchange);
            });
            try {
                realValidator(p -> {}).validateUrl(field, url(server, "/default"));
                realValidator(p -> p.getModel().getValidation().getUrl().setUserAgent("ExampleChecker/1.0"))
                        .validateUrl(field, url(server, "/custom"));
                assertEquals(List.of("Mozilla/5.0 (compatible; CatalogueLinkChecker)", "ExampleChecker/1.0"), userAgents);
            } finally {
                server.stop(0);
            }
        }

        @Test
        void unavailableStatusFollowsThePolicy() throws Exception {
            HttpServer server = startServer(exchange -> status(Integer.parseInt(exchange.getRequestURI().getPath().substring(1))).handle(exchange));
            try {
                ModelResponseValidator rejecting = realValidator(onUnavailable(CatalogueLibProperties.OnUnavailable.REJECT));
                ModelResponseValidator accepting = realValidator(onUnavailable(CatalogueLibProperties.OnUnavailable.ACCEPT));
                for (String code : List.of("503", "500", "429", "408")) {
                    String url = url(server, "/" + code);
                    ValidationException e = assertThrows(ValidationException.class, () -> rejecting.validateUrl(field, url));
                    assertEquals(ValidationException.Reason.UNAVAILABLE, e.getInvalidUrls().getFirst().reason());
                    assertDoesNotThrow(() -> accepting.validateUrl(field, url));
                }
            } finally {
                server.stop(0);
            }
        }

        @Test
        void responseTimeoutFollowsThePolicy() throws Exception {
            HttpServer server = startServer(exchange -> {
                sleep(2000);
                status(200).handle(exchange);
            });
            try {
                String url = url(server, "/slow");
                assertThrows(ValidationException.class,
                        () -> realValidator(onUnavailable(CatalogueLibProperties.OnUnavailable.REJECT)).validateUrl(field, url));
                assertDoesNotThrow(
                        () -> realValidator(onUnavailable(CatalogueLibProperties.OnUnavailable.ACCEPT)).validateUrl(field, url));
            } finally {
                server.stop(0);
            }
        }

        @Test
        void refusedConnectionFollowsThePolicy() throws Exception {
            String url = "http://127.0.0.1:" + closedPort() + "/";
            ValidationException e = assertThrows(ValidationException.class,
                    () -> realValidator(onUnavailable(CatalogueLibProperties.OnUnavailable.REJECT)).validateUrl(field, url));
            assertEquals(ValidationException.Reason.UNAVAILABLE, e.getInvalidUrls().getFirst().reason());
            assertDoesNotThrow(
                    () -> realValidator(onUnavailable(CatalogueLibProperties.OnUnavailable.ACCEPT)).validateUrl(field, url));
        }

        @Test
        void redirectsBeyondTheLimitAreRejected() throws Exception {
            AtomicInteger requests = new AtomicInteger();
            HttpServer server = startServer(exchange -> {
                int hop = requests.getAndIncrement();
                exchange.getResponseHeaders().add("Location", "/hop" + (hop + 1));
                status(302).handle(exchange);
            });
            try {
                ModelResponseValidator validator = realValidator(p -> p.getModel().getValidation().getUrl().setMaxRedirects(2));
                ValidationException e = assertThrows(ValidationException.class,
                        () -> validator.validateUrl(field, url(server, "/hop0")));
                assertEquals(ValidationException.Reason.STATUS, e.getInvalidUrls().getFirst().reason());
                assertEquals(3, requests.get());
            } finally {
                server.stop(0);
            }
        }

        @Test
        void allUrlsOfASubmissionAreReportedInFieldOrder() throws Exception {
            HttpServer server = startServer(exchange -> status(exchange.getRequestURI().getPath().equals("/ok") ? 200 : 404).handle(exchange));
            try {
                stubModel(strictUrlField("first"), strictUrlField("second"), strictUrlField("third"));
                ModelResponseValidator validator = realValidator(p -> {});
                ValidationException e = assertThrows(ValidationException.class, () -> validator.validate(resource(Map.of(
                        "first", url(server, "/missing-1"), "second", url(server, "/ok"), "third", url(server, "/missing-2"))),
                        "test-model"));

                assertEquals(List.of("first", "third"), e.getInvalidUrls().stream().map(ValidationException.InvalidUrl::field).toList());
                assertTrue(e.getMessage().startsWith("2 URLs failed validation"), e.getMessage());
            } finally {
                server.stop(0);
            }
        }

        @Test
        void sameUrlInSeveralFieldsIsCheckedOnce() throws Exception {
            AtomicInteger requests = new AtomicInteger();
            HttpServer server = startServer(exchange -> {
                requests.incrementAndGet();
                status(200).handle(exchange);
            });
            try {
                stubModel(strictUrlField("first"), strictUrlField("second"));
                String url = url(server, "/shared");
                realValidator(p -> {}).validate(resource(Map.of("first", url, "second", url)), "test-model");
                assertEquals(1, requests.get());
            } finally {
                server.stop(0);
            }
        }

        @Test
        void urlsAreCheckedConcurrently() throws Exception {
            HttpServer server = startServer(exchange -> {
                sleep(300);
                status(200).handle(exchange);
            });
            try {
                stubModel(strictUrlField("a"), strictUrlField("b"), strictUrlField("c"), strictUrlField("d"));
                ModelResponseValidator validator = realValidator(p -> p.getModel().getValidation().getUrl().setResponseTimeout(Duration.ofSeconds(5)));
                long start = System.nanoTime();
                validator.validate(resource(Map.of("a", url(server, "/a"), "b", url(server, "/b"),
                        "c", url(server, "/c"), "d", url(server, "/d"))), "test-model");
                assertTrue(Duration.ofNanos(System.nanoTime() - start).toMillis() < 1000);
            } finally {
                server.stop(0);
            }
        }

        @Test
        void urlsUncheckedWithinTheTotalTimeoutAlwaysFail() throws Exception {
            HttpServer server = startServer(exchange -> {
                sleep(2000);
                status(200).handle(exchange);
            });
            try {
                stubModel(strictUrlField("first"));
                Consumer<CatalogueLibProperties> slowChecks = p -> {
                    p.getModel().getValidation().getUrl().setResponseTimeout(Duration.ofSeconds(5));
                    p.getModel().getValidation().getUrl().setTotalTimeout(Duration.ofMillis(200));
                };
                LinkedHashMap<String, Object> resource = resource(Map.of("first", url(server, "/slow")));

                for (CatalogueLibProperties.OnUnavailable policy : CatalogueLibProperties.OnUnavailable.values()) {
                    ValidationException e = assertThrows(ValidationException.class,
                            () -> realValidator(slowChecks.andThen(onUnavailable(policy))).validate(resource, "test-model"));
                    assertEquals(ValidationException.Reason.TIMEOUT, e.getInvalidUrls().getFirst().reason(), policy.name());
                }
            } finally {
                server.stop(0);
            }
        }

        @Test
        void tlsFailureIsAnErrorUnderEitherPolicy() throws Exception {
            HttpServer server = startServer(status(200));
            try {
                // the server speaks plain HTTP, so the TLS handshake fails
                String url = "https://127.0.0.1:" + server.getAddress().getPort() + "/";
                for (CatalogueLibProperties.OnUnavailable policy : CatalogueLibProperties.OnUnavailable.values()) {
                    ValidationException e = assertThrows(ValidationException.class,
                            () -> realValidator(onUnavailable(policy)).validateUrl(field, url));
                    assertEquals(ValidationException.Reason.ERROR, e.getInvalidUrls().getFirst().reason(), policy.name());
                }
            } finally {
                server.stop(0);
            }
        }

        @Test
        void connectionClosedWithoutAnAnswerFollowsThePolicy() throws Exception {
            try (ServerSocket socket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
                Thread.ofVirtual().start(() -> {
                    while (!socket.isClosed()) {
                        try {
                            socket.accept().close();
                        } catch (IOException e) {
                            return;
                        }
                    }
                });
                String url = "http://127.0.0.1:" + socket.getLocalPort() + "/";
                ValidationException e = assertThrows(ValidationException.class,
                        () -> realValidator(onUnavailable(CatalogueLibProperties.OnUnavailable.REJECT)).validateUrl(field, url));
                assertEquals(ValidationException.Reason.UNAVAILABLE, e.getInvalidUrls().getFirst().reason());
                assertDoesNotThrow(
                        () -> realValidator(onUnavailable(CatalogueLibProperties.OnUnavailable.ACCEPT)).validateUrl(field, url));
            }
        }

        @Test
        void connectionResetFollowsThePolicy() throws Exception {
            try (ServerSocket socket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
                Thread.ofVirtual().start(() -> {
                    while (!socket.isClosed()) {
                        try {
                            Socket connection = socket.accept();
                            // reads the request line, then resets the connection instead of answering
                            connection.getInputStream().read(new byte[64]);
                            connection.setSoLinger(true, 0);
                            connection.close();
                        } catch (IOException e) {
                            return;
                        }
                    }
                });
                String url = "http://127.0.0.1:" + socket.getLocalPort() + "/";
                ValidationException e = assertThrows(ValidationException.class,
                        () -> realValidator(onUnavailable(CatalogueLibProperties.OnUnavailable.REJECT)).validateUrl(field, url));
                assertEquals(ValidationException.Reason.UNAVAILABLE, e.getInvalidUrls().getFirst().reason());
                assertDoesNotThrow(
                        () -> realValidator(onUnavailable(CatalogueLibProperties.OnUnavailable.ACCEPT)).validateUrl(field, url));
            }
        }

        @Test
        void resolvingHostsCountsTowardsTheTotalTimeout() {
            stubModel(strictUrlField("first"), strictUrlField("second"));
            ModelResponseValidator validator = realValidator(onUnavailable(CatalogueLibProperties.OnUnavailable.ACCEPT)
                            .andThen(p -> p.getModel().getValidation().getUrl().setTotalTimeout(Duration.ofMillis(300))),
                    null, resolving(Duration.ofSeconds(2), host -> InetAddress.getLoopbackAddress()));

            long start = System.nanoTime();
            ValidationException e = assertThrows(ValidationException.class, () -> validator.validate(resource(Map.of(
                    "first", "https://one.example.org/", "second", "https://two.example.org/")), "test-model"));

            assertTrue(Duration.ofNanos(System.nanoTime() - start).toMillis() < 1500);
            assertEquals(List.of(ValidationException.Reason.TIMEOUT, ValidationException.Reason.TIMEOUT),
                    e.getInvalidUrls().stream().map(ValidationException.InvalidUrl::reason).toList());
        }

        @Test
        void unknownHostIsRejectedUnderEitherPolicy() {
            String url = "https://no-such-host.example.org/";
            UnaryOperator<HttpClient> nxdomain = resolving(host -> {
                throw new UnknownHostException(host);
            });
            for (CatalogueLibProperties.OnUnavailable policy : CatalogueLibProperties.OnUnavailable.values()) {
                ValidationException e = assertThrows(ValidationException.class,
                        () -> realValidator(onUnavailable(policy), new PublicAddressGuard(false), nxdomain).validateUrl(field, url));
                assertEquals(List.of(new ValidationException.InvalidUrl("webpage", url, ValidationException.Reason.UNKNOWN_HOST, null)),
                        e.getInvalidUrls(), policy.name());
            }
        }

        @Test
        void dnsTimeoutFollowsThePolicy() {
            String url = "https://slow-dns.example.org/";
            UnaryOperator<HttpClient> timingOut = resolving(host -> {
                throw dnsTimeout(host);
            });
            ValidationException e = assertThrows(ValidationException.class,
                    () -> realValidator(onUnavailable(CatalogueLibProperties.OnUnavailable.REJECT), new PublicAddressGuard(false), timingOut)
                            .validateUrl(field, url));
            assertEquals(ValidationException.Reason.UNAVAILABLE, e.getInvalidUrls().getFirst().reason());
            assertDoesNotThrow(() -> realValidator(onUnavailable(CatalogueLibProperties.OnUnavailable.ACCEPT), new PublicAddressGuard(false), timingOut)
                    .validateUrl(field, url));
        }
    }

    @Nested
    class BlockedUrlsUnderLenientPolicy {

        private final UiField field = strictUrlField("webpage");

        @Test
        void nonPublicAddressIsRejectedBeforeTheRequest() {
            ModelResponseValidator validator = realValidator(onUnavailable(CatalogueLibProperties.OnUnavailable.ACCEPT),
                    new PublicAddressGuard(false));
            ValidationException e = assertThrows(ValidationException.class,
                    () -> validator.validateUrl(field, "http://169.254.169.254/latest/meta-data/"));
            assertEquals(ValidationException.Reason.NOT_ALLOWED, e.getInvalidUrls().getFirst().reason());
        }

        @Test
        void nonPublicAddressReachedAtConnectTimeIsRejected() throws Exception {
            AtomicInteger requests = new AtomicInteger();
            HttpServer server = startServer(exchange -> {
                requests.incrementAndGet();
                status(200).handle(exchange);
            });
            try {
                PublicAddressGuard passingPreRequestCheck = new PublicAddressGuard(false) {
                    @Override
                    public void checkWithoutResolving(URI uri) {
                        // the connect-time check still applies
                    }
                };
                stubModel(field);
                ModelResponseValidator validator = realValidator(
                        onUnavailable(CatalogueLibProperties.OnUnavailable.ACCEPT), passingPreRequestCheck);

                ValidationException e = assertThrows(ValidationException.class,
                        () -> validator.validate(resource("webpage", url(server, "/")), "test-model"));
                assertEquals(ValidationException.Reason.NOT_ALLOWED, e.getInvalidUrls().getFirst().reason());
                assertTrue(e.getMessage().contains("not allowed"), e.getMessage());
                assertEquals(0, requests.get());
            } finally {
                server.stop(0);
            }
        }

        @Test
        void hostNameResolvingToANonPublicAddressIsRejectedWithoutBeingFetched() throws Exception {
            AtomicInteger requests = new AtomicInteger();
            HttpServer server = startServer(exchange -> {
                requests.incrementAndGet();
                status(200).handle(exchange);
            });
            try {
                String url = "http://internal.example.org:" + server.getAddress().getPort() + "/";
                ModelResponseValidator validator = realValidator(onUnavailable(CatalogueLibProperties.OnUnavailable.ACCEPT),
                        new PublicAddressGuard(false), resolving(host -> InetAddress.getLoopbackAddress()));

                ValidationException e = assertThrows(ValidationException.class, () -> validator.validateUrl(field, url));
                assertEquals(ValidationException.Reason.NOT_ALLOWED, e.getInvalidUrls().getFirst().reason());
                assertEquals(0, requests.get());
            } finally {
                server.stop(0);
            }
        }

        @Test
        void redirectToARefusedAddressIsNotFollowed() throws Exception {
            AtomicInteger targetRequests = new AtomicInteger();
            HttpServer target = startServer(exchange -> {
                targetRequests.incrementAndGet();
                status(200).handle(exchange);
            });
            String targetUrl = url(target, "/internal");
            HttpServer origin = startServer(exchange -> {
                exchange.getResponseHeaders().add("Location", targetUrl);
                status(302).handle(exchange);
            });
            try {
                String originUrl = url(origin, "/");
                // allows the origin and refuses the redirect target; connections aren't address-checked, so only
                // the redirect check stands between the two
                PublicAddressGuard originOnly = new PublicAddressGuard(true) {
                    @Override
                    public void checkWithoutResolving(URI uri) {
                        if (!uri.toString().equals(originUrl)) {
                            throw new BlockedUrlException("URL points to a non-public address: " + uri);
                        }
                    }
                };
                ModelResponseValidator validator = realValidator(
                        onUnavailable(CatalogueLibProperties.OnUnavailable.ACCEPT), originOnly);

                ValidationException e = assertThrows(ValidationException.class, () -> validator.validateUrl(field, originUrl));
                assertEquals(ValidationException.Reason.STATUS, e.getInvalidUrls().getFirst().reason());
                assertEquals(0, targetRequests.get());
            } finally {
                origin.stop(0);
                target.stop(0);
            }
        }
    }

    @Nested
    class UnavailableVocabulary {

        private UiField vocabularyField(String url) {
            VocabularyProperties vocabulary = new VocabularyProperties();
            vocabulary.setUrl(URI.create(url));
            return buildField("domain", FieldType.vocabulary, vocabulary);
        }

        @Test
        void absoluteVocabularyUnavailableFollowsThePolicy() throws Exception {
            HttpServer server = startServer(status(503));
            try {
                stubModel(vocabularyField(url(server, "/vocabularies/domains")));
                assertThrows(ValidationException.class, () -> realValidator(onUnavailable(CatalogueLibProperties.OnUnavailable.REJECT))
                        .validate(resource("domain", "physics"), "test-model"));
                assertDoesNotThrow(() -> realValidator(onUnavailable(CatalogueLibProperties.OnUnavailable.ACCEPT))
                        .validate(resource("domain", "physics"), "test-model"));
            } finally {
                server.stop(0);
            }
        }

        @Test
        void unreachableAbsoluteVocabularyFollowsThePolicy() throws Exception {
            stubModel(vocabularyField("http://127.0.0.1:" + closedPort() + "/vocabularies/domains"));
            assertThrows(ValidationException.class, () -> realValidator(onUnavailable(CatalogueLibProperties.OnUnavailable.REJECT))
                    .validate(resource("domain", "physics"), "test-model"));
            assertDoesNotThrow(() -> realValidator(onUnavailable(CatalogueLibProperties.OnUnavailable.ACCEPT))
                    .validate(resource("domain", "physics"), "test-model"));
        }

        @Test
        void unknownValueIsRejectedEvenUnderTheLenientPolicy() throws Exception {
            HttpServer server = startServer(status(404));
            try {
                stubModel(vocabularyField(url(server, "/vocabularies/domains")));
                assertThrows(ValidationException.class, () -> realValidator(onUnavailable(CatalogueLibProperties.OnUnavailable.ACCEPT))
                        .validate(resource("domain", "no-such-domain"), "test-model"));
            } finally {
                server.stop(0);
            }
        }

        @Test
        void vocabularyResolvedAgainstTheBaseUrlIsAlwaysRejectedWhenUnavailable() throws Exception {
            HttpServer server = startServer(status(503));
            try {
                stubModel(vocabularyField("/vocabularies/domains"));
                ModelResponseValidator validator = realValidator(onUnavailable(CatalogueLibProperties.OnUnavailable.ACCEPT)
                        .andThen(p -> p.getModel().getValidation().setBaseUrl(url(server, ""))));
                assertThrows(ValidationException.class, () -> validator.validate(resource("domain", "physics"), "test-model"));
            } finally {
                server.stop(0);
            }
        }

        @Test
        void submittedValueIsSentEncodedAndNeverDecoded() throws Exception {
            List<String> rawPaths = new CopyOnWriteArrayList<>();
            HttpServer server = startServer(exchange -> {
                rawPaths.add(exchange.getRequestURI().getRawPath());
                status(200).handle(exchange);
            });
            try {
                stubModel(vocabularyField(url(server, "/vocabularies/domains")));
                realValidator(onUnavailable(CatalogueLibProperties.OnUnavailable.ACCEPT))
                        .validate(resource("domain", "a%2F..%2Fadmin"), "test-model");
                assertEquals(List.of("/vocabularies/domains/a%252F..%252Fadmin"), rawPaths);
            } finally {
                server.stop(0);
            }
        }
    }

    @Nested
    class FailureClassification {

        private final URI uri = URI.create("https://vocab.example.org/domains/physics");

        private WebClientRequestException requestFailure(Throwable cause) {
            return new WebClientRequestException(cause, HttpMethod.GET, uri, new HttpHeaders());
        }

        @Test
        void unknownHostIsNotUnavailable() {
            WebClientRequestException e = requestFailure(new UnknownHostException("vocab.example.org"));
            assertTrue(ModelResponseValidator.isUnknownHost(e));
            assertFalse(ModelResponseValidator.isUnavailable(e));
        }

        @Test
        void dnsTimeoutIsUnavailable() {
            WebClientRequestException e = requestFailure(dnsTimeout("vocab.example.org"));
            assertFalse(ModelResponseValidator.isUnknownHost(e));
            assertTrue(ModelResponseValidator.isUnavailable(e));
        }

        @Test
        void refusedConnectionIsUnavailable() {
            assertTrue(ModelResponseValidator.isUnavailable(requestFailure(new ConnectException("Connection refused"))));
        }

        @Test
        void timeoutsAndClosedConnectionsAreUnavailable() {
            assertTrue(ModelResponseValidator.isUnavailable(requestFailure(ReadTimeoutException.INSTANCE)));
            assertTrue(ModelResponseValidator.isUnavailable(requestFailure(new SocketException("Connection reset"))));
            assertTrue(ModelResponseValidator.isUnavailable(requestFailure(PrematureCloseException.TEST_EXCEPTION)));
            assertTrue(ModelResponseValidator.isUnavailable(
                    requestFailure(new SslHandshakeTimeoutException("handshake timed out after 3000ms"))));
        }

        @Test
        void connectionResetReportedByTheNativeTransportIsUnavailable() {
            // how the epoll transport reports a reset: a plain IOException identified only by its message
            assertTrue(ModelResponseValidator.isUnavailable(requestFailure(
                    new IOException("recvAddress(..) failed with error(-104): Connection reset by peer"))));
            assertTrue(ModelResponseValidator.isUnavailable(requestFailure(
                    new IOException("writevAddresses(..) failed with error(-32): Broken pipe"))));
            assertFalse(ModelResponseValidator.isUnavailable(requestFailure(new IOException())));
            assertFalse(ModelResponseValidator.isUnavailable(requestFailure(new IOException("Stream closed"))));
        }

        @Test
        void tlsAndProtocolFailuresAreNotUnavailable() {
            assertFalse(ModelResponseValidator.isUnavailable(
                    requestFailure(new SSLHandshakeException("PKIX path building failed"))));
            assertFalse(ModelResponseValidator.isUnavailable(requestFailure(new DecoderException("invalid version format"))));
            assertFalse(ModelResponseValidator.isUnavailable(
                    requestFailure(new IllegalStateException("Pending acquire queue has reached its maximum size"))));
        }

        @Test
        void refusalByTheAddressGuardIsNotUnavailable() {
            assertFalse(ModelResponseValidator.isUnavailable(
                    requestFailure(new BlockedUrlException("URL points to a non-public address"))));
        }

        @Test
        void unknownVocabularyHostIsRejectedUnderTheLenientPolicy() {
            VocabularyProperties vocabulary = new VocabularyProperties();
            vocabulary.setUrl(URI.create("https://vocab.example.org/domains"));
            stubModel(buildField("domain", FieldType.vocabulary, vocabulary));
            ModelResponseValidator validator = realValidator(onUnavailable(CatalogueLibProperties.OnUnavailable.ACCEPT));
            WebClient failingClient = mock(WebClient.class, RETURNS_DEEP_STUBS);
            WebClient.RequestHeadersSpec<?> spec = failingClient.get().uri(any(URI.class));
            doReturn(Mono.error(requestFailure(new UnknownHostException("vocab.example.org"))))
                    .when(spec).exchangeToMono(any());
            ReflectionTestUtils.setField(validator, "vocabularyClient", failingClient);

            assertThrows(ValidationException.class, () -> validator.validate(resource("domain", "physics"), "test-model"));
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
