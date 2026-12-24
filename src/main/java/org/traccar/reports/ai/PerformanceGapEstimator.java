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

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.traccar.helper.model.PositionUtil;
import org.traccar.model.Position;
import org.traccar.storage.Storage;
import org.traccar.storage.StorageException;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import jakarta.json.JsonObject;
import jakarta.json.JsonValue;
import java.io.StringReader;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Hybrid estimator that covers the no-data intervals of the performance
 * report.
 *
 * Strategy (configurable at runtime):
 * - "statistical": the gap is distributed between moving / idle / stop purely
 *   from the hour-of-day behaviour profile of the same device over the last
 *   N days (recency weighted) plus the states of the fixes around the gap;
 * - "llm": the distribution is produced by the local language model (via
 *   Ollama) from a compact summary of the same evidence;
 * - "hybrid" (default): the statistical draft is computed first and the
 *   language model reviews and adjusts it; the final answer is a weighted
 *   blend, so a single bad model answer can never dominate the report. If
 *   the model is unreachable, timed out or returns garbage, the statistical
 *   draft is used as-is and the report never fails.
 *
 * The three parts of every estimate always add up exactly to the gap length.
 */
@Singleton
public class PerformanceGapEstimator {

    private static final Logger LOGGER = LoggerFactory.getLogger(PerformanceGapEstimator.class);

    private static final int MAX_PARALLEL_LLM_CALLS = 4;
    private static final double HYBRID_LLM_WEIGHT = 0.5;

    private static final DateTimeFormatter TIME_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd (EEEE)", Locale.ENGLISH);

    private static final AtomicInteger POOL_NUMBER = new AtomicInteger(1);

    /*
     * Bounded daemon pool for language model calls. Reports may cover dozens
     * of devices; each device needs one call, so parallelism keeps the
     * analytical report responsive.
     */
    private static final ExecutorService LLM_EXECUTOR = Executors.newFixedThreadPool(
            MAX_PARALLEL_LLM_CALLS, runnable -> {
                Thread thread = new Thread(runnable, "performance-ai-"
                        + POOL_NUMBER.getAndIncrement());
                thread.setDaemon(true);
                return thread;
            });

    private final Storage storage;
    private final LlmClient llmClient;

    @Inject
    public PerformanceGapEstimator(Storage storage, LlmClient llmClient) {
        this.storage = storage;
        this.llmClient = llmClient;
    }

    /**
     * Input bundle of one device: the gaps found in the report range plus the
     * thresholds used by the report classification for this device.
     */
    public static class DeviceGapInput {
        private final long deviceId;
        private final String deviceName;
        private final List<NoDataGap> gaps;
        private final long noDataThreshold;
        private final double speedThreshold;
        private final double motionDistance;

        public DeviceGapInput(long deviceId, String deviceName, List<NoDataGap> gaps,
                long noDataThreshold, double speedThreshold, double motionDistance) {
            this.deviceId = deviceId;
            this.deviceName = deviceName;
            this.gaps = gaps;
            this.noDataThreshold = noDataThreshold;
            this.speedThreshold = speedThreshold;
            this.motionDistance = motionDistance;
        }

        public long getDeviceId() {
            return deviceId;
        }

        public String getDeviceName() {
            return deviceName;
        }

        public List<NoDataGap> getGaps() {
            return gaps;
        }
    }

