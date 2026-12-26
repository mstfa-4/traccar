/*
 * Copyright 2026 Anton Tananaev (anton@traccar.org)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.traccar.reports.ai;

import jakarta.json.JsonArray;
import jakarta.json.JsonException;
import jakarta.json.JsonObject;
import java.io.IOException;
import java.io.StringReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Minimal client for a chat-completion style language model endpoint. The
 * implementation targets a local Ollama service, but any endpoint that
 * understands the native Ollama "/api/chat" format works as well.
 */
public interface LlmClient {

    /**
     * Runs a single non-streaming chat completion.
     *
     * @param settings resolved AI settings (url, model, temperature, timeout)
     * @param systemPrompt instructions for the model (may be null)
     * @param userPrompt the actual question
     * @return the message content produced by the model
     * @throws LlmException on connection errors, timeouts or invalid responses
     */
    String complete(PerformanceAiSettings settings, String systemPrompt, String userPrompt)
            throws LlmException;

    /**
     * Lists the models installed on the model service ("GET /api/tags" on a
     * native Ollama instance). Used by the admin "check connection" action in
     * the server settings card, so the response always reaches the UI as a
     * plain list of model names.
     *
     * @param baseUrl service base URL, for example http://127.0.0.1:11434
     * @param timeoutSeconds request timeout in seconds
     * @return the model names available on the service
     * @throws LlmException on connection errors, timeouts or invalid responses
     */
    List<String> listModels(String baseUrl, int timeoutSeconds) throws LlmException;

    /**
     * Ollama native implementation. Uses the plain JDK HTTP client so that no
     * additional dependency is required; requests are synchronous because they
     * are already dispatched on a dedicated executor by the estimator.
     */
    class OllamaClient implements LlmClient {

        private final HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();

        @Override
        public String complete(PerformanceAiSettings settings, String systemPrompt, String userPrompt)
                throws LlmException {
            StringBuilder messages = new StringBuilder("[");
            if (systemPrompt != null && !systemPrompt.isBlank()) {
                messages.append("{\"role\":\"system\",\"content\":")
                        .append(jsonString(systemPrompt)).append("},");
            }
            messages.append("{\"role\":\"user\",\"content\":").append(jsonString(userPrompt)).append("}]");

            /*
             * "format":"json" makes Ollama constrain the output to valid JSON,
             * which removes an entire class of parsing problems. Keeping the
             * prompt in English gives the best instruction following across
             * models; the response itself only carries numbers.
             */
            String body = "{\"model\":" + jsonString(settings.getModel())
                    + ",\"messages\":" + messages
                    + ",\"stream\":false"
                    + ",\"format\":\"json\""
                    + ",\"options\":{\"temperature\":" + settings.getTemperature() + "}}";

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(trimTrailingSlash(settings.getUrl()) + "/api/chat"))
                    .timeout(Duration.ofSeconds(settings.getTimeoutSeconds()))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();

            try {
                HttpResponse<String> response = httpClient.send(
                        request, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() != 200) {
                    throw new LlmException("LLM service returned HTTP " + response.statusCode());
                }
                return parseContent(response.body());
            } catch (HttpTimeoutException e) {
                throw new LlmException("LLM request timed out", e);
            } catch (IOException e) {
                throw new LlmException("LLM request failed: " + e.getMessage(), e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new LlmException("LLM request interrupted", e);
            }
        }

        @Override
        public List<String> listModels(String baseUrl, int timeoutSeconds) throws LlmException {
            if (baseUrl == null || baseUrl.isBlank()) {
                throw new LlmException("Service URL is not configured");
            }
            HttpRequest request;
            try {
                request = HttpRequest.newBuilder()
                        .uri(URI.create(trimTrailingSlash(baseUrl) + "/api/tags"))
                        .timeout(Duration.ofSeconds(Math.max(1, timeoutSeconds)))
                        .GET()
                        .build();
            } catch (IllegalArgumentException e) {
                throw new LlmException("Invalid service URL: " + e.getMessage(), e);
            }
            try {
                HttpResponse<String> response = httpClient.send(
                        request, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() != 200) {
                    throw new LlmException("LLM service returned HTTP " + response.statusCode());
                }
                JsonObject json = jakarta.json.Json.createReader(
                        new StringReader(response.body())).readObject();
                List<String> models = new ArrayList<>();
                JsonArray array = json.getJsonArray("models");
                if (array != null) {
                    for (int i = 0; i < array.size(); i++) {
                        JsonObject model = array.getJsonObject(i);
                        String name = model.getString("name", null);
                        if (name == null) {
                            name = model.getString("model", null);
                        }
                        if (name != null && !name.isBlank()) {
                            models.add(name);
                        }
                    }
                }
                return models;
            } catch (HttpTimeoutException e) {
                throw new LlmException("LLM request timed out", e);
            } catch (IOException e) {
                throw new LlmException("LLM request failed: " + e.getMessage(), e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new LlmException("LLM request interrupted", e);
            } catch (JsonException e) {
                throw new LlmException("Invalid LLM response JSON: " + e.getMessage(), e);
            }
        }

        /**
         * Extracts message.content from the Ollama response envelope.
         */
        private String parseContent(String responseBody) throws LlmException {
            try {
                JsonObject json = jakarta.json.Json.createReader(
                        new StringReader(responseBody)).readObject();
                JsonObject message = json.getJsonObject("message");
                if (message == null) {
                    throw new LlmException("LLM response has no message");
                }
                String content = message.getString("content", null);
                if (content == null || content.isBlank()) {
                    throw new LlmException("LLM response has empty content");
                }
                return content;
            } catch (JsonException e) {
                throw new LlmException("Invalid LLM response JSON: " + e.getMessage(), e);
            }
        }

        private String trimTrailingSlash(String url) {
            String trimmed = url.trim();
            while (trimmed.endsWith("/")) {
                trimmed = trimmed.substring(0, trimmed.length() - 1);
            }
            return trimmed;
        }

        private String jsonString(String value) {
            StringBuilder builder = new StringBuilder("\"");
            for (char ch : value.toCharArray()) {
                switch (ch) {
                    case '"' -> builder.append("\\\"");
                    case '\\' -> builder.append("\\\\");
                    case '\n' -> builder.append("\\n");
                    case '\r' -> builder.append("\\r");
                    case '\t' -> builder.append("\\t");
                    default -> {
                        if (ch < 0x20) {
                            builder.append(String.format("\\u%04x", (int) ch));
                        } else {
                            builder.append(ch);
                        }
                    }
                }
            }
            return builder.append('"').toString();
        }

    }

    /**
     * Raised on any problem while talking to the language model. Never fatal
     * for the report: the estimator falls back to the statistical baseline.
     */
    class LlmException extends Exception {
        public LlmException(String message) {
            super(message);
        }

        public LlmException(String message, Throwable cause) {
            super(message, cause);
        }
    }

}
