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

package gr.uoa.di.madgik.catalogue.config;

import gr.uoa.di.madgik.catalogue.domain.Model;
import jakarta.validation.Constraint;
import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;
import jakarta.validation.Payload;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.http.HttpHeaders;
import org.springframework.util.unit.DataSize;
import org.springframework.validation.annotation.Validated;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

@ConfigurationProperties(prefix = "catalogue-lib")
@Validated
public class CatalogueLibProperties {

    /**
     * Model-based catalogue behavior.
     */
    @Valid
    private ModelProperties model = new ModelProperties();

    /**
     * Settings of the generic data request endpoint ({@code POST /request/default}).
     */
    private DataRequestProperties dataRequest = new DataRequestProperties();

    /**
     * Switches for the library's web beans.
     */
    private WebProperties web = new WebProperties();

    public ModelProperties getModel() {
        return model;
    }

    public void setModel(ModelProperties model) {
        this.model = model;
    }

    public DataRequestProperties getDataRequest() {
        return dataRequest;
    }

    public void setDataRequest(DataRequestProperties dataRequest) {
        this.dataRequest = dataRequest;
    }

    public WebProperties getWeb() {
        return web;
    }

    public void setWeb(WebProperties web) {
        this.web = web;
    }

    public static class WebProperties {

        /**
         * Model management endpoints ({@code /forms/**}).
         */
        private Toggle forms = new Toggle();

        /**
         * Generic data request endpoint ({@code POST /request/default}). Disabled by default: when enabled, the
         * host is responsible for restricting who may call it.
         */
        private Toggle dataRequest = new Toggle(false);

        /**
         * Exception advice that renders errors as {@code ProblemDetail}.
         */
        private Toggle errorHandler = new Toggle();

        public Toggle getForms() {
            return forms;
        }

        public void setForms(Toggle forms) {
            this.forms = forms;
        }

        public Toggle getDataRequest() {
            return dataRequest;
        }

        public void setDataRequest(Toggle dataRequest) {
            this.dataRequest = dataRequest;
        }

        public Toggle getErrorHandler() {
            return errorHandler;
        }

        public void setErrorHandler(Toggle errorHandler) {
            this.errorHandler = errorHandler;
        }
    }

    public static class Toggle {

        /**
         * Whether the bean is registered.
         */
        private boolean enabled;

        public Toggle() {
            this(true);
        }