    /**
     * Estimates all gaps of all devices. Returns, for every device id, a list
     * aligned with the input gap order.
     */
    public Map<Long, List<GapEstimate>> estimate(
            List<DeviceGapInput> inputs, Date reportFrom, PerformanceAiSettings settings)
            throws StorageException {

        Map<Long, List<GapEstimate>> statistical = new LinkedHashMap<>();
        Map<Long, DeviceBehaviourProfile> profiles = new HashMap<>();

        // Phase 1 (sequential, database-bound): profiles and statistical draft.
        for (DeviceGapInput input : inputs) {
            if (input.getGaps().isEmpty()) {
                continue;
            }
            DeviceBehaviourProfile profile = buildProfile(
                    input, reportFrom, settings.getHistoryDays());
            profiles.put(input.getDeviceId(), profile);
            List<GapEstimate> estimates = new ArrayList<>();
            for (NoDataGap gap : input.getGaps()) {
                estimates.add(statisticalEstimate(gap, profile));
            }
            statistical.put(input.getDeviceId(), estimates);
        }

        if (!settings.usesLlm() || llmClient == null || statistical.isEmpty()) {
            return statistical;
        }

        // Phase 2 (parallel, network-bound): language model refinement.
        Map<Long, Future<Map<Integer, double[]>>> futures = new LinkedHashMap<>();
        for (DeviceGapInput input : inputs) {
            if (!statistical.containsKey(input.getDeviceId())) {
                continue;
            }
            futures.put(input.getDeviceId(), LLM_EXECUTOR.submit(
                    () -> askModel(input, profiles.get(input.getDeviceId()), reportFrom, settings)));
        }

        Map<Long, List<GapEstimate>> result = new LinkedHashMap<>();
        for (DeviceGapInput input : inputs) {
            List<GapEstimate> base = statistical.get(input.getDeviceId());
            if (base == null) {
                continue;
            }
            Future<Map<Integer, double[]>> future = futures.get(input.getDeviceId());
            Map<Integer, double[]> opinions = null;
            try {
                opinions = future.get(
                        settings.getTimeoutSeconds() + 5L, TimeUnit.SECONDS);
            } catch (Exception e) {
                LOGGER.warn("AI estimate fell back to statistics for device {}",
                        input.getDeviceId(), e);
            }
            List<GapEstimate> merged = new ArrayList<>();
            for (int index = 0; index < base.size(); index++) {
                merged.add(merge(base.get(index),
                        opinions == null ? null : opinions.get(index), settings));
            }
            result.put(input.getDeviceId(), merged);
        }
        return result;
    }

    /**
     * Builds the hour-of-day profile from the history window ending at the
     * report start. Every interval between consecutive positions is
     * classified with the same rules as the report itself; intervals longer
     * than the no-data threshold are skipped (they carry no information about
     * the state). Older observations are down-weighted linearly.
     */
    private DeviceBehaviourProfile buildProfile(DeviceGapInput input, Date reportFrom, int historyDays)
            throws StorageException {
        DeviceBehaviourProfile profile = new DeviceBehaviourProfile();
        Date historyFrom = new Date(reportFrom.getTime() - historyDays * 86_400_000L);

        long lastDaySeen = Long.MIN_VALUE;
        Position previous = null;
        try (var positions = PositionUtil.getPositionsStream(
                storage, input.getDeviceId(), historyFrom, reportFrom, 0, 0)) {
            for (var iterator = positions.iterator(); iterator.hasNext();) {
                Position position = iterator.next();
                if (previous != null) {
                    long interval = position.getFixTime().getTime()
                            - previous.getFixTime().getTime();
                    String state = IntervalClassifier.classifyInterval(previous, position, interval,
                            input.noDataThreshold, input.speedThreshold, input.motionDistance);
                    if (state != null && interval > 0) {
                        double ageDays = (reportFrom.getTime() - position.getFixTime().getTime())
                                / 86_400_000.0;
                        double weight = 1.0 / (1.0 + Math.max(0, ageDays));
                        int hour = hourOfDay(previous.getFixTime().getTime());
                        double distance = previous.hasAttribute(Position.KEY_DISTANCE)
                                ? previous.getDouble(Position.KEY_DISTANCE)
                                : 0;
                        profile.addSample(hour, state, interval / 1000.0, weight, distance);

                        long day = position.getFixTime().getTime() / 86_400_000L;
                        if (day != lastDaySeen) {
                            profile.addActiveHistoryDay();
                            lastDaySeen = day;
                        }
                    }
                }
                previous = position;
            }
        }
        return profile;
    }

