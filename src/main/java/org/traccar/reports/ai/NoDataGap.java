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
 * One interval inside the report range where the device did not send any data
 * (gap longer than the no-data threshold, including the intervals before the
 * first and after the last position). Carries the classification of the fixes
 * surrounding the gap so the estimator knows the state of the device right
 * before it went silent and right after it came back.
 *
 * All timestamps are epoch milliseconds in the position time space used by
 * the performance report (device wall-clock time as stored in the database).
 */
public class NoDataGap {

    public static final String STATE_MOVING = "moving";
    public static final String STATE_IDLE = "idle";
    public static final String STATE_STOP = "stop";

    private final long start;
    private final long end;

    /**
     * Classification of the last fix before the gap, null when the gap starts
     * at the beginning of the range and no earlier fix exists at all.
     */
    private final String stateBefore;

    /**
     * Classification of the first fix after the gap, null when the gap ends at
     * the end of the range and no later fix exists.
     */
    private final String stateAfter;

    public NoDataGap(long start, long end, String stateBefore, String stateAfter) {
        this.start = start;
        this.end = end;
        this.stateBefore = stateBefore;
        this.stateAfter = stateAfter;
    }

    public long getStart() {
        return start;
    }

    public long getEnd() {
        return end;
    }

    public long getDuration() {
        return end - start;
    }

    public String getStateBefore() {
        return stateBefore;
    }

    public String getStateAfter() {
        return stateAfter;
    }

    /**
     * Hour of the day (device wall clock) in which the gap started. Used for
     * the hour-of-day behaviour profile lookup.
     */
    public int startHourOfDay() {
        return hourOfDay(start);
    }

    public int endHourOfDay() {
        return hourOfDay(end);
    }

    private static int hourOfDay(long time) {
        long hours = Math.floorDiv(time, 3600_000L);
        return (int) (hours % 24);
    }

    @Override
    public String toString() {
        return "NoDataGap{" + start + ".." + end + " (" + (getDuration() / 3600_000.0)
                + " h), before=" + stateBefore + ", after=" + stateAfter + '}';
    }

}
