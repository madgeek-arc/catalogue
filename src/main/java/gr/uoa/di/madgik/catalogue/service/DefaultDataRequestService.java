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

import com.jayway.jsonpath.JsonPath;
import gr.uoa.di.madgik.registry.exception.ResourceException;
import gr.uoa.di.madgik.registry.exception.ResourceNotFoundException;
import gr.uoa.di.madgik.catalogue.domain.DataRequest;
import gr.uoa.di.madgik.catalogue.domain.Request;
import gr.uoa.di.madgik.catalogue.config.CatalogueLibProperties;
import gr.uoa.di.madgik.catalogue.http.BlockedUrlException;
import gr.uoa.di.madgik.catalogue.http.PublicAddressGuard;
import io.netty.channel.ChannelOption;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.util.DefaultUriBuilderFactory;
import org.springframework.web.util.UriBuilderFactory;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;

import javax.xml.xpath.XPathExpression;
import javax.xml.xpath.XPathExpressionException;
import javax.xml.xpath.XPathFactory;
import java.net.URI;
import java.net.URL;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Fetches a value from an external URL for a {@link DataRequest}. Only {@code GET} requests without a body are
 * performed, only allowlisted headers are forwarded, and the target must pass the configured host allowlist and
 * {@link PublicAddressGuard}, both before the request and for the addresses connected to.
 */
public class DefaultDataRequestService implements DataRequestService {

    private static final Logger logger = LoggerFactory.getLogger(DefaultDataRequestService.class);

    private final PublicAddressGuard addressGuard;
    private final Set<String> allowedHosts;
    private final Set<String> allowedHeaders;
    private final WebClient webClient;

    public DefaultDataRequestService(CatalogueLibProperties properties) {
        this(properties, new PublicAddressGuard(properties.getDataRequest().isAllowPrivateAddresses()));
    }

    DefaultDataRequestService(CatalogueLibProperties properties, PublicAddressGuard addressGuard) {
        CatalogueLibProperties.DataRequestProperties settings = properties.getDataRequest();
        this.addressGuard = addressGuard;
        this.allowedHosts = lowerCase(settings.getAllowedHosts());
        this.allowedHeaders = lowerCase(settings.getAllowedHeaders());
        // Redirects are not followed, so every fetched URL is the one checked by the guard.
        this.webClient = WebClient.builder()
                .clientConnector(new ReactorClientHttpConnector(addressGuard.applyTo(HttpClient.create()
                        .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, (int) settings.getConnectTimeout().toMillis())
                        .responseTimeout(settings.getResponseTimeout())
                        .followRedirect(false))))
                .codecs(codecs -> codecs.defaultCodecs()
                        .maxInMemorySize((int) settings.getMaxResponseSize().toBytes()))
                .build();
    }

    @Override
    public Mono<?> retrieve(DataRequest dataRequest) {
        Request request = dataRequest.getRequest();
        if (request == null || request.getUrl() == null) {
            throw new ResourceException("A request url is required", HttpStatus.BAD_REQUEST);
        }
        if (request.getMethod() != null && !HttpMethod.GET.equals(request.getMethod())) {
            throw new ResourceException("Only GET requests are allowed", HttpStatus.BAD_REQUEST);
        }
        if (request.getBody() != null && !request.getBody().isEmpty()) {
            throw new ResourceException("Requests may not have a body", HttpStatus.BAD_REQUEST);
        }

        try {
            URI target = createUriBuilderFactory(request.getUrl(), dataRequest.getParams()).expand("");
            checkAllowedHost(target);
            addressGuard.check(target);
            return webClient
                    .get()
                    .uri(target)
                    .headers(headers -> copyAllowedHeaders(request.getHeaders(), headers))
                    .retrieve()
                    .onStatus(
                            HttpStatusCode::is4xxClientError,
                            r -> r.bodyToMono(String.class).map(i -> new ResourceException(i, HttpStatus.BAD_REQUEST)))
                    .onStatus(
                            HttpStatusCode::is5xxServerError,
                            r -> Mono.just(new ResourceException(
                                    "Requested URL responded with " + r.statusCode().value(), HttpStatus.BAD_GATEWAY)))
                    .bodyToMono(String.class)
                    .onErrorMap(e -> hasCause(e, DataBufferLimitException.class),
                            e -> new ResourceException("Response of the requested URL is too large", HttpStatus.BAD_GATEWAY))
                    .onErrorMap(e -> hasCause(e, BlockedUrlException.class),
                            e -> new ResourceException(findCause(e, BlockedUrlException.class).getMessage(),
                                    HttpStatus.BAD_REQUEST))
                    .map(obj ->
                            extractValue(
                                    obj,
                                    dataRequest.getExpression(),
                                    dataRequest.getContentType()
                            )
                    );
        } catch (IllegalArgumentException e) {
            throw new ResourceException(e.getMessage(), HttpStatus.BAD_REQUEST);
        }
    }

    private void checkAllowedHost(URI target) {
        String host = target.getHost();
        if (!allowedHosts.isEmpty() && (host == null || !allowedHosts.contains(host.toLowerCase(Locale.ROOT)))) {
            throw new BlockedUrlException("Host is not allowed: " + host);
        }
    }

    private void copyAllowedHeaders(Map<String, List<String>> source, HttpHeaders target) {
        if (source == null) {
            return;
        }
        source.forEach((name, values) -> {
            if (name != null && values != null && allowedHeaders.contains(name.toLowerCase(Locale.ROOT))) {
                target.addAll(name, values);
            }
        });
    }

    private static boolean hasCause(Throwable error, Class<? extends Throwable> type) {
        return findCause(error, type) != null;
    }

    private static <T extends Throwable> T findCause(Throwable error, Class<T> type) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (type.isInstance(t)) {
                return type.cast(t);
            }
        }
        return null;
    }

    private static Set<String> lowerCase(Set<String> values) {
        Set<String> result = new HashSet<>();
        if (values != null) {
            values.forEach(v -> result.add(v.toLowerCase(Locale.ROOT)));
        }
        return result;
    }

    UriBuilderFactory createUriBuilderFactory(URL url, Map<String, ?> params) {
        DefaultUriBuilderFactory uriBuilderFactory = new DefaultUriBuilderFactory(url.toString());
        uriBuilderFactory.setDefaultUriVariables(params);
        uriBuilderFactory.setEncodingMode(DefaultUriBuilderFactory.EncodingMode.NONE);
        return uriBuilderFactory;
    }

    String extractValue(String body, String expression, String contentType) {
        if (body == null) {
            throw new ResourceNotFoundException("Cannot extract values : [body=null]");
        }
        if (expression == null || "".equals(expression)) {
            return body;
        }
        if (contentType.equalsIgnoreCase("JSON") || contentType.equalsIgnoreCase(MediaType.APPLICATION_JSON_VALUE)) {
            logger.debug("Using JSONPath");
            return extractJSONValue(body, expression);
        } else if (contentType.equalsIgnoreCase("XML") || contentType.equalsIgnoreCase(MediaType.APPLICATION_XML_VALUE)) {
            logger.debug("Using XPath");
            return extractXMLValue(body, expression);
        }
        return body;
    }

    private String extractJSONValue(String body, String jsonPath) {
        return JsonPath.parse(body).read(jsonPath);
    }

    private String extractXMLValue(String body, String xpath) {
        XPathExpression expression;
        try {
            expression = XPathFactory.newInstance().newXPath().compile(xpath);
            return expression.evaluate(body);
        } catch (XPathExpressionException e) {
            logger.error(e.getMessage(), e);
        }
        return body;
    }


}
