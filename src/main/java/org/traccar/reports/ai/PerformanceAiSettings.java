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

import org.traccar.config.Config;
import org.traccar.config.Keys;
import org.traccar.model.Server;

/**
 * Immutable snapshot of the analytical performance report settings, resolved
 * once per report request.
 *
 * Resolution order (server attributes always win over the config file, so the
 * administrator can switch the model or the strategy at runtime from the
 * server settings page without restarting the service):
 * 1. server attribute "report.performance.ai.*" (database, edited in the UI);
 * 2. config file key "report.performance.ai.*" (traccar.xml);
 * 3. built-in default of the config key.
 */
public final class PerformanceAiSettings {

    public static final String STRATEGY_HYBRID = "hybrid";
    public static final String STRATEGY_LLM = "llm";
    public static final String STRATEGY_STATISTICAL = "statistical";

    private final boolean enabled;
    private final String model;
    private final String url;
    private final String strategy;
    private final double temperature;
    private final int timeoutSeconds;
    private final int historyDays;

    private PerformanceAiSettings(boolean enabled, String model, String url, String strategy,
            double temperature, int timeoutSeconds, int historyDays) {
        this.enabled = enabled;
        this.model = model;
        this.url = url;
        this.strategy = strategy;
        this.temperature = temperature;
        this.timeoutSeconds = timeoutSeconds;
        this.historyDays = historyDays;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public String getModel() {
        return model;
    }

    public String getUrl() {
        return url;
    }

    /**
     * Normalized strategy: any unknown value falls back to the default "hybrid".
     */
    public String getStrategy() {
        return STRATEGY_LLM.equals(strategy) || STRATEGY_STATISTICAL.equals(strategy)
                ? strategy
                : STRATEGY_HYBRID;
    }

    public boolean usesLlm() {
        return !STRATEGY_STATISTICAL.equals(getStrategy());
    }

    public double getTemperature() {
        return temperature;
    }

    public int getTimeoutSeconds() {
        return timeoutSeconds;
    }

    public int getHistoryDays() {
        return historyDays;
    }

    public static PerformanceAiSettings from(Config config, Server server) {
        boolean enabled = resolveBoolean(server, Keys.REPORT_PERFORMANCE_AI_ENABLE.getKey(),
                config.getBoolean(Keys.REPORT_PERFORMANCE_AI_ENABLE));
        String model = resolveString(server, Keys.REPORT_PERFORMANCE_AI_MODEL.getKey(),
                config.getString(Keys.REPORT_PERFORMANCE_AI_MODEL));
        String url = resolveString(server, Keys.REPORT_PERFORMANCE_AI_URL.getKey(),
                config.getString(Keys.REPORT_PERFORMANCE_AI_URL));
        String strategy = resolveString(server, Keys.REPORT_PERFORMANCE_AI_STRATEGY.getKey(),
                config.getString(Keys.REPORT_PERFORMANCE_AI_STRATEGY));
        double temperature = resolveDouble(server, Keys.REPORT_PERFORMANCE_AI_TEMPERATURE.getKey(),
                config.getDouble(Keys.REPORT_PERFORMANCE_AI_TEMPERATURE));
        int timeout = (int) Math.max(1, Math.round(resolveDouble(server, Keys.REPORT_PERFORMANCE_AI_TIMEOUT.getKey(),
                config.getLong(Keys.REPORT_PERFORMANCE_AI_TIMEOUT))));
        int historyDays = (int) Math.max(1, Math.round(resolveDouble(server,
                Keys.REPORT_PERFORMANCE_AI_HISTORY_DAYS.getKey(),
                config.getLong(Keys.REPORT_PERFORMANCE_AI_HISTORY_DAYS))));

        return new PerformanceAiSettings(enabled, model, url, strategy, temperature, timeout, historyDays);
    }

    private static Object attribute(Server server, String key) {
        if (server != null && server.getAttributes() != null) {
            return server.getAttributes().get(key);
        }
        return null;
    }

    private static String resolveString(Server server, String key, String fallback) {
        Object value = attribute(server, key);
        if (value instanceof String text && !text.isBlank()) {
            return text;
        }
        return fallback;
    }

    private static double resolveDouble(Server server, String key, double fallback) {
        Object value = attribute(server, key);
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        if (value instanceof String text && !text.isBlank()) {
            try {
                return Double.parseDouble(text.trim());
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }
        return fallback;
    }

    private static boolean resolveBoolean(Server server, String key, boolean fallback) {
        Object value = attribute(server, key);
        if (value instanceof Boolean bool) {
            return bool;
        }
        if (value instanceof String text && !text.isBlank()) {
            return Boolean.parseBoolean(text.trim());
        }
        return fallback;
    }

}
