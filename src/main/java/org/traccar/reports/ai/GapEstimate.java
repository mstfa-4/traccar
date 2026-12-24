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

/**
 * Estimation result for a single no-data gap: how the missing duration is
 * split between moving / idle / stop, plus a confidence value and the source
 * of the estimate ("statistical", "llm" or "hybrid").
 *
 * The three durations always add up exactly to the gap duration.
 */
public class GapEstimate {

    public static final String SOURCE_STATISTICAL = "statistical";
    public static final String SOURCE_LLM = "llm";
    public static final String SOURCE_HYBRID = "hybrid";

    private final long movingDuration;
    private final long idleDuration;
    private final long stopDuration;
    private final double confidence;
    private final String source;

    /**
     * Estimated average speed while moving during the gap, in knots. Used to
     * derive the estimated distance; zero when no moving time was estimated.
     */
    private final double movingSpeedKnots;

    public GapEstimate(long movingDuration, long idleDuration, long stopDuration,
            double confidence, String source, double movingSpeedKnots) {
        this.movingDuration = movingDuration;
        this.idleDuration = idleDuration;
        this.stopDuration = stopDuration;
        this.confidence = Math.max(0, Math.min(1, confidence));
        this.source = source;
        this.movingSpeedKnots = movingSpeedKnots;
    }

    public long getMovingDuration() {
        return movingDuration;
    }

    public long getIdleDuration() {
        return idleDuration;
    }

    public long getStopDuration() {
        return stopDuration;
    }

    public double getConfidence() {
        return confidence;
    }

    public String getSource() {
        return source;
    }

    public double getMovingSpeedKnots() {
        return movingSpeedKnots;
    }

    /**
     * Estimated travelled distance in meters: moving time multiplied by the
     * historical average moving speed.
     */
    public double getEstimatedDistance() {
        double metersPerSecond = movingSpeedKnots / 1.94384;
        return movingDuration / 1000.0 * metersPerSecond;
    }

}
