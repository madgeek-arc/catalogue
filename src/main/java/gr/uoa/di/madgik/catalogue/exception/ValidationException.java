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

package gr.uoa.di.madgik.catalogue.exception;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonValue;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ResponseStatus;

import java.util.List;

/**
 * Thrown when a resource fails validation.
 */
@ResponseStatus(value = HttpStatus.BAD_REQUEST)
public class ValidationException extends RuntimeException {

    private final List<InvalidUrl> invalidUrls;

    /**
     * Constructs a ValidationException with default message.
     */
    public ValidationException() {
        this("Resource Not Valid");
    }

    /**
     * Constructs a ValidationException with the specified message.
     * @param message the detail message
     */
    public ValidationException(String message) {
        this(message, List.of());
    }

    /**
     * Constructs a ValidationException for URL field values that failed their reachability check.
     * @param message     the detail message
     * @param invalidUrls the URLs that failed, in the order their fields were validated
     */
    public ValidationException(String message, List<InvalidUrl> invalidUrls) {
        super(message);
        this.invalidUrls = List.copyOf(invalidUrls);
    }

    /**
     * Returns the URL field values that failed their reachability check, or an empty list.
     */
    public List<InvalidUrl> getInvalidUrls() {
        return invalidUrls;
    }

    /**
     * A URL field value that failed its reachability check.
     *
     * @param field  name of the field holding the URL
     * @param url    the submitted URL
     * @param reason why the URL was rejected
     * @param status HTTP status the URL answered with, if the rejection is based on it
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record InvalidUrl(String field, String url, Reason reason, Integer status) {
    }

    public enum Reason {
        /** The URL points to an address URL fields may not target. */
        NOT_ALLOWED("not-allowed"),
        /** The URL answered with a status that is not a success, or redirected beyond what is followed. */
        STATUS("status"),
        /** The URL's host does not exist. */
        UNKNOWN_HOST("unknown-host"),
        /** The URL could not be checked because its host was unavailable. */
        UNAVAILABLE("unavailable"),
        /** The URL could not be checked within the time limit for the submission's URL checks. */
        TIMEOUT("timeout"),
        /** The URL could not be checked for any other reason. */
        ERROR("error");

        private final String value;

        Reason(String value) {
            this.value = value;
        }

        @JsonValue
        public String value() {
            return value;
        }
    }
}
