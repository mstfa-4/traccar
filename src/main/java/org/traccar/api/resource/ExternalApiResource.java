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
package org.traccar.api.resource;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.traccar.config.Config;
import org.traccar.config.Keys;
import org.traccar.model.Device;
import org.traccar.reports.PerformanceReportProvider;
import org.traccar.reports.model.PerformanceReportItem;
import org.traccar.storage.Storage;
import org.traccar.storage.StorageException;
import org.traccar.storage.query.Columns;
import org.traccar.storage.query.Condition;
import org.traccar.storage.query.Request;

import jakarta.annotation.security.PermitAll;
import jakarta.inject.Inject;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.Collection;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Machine-to-machine API for the Keyhan fleet system (سرور کیهان).
 *
 * Lets the Keyhan server pull the performance report
 * (the same data as GET /api/reports/performance) for a list of machine
 * codings (کدینگ ماشین) and a calendar date in a single batch request.
 *
 * The endpoint is intentionally excluded from the regular user session/token
 * authentication and uses its own hardened server-to-server protocol instead:
 *
 * - HTTPS is enforced (unless external.api.allowHttp is explicitly enabled);
 * - API key + HMAC-SHA256 request signature (shared secret never travels on
 *   the wire);
 * - signed payload covers method identity via the api key, the client
 *   timestamp, a one-time nonce and the SHA-256 digest of the raw body, so
 *   requests can neither be replayed (timestamp window + nonce cache) nor
 *   tampered with;
 * - optional source IP allow-list (external.api.allowedIps);
 * - per-IP rate limiting (external.api.rateLimit).
 *
 * Headers expected on every call:
 *   X-Api-Key:    public integration identifier (external.api.key)
 *   X-Timestamp:  unix seconds at the client
 *   X-Nonce:      random one-time string (at least 16 chars)
 *   X-Signature:  hex(HMAC-SHA256(secret, apiKey + "\n" + timestamp + "\n"
 *                                 + nonce + "\n" + SHA-256hex(rawBody)))
 *
 * Endpoints:
 *   GET  /api/external/status       connectivity/credentials self-check
 *   POST /api/external/performance  batch performance report by machine coding
 */
@Path("external")
@Produces(MediaType.APPLICATION_JSON)
public class ExternalApiResource {

    private static final Logger LOGGER = LoggerFactory.getLogger(ExternalApiResource.class);

    private static final String SIGNATURE_ALGORITHM = "HmacSHA256";
    private static final int MIN_NONCE_LENGTH = 16;
    private static final long RATE_WINDOW_MILLIS = 60_000;
    private static final int NONCE_CACHE_CLEAN_THRESHOLD = 8192;

    /** Rejected nonces (replay protection): nonce key -> expiry millis. */
    private static final Map<String, Long> SEEN_NONCES = new ConcurrentHashMap<>();

    /** Simple per-IP sliding window rate limiter: ip -> [windowStart, count]. */
    private static final Map<String, long[]> RATE_BUCKETS = new ConcurrentHashMap<>();

    private static final AtomicLong LAST_NONCE_CLEAN = new AtomicLong();
    private static final AtomicLong LAST_RATE_CLEAN = new AtomicLong();

    @Inject
    private Config config;

    @Inject
    private Storage storage;

    @Inject
    private ObjectMapper objectMapper;

    @Inject
    private PerformanceReportProvider performanceReportProvider;

    @Context
    private HttpHeaders headers;

    @Context
    private HttpServletRequest request;

    /**
     * Connectivity and credentials self-check. Uses the same authentication
     * as the performance endpoint (signature over an empty body) and can be
     * used by the Keyhan admin panel to validate the integration settings.
     */
    @Path("status")
    @GET
    @PermitAll
    public Response getStatus() {
        Response auth = authenticate("");
        if (auth != null) {
            return auth;
        }
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("success", true);
        payload.put("service", "keyhan-external-api");
        payload.put("time", Instant.now().toEpochMilli());
        return Response.ok(payload).build();
    }