    /**
     * Pure statistical estimation of one gap (see the class comment). The
     * result always sums up to the exact gap duration.
     */
    GapEstimate statisticalEstimate(NoDataGap gap, DeviceBehaviourProfile profile) {
        long duration = gap.getDuration();
        double[] shares = statisticalShares(gap, profile);

        double coverage = 0;
        int hourCount = 0;
        long time = gap.getStart();
        while (time < gap.getEnd()) {
            int hour = hourOfDay(time);
            coverage += profile.getCoverage(hour);
            hourCount++;
            time = nextHourBoundary(time);
        }
        if (hourCount > 0) {
            coverage /= hourCount;
        }
        double quality = Math.min(1, profile.getActiveHistoryDays() / 7.0);
        double confidence = Math.max(0.15, Math.min(0.9, 0.15 + 0.75 * coverage * quality));

        long[] split = splitDuration(duration, shares);
        return new GapEstimate(split[0], split[1], split[2], confidence,
                GapEstimate.SOURCE_STATISTICAL, profile.getMovingSpeedKnots());
    }

    /**
     * Hour-of-day walk over the gap, blended with the edge states. The edge
     * states act as virtual evidence added to the history-derived shares:
     * when both fixes around the gap are in the same state, that state gets
     * one full unit of virtual evidence (about half of the final answer when
     * the history disagrees); a state known from only one side gets a smaller
     * 0.4 unit. Unlike a multiplicative boost this also works when the
     * history share of that state is zero.
     */
    private double[] statisticalShares(NoDataGap gap, DeviceBehaviourProfile profile) {
        double moving = 0, idle = 0, stop = 0;
        long time = gap.getStart();
        while (time < gap.getEnd()) {
            long blockEnd = Math.min(nextHourBoundary(time), gap.getEnd());
            double blockDuration = blockEnd - time;
            double[] shares = profile.getShares(hourOfDay(time));
            moving += blockDuration * shares[0];
            idle += blockDuration * shares[1];
            stop += blockDuration * shares[2];
            time = blockEnd;
        }
        double total = moving + idle + stop;
        if (total > 0) {
            moving /= total;
            idle /= total;
            stop /= total;
        } else {
            moving = idle = stop = 1 / 3.0;
        }

        double edgeEvidence = gap.getStateBefore() != null
                && gap.getStateBefore().equals(gap.getStateAfter()) ? 1.0 : 0.4;
        if (gap.getStateBefore() != null) {
            moving += edgeWeight(gap.getStateBefore(), NoDataGap.STATE_MOVING, edgeEvidence);
            idle += edgeWeight(gap.getStateBefore(), NoDataGap.STATE_IDLE, edgeEvidence);
            stop += edgeWeight(gap.getStateBefore(), NoDataGap.STATE_STOP, edgeEvidence);
        }
        if (gap.getStateAfter() != null) {
            moving += edgeWeight(gap.getStateAfter(), NoDataGap.STATE_MOVING, edgeEvidence);
            idle += edgeWeight(gap.getStateAfter(), NoDataGap.STATE_IDLE, edgeEvidence);
            stop += edgeWeight(gap.getStateAfter(), NoDataGap.STATE_STOP, edgeEvidence);
        }

        double finalTotal = moving + idle + stop;
        return new double[] {moving / finalTotal, idle / finalTotal, stop / finalTotal};
    }

    private double edgeWeight(String state, String target, double evidence) {
        return state.equals(target) ? evidence : 0;
    }

    /**
     * Converts shares into millisecond durations that sum up exactly to the
     * given duration (rounding remainder goes to the largest bucket).
     */
    public static long[] splitDuration(long duration, double[] shares) {
        long moving = Math.round(duration * clamp01(shares[0]));
        long idle = Math.round(duration * clamp01(shares[1]));
        long stop = Math.round(duration * clamp01(shares[2]));
        long remainder = duration - moving - idle - stop;
        if (remainder != 0) {
            if (moving >= idle && moving >= stop) {
                moving += remainder;
            } else if (idle >= stop) {
                idle += remainder;
            } else {
                stop += remainder;
            }
        }
        if (moving < 0) {
            moving = 0;
        }
        if (idle < 0) {
            idle = 0;
        }
        if (stop < 0) {
            stop = 0;
        }
        return new long[] {moving, idle, stop};
    }

    private static double clamp01(double value) {
        return Math.max(0, Math.min(1, value));
    }

    // ------------------------------------------------------------------
    // Language model part
    // ------------------------------------------------------------------

    /*
     * Parsed answer of the model for one gap: normalized shares
     * [moving, idle, stop] plus the model confidence as the fourth element.
     */