        public Toggle(boolean enabled) {
            this.enabled = enabled;
        }

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }
    }

    public static class DataRequestProperties {

        /**
         * Whether requests may target loopback, private, link-local and other non-public addresses.
         */
        private boolean allowPrivateAddresses = false;

        /**
         * Timeout for connecting to the requested URL.
         */
        private Duration connectTimeout = Duration.ofSeconds(10);

        /**
         * Timeout for receiving the response of the requested URL.
         */
        private Duration responseTimeout = Duration.ofSeconds(30);

        /**
         * Hosts that requests may target, matched case-insensitively against the URL host. When empty, any host
         * with a public address is allowed.
         */
        private Set<String> allowedHosts = new LinkedHashSet<>();

        /**
         * Request headers forwarded to the requested URL, matched case-insensitively. Other headers are dropped.
         */
        private Set<String> allowedHeaders = new LinkedHashSet<>(List.of(HttpHeaders.ACCEPT, HttpHeaders.ACCEPT_LANGUAGE));

        /**
         * Maximum size of a response body; larger responses fail with 502 Bad Gateway.
         */
        private DataSize maxResponseSize = DataSize.ofKilobytes(256);

        public Set<String> getAllowedHosts() {
            return allowedHosts;
        }

        public void setAllowedHosts(Set<String> allowedHosts) {
            this.allowedHosts = allowedHosts;
        }

        public Set<String> getAllowedHeaders() {
            return allowedHeaders;
        }

        public void setAllowedHeaders(Set<String> allowedHeaders) {
            this.allowedHeaders = allowedHeaders;
        }

        public DataSize getMaxResponseSize() {
            return maxResponseSize;
        }

        public void setMaxResponseSize(DataSize maxResponseSize) {
            this.maxResponseSize = maxResponseSize;
        }

        public boolean isAllowPrivateAddresses() {
            return allowPrivateAddresses;
        }

        public void setAllowPrivateAddresses(boolean allowPrivateAddresses) {
            this.allowPrivateAddresses = allowPrivateAddresses;
        }

        public Duration getConnectTimeout() {
            return connectTimeout;
        }

        public void setConnectTimeout(Duration connectTimeout) {
            this.connectTimeout = connectTimeout;
        }

        public Duration getResponseTimeout() {
            return responseTimeout;
        }

        public void setResponseTimeout(Duration responseTimeout) {
            this.responseTimeout = responseTimeout;
        }
    }

    @ValidCatalogueValidation
    public static class CatalogueValidation {

        /**
         * Whether to enable validation of posted resources based on their {@link Model}.
         */
        private boolean enabled = true;

        /**
         * The base url for validating vocabularies (if absolute path is not provided in the field).
         */
        private String baseUrl;

        /**
         * Whether URL field values may point to loopback, private, link-local and other non-public addresses.
         * Vocabulary checks against the configured base url or vocabulary urls are not affected.
         */
        private boolean allowPrivateAddresses = false;

        /**
         * Reachability checks of URL fields with strict validation.
         */
        @Valid
        private UrlCheckProperties url = new UrlCheckProperties();

        /**
         * Lookups of vocabulary values.
         */
        @Valid
        private VocabularyCheckProperties vocabulary = new VocabularyCheckProperties();

        public boolean isAllowPrivateAddresses() {
            return allowPrivateAddresses;
        }

        public void setAllowPrivateAddresses(boolean allowPrivateAddresses) {
            this.allowPrivateAddresses = allowPrivateAddresses;
        }

        public UrlCheckProperties getUrl() {
            return url;
        }

        public void setUrl(UrlCheckProperties url) {
            this.url = url;
        }

        public VocabularyCheckProperties getVocabulary() {
            return vocabulary;
        }

        public void setVocabulary(VocabularyCheckProperties vocabulary) {
            this.vocabulary = vocabulary;
        }

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public String getBaseUrl() {
            return baseUrl;
        }

        public void setBaseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
        }
    }

    /**
     * What a check does with a value it could not verify because the remote end was unavailable: it timed out,
     * refused or reset the connection, could not be resolved by a DNS timeout, or answered 5xx, 408 or 429.
     * A URL pointing to a non-public address is rejected regardless.
     */
    public enum OnUnavailable {
        /** Fail validation of the value. */
        REJECT,
        /** Accept the value without verifying it, logging a warning. */
        ACCEPT
    }

    public static class UrlCheckProperties {

        /**
         * Timeout for connecting to a checked URL.
         */
        private Duration connectTimeout = Duration.ofSeconds(3);

        /**
         * Timeout for receiving the response of a checked URL.
         */
        private Duration responseTimeout = Duration.ofSeconds(5);

        /**
         * Maximum number of URLs of one submission checked at the same time.
         */
        @Positive
        private int concurrency = 8;

        /**
         * Time limit for checking all URLs of one submission, including resolving their hosts. URLs still
         * unchecked when it expires fail validation, whatever {@code on-unavailable} says.
         */
        private Duration totalTimeout = Duration.ofSeconds(30);

        /**
         * Maximum number of redirects followed while checking one URL; a longer chain fails the URL.
         */
        @PositiveOrZero
        private int maxRedirects = 5;

        /**
         * What to do with a URL whose host is unavailable.
         */
        private OnUnavailable onUnavailable = OnUnavailable.REJECT;

        /**
         * {@code User-Agent} header of URL check requests. Some sites refuse requests without a recognisable one.
         */
        @NotBlank
        private String userAgent = "Mozilla/5.0 (compatible; CatalogueLinkChecker)";

        public Duration getConnectTimeout() {
            return connectTimeout;
        }

        public void setConnectTimeout(Duration connectTimeout) {
            this.connectTimeout = connectTimeout;
        }

        public Duration getResponseTimeout() {
            return responseTimeout;
        }

        public void setResponseTimeout(Duration responseTimeout) {
            this.responseTimeout = responseTimeout;
        }

        public int getConcurrency() {
            return concurrency;
        }

        public void setConcurrency(int concurrency) {
            this.concurrency = concurrency;
        }

        public Duration getTotalTimeout() {
            return totalTimeout;
        }

        public void setTotalTimeout(Duration totalTimeout) {
            this.totalTimeout = totalTimeout;
        }

        public int getMaxRedirects() {
            return maxRedirects;
        }

        public void setMaxRedirects(int maxRedirects) {
            this.maxRedirects = maxRedirects;
        }

        public OnUnavailable getOnUnavailable() {
            return onUnavailable;
        }

        public void setOnUnavailable(OnUnavailable onUnavailable) {
            this.onUnavailable = onUnavailable;
        }

        public String getUserAgent() {
            return userAgent;
        }

        public void setUserAgent(String userAgent) {
            this.userAgent = userAgent;
        }
    }

    public static class VocabularyCheckProperties {

        /**
         * What to do with a value whose vocabulary is unavailable. Applies only to vocabularies with an absolute
         * URL; a lookup resolved against the base url always fails validation when it cannot be completed.
         */
        private OnUnavailable onUnavailable = OnUnavailable.REJECT;

        public OnUnavailable getOnUnavailable() {
            return onUnavailable;
        }

        public void setOnUnavailable(OnUnavailable onUnavailable) {
            this.onUnavailable = onUnavailable;
        }
    }

    public static class ModelProperties {

        /**
         * Validation-based properties.
         */
        @Valid
        private CatalogueValidation validation = new CatalogueValidation();

        /**
         * Resource type synchronization behavior for model create/update operations.
         */
        @Valid
        private ResourceTypeSyncProperties resourceTypeSync = new ResourceTypeSyncProperties();

        /**
         * Maximum age of a cached snippet template; bounds how long a template can be stale when its model changes
         * without the cache being told.
         */
        private Duration snippetTemplateTtl = Duration.ofMinutes(10);

        public Duration getSnippetTemplateTtl() {
            return snippetTemplateTtl;
        }

        public void setSnippetTemplateTtl(Duration snippetTemplateTtl) {
            this.snippetTemplateTtl = snippetTemplateTtl;
        }

        public CatalogueValidation getValidation() {
            return validation;
        }

        public void setValidation(CatalogueValidation validation) {
            this.validation = validation;
        }

        public ResourceTypeSyncProperties getResourceTypeSync() {
            return resourceTypeSync;
        }

        public void setResourceTypeSync(ResourceTypeSyncProperties resourceTypeSync) {
            this.resourceTypeSync = resourceTypeSync;
        }
    }

    public static class ResourceTypeSyncProperties {

        /**
         * Whether creating a model should also create the mapped Registry resource type.
         */
        private boolean onCreate = false;

        /**
         * Whether updating a model should also update the mapped Registry resource type.
         */
        private boolean onUpdate = false;

        /**
         * Executor that applies resource type updates in the background.
         */
        @Valid
        private ExecutorProperties executor = new ExecutorProperties();

        public ExecutorProperties getExecutor() {
            return executor;
        }

        public void setExecutor(ExecutorProperties executor) {
            this.executor = executor;
        }

        public boolean isOnCreate() {
            return onCreate;
        }

        public void setOnCreate(boolean onCreate) {
            this.onCreate = onCreate;
        }

        public boolean isOnUpdate() {
            return onUpdate;
        }

        public void setOnUpdate(boolean onUpdate) {
            this.onUpdate = onUpdate;
        }
    }

    public static class ExecutorProperties {

        /**
         * Number of threads. With more than one thread, updates of the same model may be applied
         * out of order.
         */
        @Positive
        private int poolSize = 1;

        /**
         * Number of pending updates kept before further updates run on the caller's thread.
         */
        @Positive
        private int queueCapacity = 100;

        public int getPoolSize() {
            return poolSize;
        }

        public void setPoolSize(int poolSize) {
            this.poolSize = poolSize;
        }

        public int getQueueCapacity() {
            return queueCapacity;
        }

        public void setQueueCapacity(int queueCapacity) {
            this.queueCapacity = queueCapacity;
        }
    }

    @Documented
    @Constraint(validatedBy = CatalogueValidationValidator.class)
    @Target(ElementType.TYPE)
    @Retention(RetentionPolicy.RUNTIME)
    public @interface ValidCatalogueValidation {

        String message() default "catalogue-lib.model.validation.base-url is required when catalogue-lib.model.validation.enabled is true";

        Class<?>[] groups() default {};

        Class<? extends Payload>[] payload() default {};
    }

    public static class CatalogueValidationValidator implements ConstraintValidator<ValidCatalogueValidation, CatalogueValidation> {

        @Override
        public boolean isValid(CatalogueValidation validation, ConstraintValidatorContext context) {
            if (validation == null || !validation.isEnabled() || hasText(validation.getBaseUrl())) {
                return true;
            }

            context.disableDefaultConstraintViolation();
            context.buildConstraintViolationWithTemplate(context.getDefaultConstraintMessageTemplate())
                    .addPropertyNode("baseUrl")
                    .addConstraintViolation();
            return false;
        }

        private boolean hasText(String value) {
            return value != null && !value.isBlank();
        }
    }
}