    /**
     * Batch performance report for machine codings (کدینگ ماشین) on one calendar date.
     *
     * Body:
     * {
     *   "date": "2026-11-30",
     *   "timezone": "Asia/Tehran",              // optional, external.api.timezone by default
     *   "machines": [ {"koding": "...", "imei": "..."}, ... ]
     * }
     */
    @Path("performance")
    @POST
    @Consumes(MediaType.APPLICATION_JSON)
    @PermitAll
    public Response getPerformance() {

        String rawBody;
        try {
            rawBody = new String(request.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return errorResponse(Response.Status.BAD_REQUEST, "Unable to read request body");
        }

        Response auth = authenticate(rawBody);
        if (auth != null) {
            return auth;
        }

        JsonNode body;
        try {
            body = objectMapper.readTree(rawBody.isEmpty() ? "{}" : rawBody);
        } catch (IOException e) {
            return errorResponse(Response.Status.BAD_REQUEST, "Invalid JSON payload");
        }

        String dateText = body.path("date").asText("").trim();
        if (dateText.isEmpty()) {
            return errorResponse(Response.Status.BAD_REQUEST, "Missing required field: date (yyyy-MM-dd)");
        }

        LocalDate localDate;
        try {
            localDate = LocalDate.parse(dateText);
        } catch (DateTimeParseException e) {
            return errorResponse(Response.Status.BAD_REQUEST, "Invalid date format, expected yyyy-MM-dd");
        }

        String zoneText = body.path("timezone").asText("").trim();
        if (zoneText.isEmpty()) {
            zoneText = config.getString(Keys.EXTERNAL_API_TIMEZONE);
        }
        ZoneId zone;
        try {
            zone = ZoneId.of(zoneText);
        } catch (RuntimeException e) {
            return errorResponse(Response.Status.BAD_REQUEST, "Unknown time zone: " + zoneText);
        }

        JsonNode machinesNode = body.path("machines");
        if (!machinesNode.isArray() || machinesNode.isEmpty()) {
            return errorResponse(Response.Status.BAD_REQUEST, "Missing required array: machines");
        }

        int maxMachines = config.getInteger(Keys.EXTERNAL_API_MAX_MACHINES);
        if (machinesNode.size() > maxMachines) {
            return errorResponse(Response.Status.BAD_REQUEST,
                    "Too many machines in a single request, limit is " + maxMachines);
        }

        /*
         * The performance window boundaries must be expressed in the same
         * "wall clock as UTC" space in which the devices' fixTime is stored
         * (trackers report Tehran wall time and it is persisted without any
         * timezone conversion). Converting the calendar date to a real instant
         * (atStartOfDay(zone).toInstant()) shifts the window 3:30 early, so
         * yesterday-evening activity leaked into the day and late-evening
         * activity was dropped. The wall-clock components of the zoned start
         * of day are therefore re-encoded as plain UTC.
         */
        var startWall = localDate.atStartOfDay(zone);
        Date from = Date.from(startWall.toLocalDateTime().toInstant(ZoneOffset.UTC));
        Date to = Date.from(localDate.plusDays(1).atStartOfDay(zone)
                .toLocalDateTime().toInstant(ZoneOffset.UTC));

        ArrayNode results = objectMapper.createArrayNode();

        Map<String, Device> deviceByAttributeKoding = null;
        int foundCount = 0;

        for (JsonNode machineNode : machinesNode) {
            String koding = machineNode.path("koding").asText("").trim();
            String imei = machineNode.path("imei").asText("").trim();

            ObjectNode resultItem = objectMapper.createObjectNode();
            resultItem.put("koding", koding);
            resultItem.put("imei", imei);

            Device device = null;
            try {
                device = resolveDevice(imei, koding);
                if (device == null && !koding.isEmpty()) {
                    // Fall back to the device attribute "koding" (needs a full scan,
                    // so the scan result is reused for the whole batch).
                    if (deviceByAttributeKoding == null) {
                        deviceByAttributeKoding = loadDevicesByAttributeKoding();
                    }
                    device = deviceByAttributeKoding.get(koding);
                }
            } catch (StorageException e) {
                LOGGER.error("External API device lookup failed", e);
                resultItem.put("found", false);
                resultItem.put("error", "Device lookup failed");
                results.add(resultItem);
                continue;
            }

            if (device == null) {
                resultItem.put("found", false);
                resultItem.put("error", "No device matches the given coding/imei");
                results.add(resultItem);
                continue;
            }

            try {
                Collection<PerformanceReportItem> items = performanceReportProvider.getObjectsByDevices(
                        List.of(device), from, to);
                PerformanceReportItem item = items.iterator().next();
                ObjectNode performanceNode = objectMapper.valueToTree(item);
                resultItem.put("found", true);
                resultItem.put("deviceId", device.getId());
                resultItem.put("deviceName", device.getName());
                resultItem.set("performance", performanceNode);
                foundCount++;
            } catch (StorageException | RuntimeException e) {
                LOGGER.error("External API performance calculation failed", e);
                resultItem.put("found", true);
                resultItem.put("deviceId", device.getId());
                resultItem.put("deviceName", device.getName());
                resultItem.put("error", "Performance calculation failed");
            }
            results.add(resultItem);
        }

        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("success", true);
        payload.put("date", dateText);
        payload.put("timezone", zone.getId());
        payload.put("from", from.toInstant().toString());
        payload.put("to", to.toInstant().toString());
        payload.put("total", machinesNode.size());
        payload.put("found", foundCount);
        payload.set("results", results);
        return Response.ok(payload).build();
    }

    // ------------------------------------------------------------------
    // Authentication
    // ------------------------------------------------------------------

    /**
     * Validates the external API request. Returns null when the request is
     * authorized, or a ready-to-send error response otherwise.
     */
    private Response authenticate(String rawBody) {
        if (!config.getBoolean(Keys.EXTERNAL_API_ENABLED)) {
            return errorResponse(Response.Status.SERVICE_UNAVAILABLE, "External API is disabled");
        }

        String apiKey = config.getString(Keys.EXTERNAL_API_KEY);
        String apiSecret = config.getString(Keys.EXTERNAL_API_SECRET);
        if (apiKey == null || apiKey.isBlank() || apiSecret == null || apiSecret.isBlank()) {
            LOGGER.warn("External API is enabled but external.api.key / external.api.secret are not configured");
            return errorResponse(Response.Status.SERVICE_UNAVAILABLE, "External API is not configured");
        }

        if (!isSecureConnection() && !config.getBoolean(Keys.EXTERNAL_API_ALLOW_HTTP)) {
            return errorResponse(Response.Status.FORBIDDEN, "HTTPS is required for the external API");
        }

        String clientIp = clientAddress();
        if (!isIpAllowed(clientIp)) {
            LOGGER.warn("External API blocked request from non-allowed ip {}", clientIp);
            return errorResponse(Response.Status.FORBIDDEN, "Source address is not allowed");
        }

        if (!checkRateLimit(clientIp)) {
            return errorResponse(Response.Status.TOO_MANY_REQUESTS, "Rate limit exceeded, retry later");
        }

        String headerKey = headers.getHeaderString("X-Api-Key");
        String timestamp = headers.getHeaderString("X-Timestamp");
        String nonce = headers.getHeaderString("X-Nonce");
        String signature = headers.getHeaderString("X-Signature");

        if (headerKey == null || timestamp == null || nonce == null || signature == null) {
            return errorResponse(Response.Status.UNAUTHORIZED, "Missing authentication headers");
        }

        if (!constantTimeEquals(headerKey, apiKey)) {
            LOGGER.warn("External API rejected unknown api key from ip {}", clientIp);
            return errorResponse(Response.Status.UNAUTHORIZED, "Invalid api key");
        }

        long requestTime;
        try {
            requestTime = Long.parseLong(timestamp.trim());
        } catch (NumberFormatException e) {
            return errorResponse(Response.Status.UNAUTHORIZED, "Invalid timestamp");
        }

        long windowSeconds = config.getInteger(Keys.EXTERNAL_API_WINDOW_SECONDS);
        long now = System.currentTimeMillis() / 1000;
        if (Math.abs(now - requestTime) > windowSeconds) {
            return errorResponse(Response.Status.UNAUTHORIZED, "Timestamp outside the allowed window");
        }

        if (nonce.trim().length() < MIN_NONCE_LENGTH) {
            return errorResponse(Response.Status.UNAUTHORIZED, "Nonce is too short");
        }

        String nonceKey = apiKey + ":" + nonce.trim();
        long nonceTtl = System.currentTimeMillis() + (windowSeconds * 2L) * 1000;
        Long seenExpiry = SEEN_NONCES.put(nonceKey, nonceTtl);
        if (seenExpiry != null && seenExpiry > System.currentTimeMillis()) {
            LOGGER.warn("External API replay detected (nonce reused) from ip {}", clientIp);
            return errorResponse(Response.Status.UNAUTHORIZED, "Nonce has already been used");
        }
        cleanNonceCache();

        String bodyDigest = sha256Hex(rawBody.getBytes(StandardCharsets.UTF_8));
        String baseString = apiKey + "\n" + timestamp.trim() + "\n" + nonce.trim() + "\n" + bodyDigest;
        String expected = hmacSha256Hex(apiSecret, baseString);

        if (expected == null || !constantTimeEquals(signature.trim().toLowerCase(), expected)) {
            LOGGER.warn("External API signature verification failed from ip {}", clientIp);
            return errorResponse(Response.Status.UNAUTHORIZED, "Signature verification failed");
        }

        return null;
    }

    private boolean isSecureConnection() {
        if (request.isSecure()) {
            return true;
        }
        String forwardedProto = request.getHeader("X-Forwarded-Proto");
        return forwardedProto != null && forwardedProto.trim().equalsIgnoreCase("https");
    }

    private String clientAddress() {
        String realIp = request.getHeader("X-Real-IP");
        if (realIp != null && !realIp.isBlank()) {
            return realIp.trim();
        }
        String forwardedFor = request.getHeader("X-Forwarded-For");
        if (forwardedFor != null && !forwardedFor.isBlank()) {
            return forwardedFor.split(",")[0].trim();
        }
        return request.getRemoteAddr();
    }

    private boolean isIpAllowed(String clientIp) {
        String allowed = config.getString(Keys.EXTERNAL_API_ALLOWED_IPS);
        if (allowed == null || allowed.isBlank()) {
            return true;
        }
        for (String candidate : allowed.split(",")) {
            String rule = candidate.trim();
            if (rule.isEmpty()) {
                continue;
            }
            if (rule.equals(clientIp)) {
                return true;
            }
            int slash = rule.indexOf('/');
            if (slash > 0 && matchesCidr(clientIp, rule.substring(0, slash), rule.substring(slash + 1))) {
                return true;
            }
        }
        return false;
    }

    /** Minimal IPv4 CIDR support (IPv6 addresses are only matched exactly). */
    private boolean matchesCidr(String ip, String network, String prefixText) {
        try {
            long prefix = Long.parseLong(prefixText.trim());
            String[] ipParts = ip.split("\\.");
            String[] netParts = network.split("\\.");
            if (ipParts.length != 4 || netParts.length != 4 || prefix < 0 || prefix > 32) {
                return false;
            }
            long ipValue = 0;
            long netValue = 0;
            for (int i = 0; i < 4; i++) {
                ipValue = (ipValue << 8) | (Long.parseLong(ipParts[i]) & 0xFF);
                netValue = (netValue << 8) | (Long.parseLong(netParts[i]) & 0xFF);
            }
            long mask = prefix == 0 ? 0 : (0xFFFFFFFFL << (32 - prefix)) & 0xFFFFFFFFL;
            return (ipValue & mask) == (netValue & mask);
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private boolean checkRateLimit(String clientIp) {
        int limit = config.getInteger(Keys.EXTERNAL_API_RATE_LIMIT);
        long now = System.currentTimeMillis();
        long[] bucket = RATE_BUCKETS.compute(clientIp, (key, existing) -> {
            if (existing == null || now - existing[0] >= RATE_WINDOW_MILLIS) {
                return new long[]{now, 1};
            }
            existing[1]++;
            return existing;
        });
        cleanRateBuckets(now);
        return limit <= 0 || bucket[1] <= limit;
    }

    private void cleanNonceCache() {
        long now = System.currentTimeMillis();
        long last = LAST_NONCE_CLEAN.get();
        if (SEEN_NONCES.size() > NONCE_CACHE_CLEAN_THRESHOLD && now - last > 10_000
                && LAST_NONCE_CLEAN.compareAndSet(last, now)) {
            SEEN_NONCES.values().removeIf(expiry -> expiry < now);
        }
    }

    private void cleanRateBuckets(long now) {
        long last = LAST_RATE_CLEAN.get();
        if (RATE_BUCKETS.size() > NONCE_CACHE_CLEAN_THRESHOLD && now - last > 60_000
                && LAST_RATE_CLEAN.compareAndSet(last, now)) {
            RATE_BUCKETS.values().removeIf(bucket -> now - bucket[0] >= RATE_WINDOW_MILLIS);
        }
    }

    // ------------------------------------------------------------------
    // Device resolution
    // ------------------------------------------------------------------

    /**
     * Resolves a device by IMEI (uniqueId) first and by the machine coding
     * (کدینگ) second. The coding can either be stored as the device uniqueId,
     * as the device name, or as the custom device attribute "koding" (the
     * attribute scan is handled by the caller).
     */
    private Device resolveDevice(String imei, String koding) throws StorageException {
        if (!imei.isEmpty()) {
            Device byImei = storage.getObject(Device.class, new Request(
                    new Columns.All(), new Condition.Equals("uniqueId", imei)));
            if (byImei != null) {
                return byImei;
            }
        }
        if (!koding.isEmpty()) {
            Device byUniqueId = storage.getObject(Device.class, new Request(
                    new Columns.All(), new Condition.Equals("uniqueId", koding)));
            if (byUniqueId != null) {
                return byUniqueId;
            }
            Device byName = storage.getObject(Device.class, new Request(
                    new Columns.All(), new Condition.Equals("name", koding)));
            if (byName != null) {
                return byName;
            }
        }
        return null;
    }

    private Map<String, Device> loadDevicesByAttributeKoding() throws StorageException {
        Map<String, Device> result = new HashMap<>();
        for (Device device : storage.getObjects(Device.class, new Request(new Columns.All()))) {
            String attributeKoding = device.getString("koding");
            if (attributeKoding != null && !attributeKoding.isBlank()) {
                result.put(attributeKoding.trim(), device);
            }
        }
        return result;
    }

    // ------------------------------------------------------------------
    // Crypto helpers
    // ------------------------------------------------------------------

    private static String sha256Hex(byte[] data) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return toHex(digest.digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    private static String hmacSha256Hex(String secret, String data) {
        try {
            Mac mac = Mac.getInstance(SIGNATURE_ALGORITHM);
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), SIGNATURE_ALGORITHM));
            return toHex(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            LOGGER.error("HMAC computation failed", e);
            return null;
        }
    }

    private static String toHex(byte[] bytes) {
        StringBuilder builder = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            builder.append(Character.forDigit((value >> 4) & 0xF, 16));
            builder.append(Character.forDigit(value & 0xF, 16));
        }
        return builder.toString();
    }

    private static boolean constantTimeEquals(String first, String second) {
        if (first == null || second == null) {
            return false;
        }
        return MessageDigest.isEqual(
                first.getBytes(StandardCharsets.UTF_8), second.getBytes(StandardCharsets.UTF_8));
    }

    private Response errorResponse(Response.Status status, String message) {
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("success", false);
        payload.put("error", message);
        return Response.status(status).entity(payload).build();
    }

}