    private Map<Integer, double[]> askModel(
            DeviceGapInput input, DeviceBehaviourProfile profile, Date reportFrom,
            PerformanceAiSettings settings) {
        try {
            String prompt = buildPrompt(input, profile, reportFrom);
            String systemPrompt = "You are a precise fleet telemetry analyst. You estimate how a GPS tracked "
                    + "vehicle spent its time during periods with no data. Answer ONLY with valid JSON, "
                    + "no explanations outside the JSON.";
            String content = llmClient.complete(settings, systemPrompt, prompt);
            return parseOpinions(content, input.getGaps().size());
        } catch (Exception e) {
            LOGGER.warn("LLM estimate failed for device {}", input.getDeviceId(), e);
            return Map.of();
        }
    }

    String buildPrompt(DeviceGapInput input, DeviceBehaviourProfile profile, Date reportFrom) {
        int firstHour = input.getGaps().stream()
                .mapToInt(NoDataGap::startHourOfDay).min().orElse(0);
        int lastHour = input.getGaps().stream()
                .mapToInt(g -> g.endHourOfDay()).max().orElse(23);

        StringBuilder builder = new StringBuilder();
        builder.append("Estimate how the device \"").append(input.getDeviceName())
                .append("\" spent its time during the data gaps below.\n\n");
        builder.append("Context:\n");
        builder.append("- Report date: ")
                .append(Instant.ofEpochMilli(reportFrom.getTime())
                        .atZone(ZoneOffset.UTC).format(TIME_FORMAT))
                .append(", times are local wall-clock hours.\n");
        builder.append("- Behaviour history of this device for the covered hours (weighted average of ")
                .append("recent days):\n  ").append(profile.describeHours(firstHour, lastHour)).append('\n');
        int firstActive = profile.getFirstActiveHour();
        int lastActive = profile.getLastActiveHour();
        if (firstActive >= 0) {
            builder.append("- Typical active hours: ")
                    .append(String.format(Locale.ROOT, "%02d:00 to %02d:00", firstActive, lastActive + 1))
                    .append(".\n");
        } else {
            builder.append("- No recent history for this device.\n");
        }
        builder.append("- States: moving = driving; idle = engine on, stationary; stop = engine off.\n");
        builder.append("- A long gap means the tracker was offline (power loss or no network coverage).\n\n");

        builder.append("Gaps:\n");
        for (int index = 0; index < input.getGaps().size(); index++) {
            NoDataGap gap = input.getGaps().get(index);
            builder.append(String.format(Locale.ROOT,
                    "id %d: from %02d:%02d to %02d:%02d (%.1f hours), last state before gap: %s, "
                            + "first state after gap: %s%n",
                    index,
                    hourOfDay(gap.getStart()), minuteOfHour(gap.getStart()),
                    hourOfDay(gap.getEnd()), minuteOfHour(gap.getEnd()),
                    gap.getDuration() / 3600_000.0,
                    gap.getStateBefore() == null ? "unknown" : gap.getStateBefore(),
                    gap.getStateAfter() == null ? "unknown" : gap.getStateAfter()));
        }

        builder.append("\nDistribute each gap's duration between moving, idle and stop. Percentages of "
                + "each gap must sum to 100. Use the history and the edge states: for example a gap ending "
                + "with the engine off suggests the vehicle was switched off before the gap ended.\n");
        builder.append("Respond ONLY with JSON exactly in this shape:\n"
                + "{\"gaps\":[{\"id\":0,\"moving\":40.0,\"idle\":10.0,\"stop\":50.0,\"confidence\":70}]}");
        return builder.toString();
    }

