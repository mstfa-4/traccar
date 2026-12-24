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

import java.util.Locale;

/**
 * Hour-of-day behaviour profile of one device, built from the last N days of
 * history before the report range. For every hour of the day it accumulates
 * the weighted time the device spent moving / idle / stopped (weighted by
 * recency: yesterday counts more than two weeks ago), plus the distance
 * travelled, so the statistical estimator can answer the question "what does
 * this device usually do between 10:00 and 13:00?".
 *
 * Times are stored in seconds; weights are dimensionless multipliers.
 */
public class DeviceBehaviourProfile {

    public static final int HOURS = 24;

    private final double[] movingSeconds = new double[HOURS];
    private final double[] idleSeconds = new double[HOURS];
    private final double[] stopSeconds = new double[HOURS];
    private final double[] distanceMeters = new double[HOURS];

    /** Number of distinct days that contributed at least one interval. */
    private int activeHistoryDays;

    public void addSample(int hourOfDay, String state, double seconds, double weight, double distance) {
        int hour = ((hourOfDay % HOURS) + HOURS) % HOURS;
        double weighted = seconds * weight;
        switch (state) {
            case NoDataGap.STATE_MOVING -> movingSeconds[hour] += weighted;
            case NoDataGap.STATE_STOP -> stopSeconds[hour] += weighted;
            default -> idleSeconds[hour] += weighted;
        }
        distanceMeters[hour] += distance * weight;
    }

    public void addActiveHistoryDay() {
        activeHistoryDays++;
    }

    public int getActiveHistoryDays() {
        return activeHistoryDays;
    }

    public double getTotal(int hourOfDay) {
        return movingSeconds[hourOfDay] + idleSeconds[hourOfDay] + stopSeconds[hourOfDay];
    }

    public double getTotal() {
        double total = 0;
        for (int hour = 0; hour < HOURS; hour++) {
            total += getTotal(hour);
        }
        return total;
    }

    public double getMoving(int hourOfDay) {
        return movingSeconds[hourOfDay];
    }

    public double getIdle(int hourOfDay) {
        return idleSeconds[hourOfDay];
    }

    public double getStop(int hourOfDay) {
        return stopSeconds[hourOfDay];
    }

    public double getMovingTotal() {
        double total = 0;
        for (int hour = 0; hour < HOURS; hour++) {
            total += movingSeconds[hour];
        }
        return total;
    }

    public double getDistanceTotal() {
        double total = 0;
        for (int hour = 0; hour < HOURS; hour++) {
            total += distanceMeters[hour];
        }
        return total;
    }

    /**
     * Average speed while moving, in knots, derived from the profile. Returns
     * zero when there is no moving history.
     */
    public double getMovingSpeedKnots() {
        double moving = getMovingTotal();
        if (moving <= 0) {
            return 0;
        }
        double metersPerSecond = getDistanceTotal() / moving;
        return metersPerSecond * 1.94384;
    }

    /**
     * Shares (0..1) of moving / idle / stop for one hour of the day. Falls
     * back to the whole-day distribution when the hour has no data, and to an
     * equal split when there is no data at all.
     */
    public double[] getShares(int hourOfDay) {
        double moving = movingSeconds[hourOfDay];
        double idle = idleSeconds[hourOfDay];
        double stop = stopSeconds[hourOfDay];
        double total = moving + idle + stop;
        if (total <= 0) {
            moving = getMovingTotal();
            stop = 0;
            for (double value : stopSeconds) {
                stop += value;
            }
            idle = getTotal() - moving - stop;
            total = moving + idle + stop;
            if (total <= 0) {
                return new double[] {1 / 3.0, 1 / 3.0, 1 / 3.0};
            }
        }
        return new double[] {moving / total, idle / total, stop / total};
    }

    /**
     * How much observed history backs one hour of the day: 1.0 when the
     * bucket contains at least one full hour of weighted observations.
     */
    public double getCoverage(int hourOfDay) {
        return Math.min(1, getTotal(hourOfDay) / 3600);
    }

    /** Compact human-readable per-hour summary, used for the LLM prompt. */
    public String describeHours(int fromHour, int toHour) {
        StringBuilder builder = new StringBuilder();
        for (int hour = fromHour; hour <= toHour; hour++) {
            double[] shares = getShares(hour);
            if (builder.length() > 0) {
                builder.append("; ");
            }
            builder.append(String.format(Locale.ROOT, "hour %02d: moving %.0f%%, idle %.0f%%, stop %.0f%%",
                    hour, shares[0] * 100, shares[1] * 100, shares[2] * 100));
        }
        return builder.toString();
    }

    /** First hour of the day with meaningful activity (or -1). */
    public int getFirstActiveHour() {
        for (int hour = 0; hour < HOURS; hour++) {
            if (getTotal(hour) > 300) {
                return hour;
            }
        }
        return -1;
    }

    /** Last hour of the day with meaningful activity (or -1). */
    public int getLastActiveHour() {
        for (int hour = HOURS - 1; hour >= 0; hour--) {
            if (getTotal(hour) > 300) {
                return hour;
            }
        }
        return -1;
    }

}
