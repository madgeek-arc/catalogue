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

package gr.uoa.di.madgik.catalogue.domain;

import org.springframework.http.HttpMethod;

import java.net.URL;
import java.util.List;
import java.util.Map;

/**
 * HTTP request descriptor of a {@link DataRequest}.
 */
public class Request {

    /**
     * Only {@code GET} is performed; {@code null} means {@code GET}.
     */
    HttpMethod method;
    URL url;
    /**
     * Headers sent with the request; headers outside {@code catalogue-lib.data-request.allowed-headers} are dropped.
     */
    Map<String, List<String>> headers;
    /**
     * Must be empty: requests with a body are rejected.
     */
    String body;

    public Request() {
        // no-arg constructor
    }

    public HttpMethod getMethod() {
        return method;
    }

    public void setMethod(HttpMethod method) {
        this.method = method;
    }

    public URL getUrl() {
        return url;
    }

    public void setUrl(URL url) {
        this.url = url;
    }

    public Map<String, List<String>> getHeaders() {
        return headers;
    }

    public void setHeaders(Map<String, List<String>> headers) {
        this.headers = headers;
    }

    public String getBody() {
        return body;
    }

    public void setBody(String body) {
        this.body = body;
    }
}