    /**
     * Parses the model answer. Tolerates markdown code fences and whitespace.
     * Values above 1 are treated as percentages. Every entry maps a gap id
     * to [movingShare, idleShare, stopShare, confidence].
     */
    public Map<Integer, double[]> parseOpinions(String content, int gapCount) {
        Map<Integer, double[]> result = new HashMap<>();
        if (content == null || content.isBlank()) {
            return result;
        }
        String json = content.trim();
        int fence = json.indexOf("```");
        if (fence >= 0) {
            int start = json.indexOf('{', fence);
            int end = json.lastIndexOf('}');
            if (start >= 0 && end > start) {
                json = json.substring(start, end + 1);
            }
        } else {
            int start = json.indexOf('{');
            int end = json.lastIndexOf('}');
            if (start >= 0 && end > start) {
                json = json.substring(start, end + 1);
            }
        }
        try {
            var reader = jakarta.json.Json.createReader(new StringReader(json));
            var root = reader.readObject();
            var gaps = root.getJsonArray("gaps");
            if (gaps == null) {
                return result;
            }
            for (JsonValue value : gaps) {
                var gapJson = (JsonObject) value;
                int id = gapJson.getInt("id", -1);
                if (id < 0 || id >= gapCount) {
                    continue;
                }
                double moving = percent(gapJson, "moving");
                double idle = percent(gapJson, "idle");
                double stop = percent(gapJson, "stop");
                double total = moving + idle + stop;
                double[] opinion = new double[4];
                if (total > 0) {
                    opinion[0] = moving / total;
                    opinion[1] = idle / total;
                    opinion[2] = stop / total;
                } else {
                    opinion[0] = opinion[1] = opinion[2] = 1 / 3.0;
                }
                double confidence = percent(gapJson, "confidence");
                opinion[3] = Math.max(0.05, Math.min(0.95, confidence / 100));
                result.put(id, opinion);
            }
        } catch (Exception e) {
            LOGGER.warn("Unparsable LLM answer", e);
        }
        return result;
    }

    private double percent(JsonObject object, String key) {
        if (!object.containsKey(key)) {
            return 0;
        }
        try {
            double value = object.getJsonNumber(key).doubleValue();
            return value > 1 ? value : value * 100;
        } catch (Exception e) {
            return 0;
        }
    }

    /**
     * Blends the statistical draft with the model opinion according to the
     * configured strategy. A missing opinion keeps the statistical answer with
     * a small confidence penalty.
     */
    GapEstimate merge(GapEstimate statistical, double[] opinion, PerformanceAiSettings settings) {
        long duration = statistical.getMovingDuration() + statistical.getIdleDuration()
                + statistical.getStopDuration();
        if (opinion == null) {
            return new GapEstimate(statistical.getMovingDuration(), statistical.getIdleDuration(),
                    statistical.getStopDuration(), Math.max(0.1, statistical.getConfidence() * 0.8),
                    GapEstimate.SOURCE_STATISTICAL, statistical.getMovingSpeedKnots());
        }

        String strategy = settings.getStrategy();
        double llmWeight = PerformanceAiSettings.STRATEGY_LLM.equals(strategy)
                ? 1.0
                : HYBRID_LLM_WEIGHT;
        if (llmWeight > 1) {
            llmWeight = 1;
        }

        double statMoving = duration > 0 ? statistical.getMovingDuration() / (double) duration : 0;
        double statIdle = duration > 0 ? statistical.getIdleDuration() / (double) duration : 0;
        double statStop = duration > 0 ? statistical.getStopDuration() / (double) duration : 0;

        double moving = statMoving * (1 - llmWeight) + opinion[0] * llmWeight;
        double idle = statIdle * (1 - llmWeight) + opinion[1] * llmWeight;
        double stop = statStop * (1 - llmWeight) + opinion[2] * llmWeight;

        double confidence = statistical.getConfidence() * (1 - llmWeight)
                + opinion[3] * llmWeight;

        long[] split = splitDuration(duration, new double[] {moving, idle, stop});
        return new GapEstimate(split[0], split[1], split[2], confidence,
                llmWeight >= 1 ? GapEstimate.SOURCE_LLM : GapEstimate.SOURCE_HYBRID,
                statistical.getMovingSpeedKnots());
    }

    // ------------------------------------------------------------------
    // Time helpers (device wall-clock time as stored in fixTime)
    // ------------------------------------------------------------------

    static int hourOfDay(long time) {
        return (int) (Math.floorDiv(time, 3_600_000L) % 24);
    }

    static int minuteOfHour(long time) {
        return (int) ((time % 3_600_000L) / 60_000L);
    }

    static long nextHourBoundary(long time) {
        return (time / 3_600_000L + 1) * 3_600_000L;
    }

}
