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

import org.traccar.helper.DistanceCalculator;
import org.traccar.model.Position;

/**
 * Shared interval classification used by both the real performance report and
 * the analytical history profile, so that a historical hour is classified with
 * exactly the same rules as the report itself.
 */
public final class IntervalClassifier {

    private IntervalClassifier() {
    }

    /**
     * Detects real motion for the interval that follows the given position.
     * Mirrors the logic of the performance report: speed or motion attribute
     * on either endpoint, per-position distance attribute, or the geometric
     * displacement between the two fixes.
     */
    public static boolean isMoving(
            Position previous, Position current, double speedThreshold, double distanceThreshold) {
        if (previous.getSpeed() > speedThreshold) {
            return true;
        }
        if (previous.hasAttribute(Position.KEY_MOTION) && previous.getBoolean(Position.KEY_MOTION)) {
            return true;
        }
        if (current != null) {
            if (current.getSpeed() > speedThreshold) {
                return true;
            }
            if (current.hasAttribute(Position.KEY_MOTION) && current.getBoolean(Position.KEY_MOTION)) {
                return true;
            }
        }
        if (previous.hasAttribute(Position.KEY_DISTANCE)
                && previous.getDouble(Position.KEY_DISTANCE) > distanceThreshold) {
            return true;
        }
        if (current == null) {
            return false;
        }
        return previous.getValid() && current.getValid()
                && DistanceCalculator.distance(previous, current) > distanceThreshold;
    }

    /**
     * Classification of a single position (used for the states around a gap):
     * moving when the fix itself shows motion, stop when the ignition
     * attribute is explicitly off, idle otherwise.
     */
    public static String stateOf(Position position, double speedThreshold) {
        if (position == null) {
            return null;
        }
        if (position.getSpeed() > speedThreshold
                || position.hasAttribute(Position.KEY_MOTION) && position.getBoolean(Position.KEY_MOTION)) {
            return NoDataGap.STATE_MOVING;
        }
        if (position.hasAttribute(Position.KEY_IGNITION) && !position.getBoolean(Position.KEY_IGNITION)) {
            return NoDataGap.STATE_STOP;
        }
        return NoDataGap.STATE_IDLE;
    }

    /**
     * Classification of the interval that follows the given position, using
     * the same precedence as the performance report: no data (null), moving,
     * stop (ignition off), idle.
     */
    public static String classifyInterval(
            Position previous, Position current, long interval,
            long noDataThreshold, double speedThreshold, double distanceThreshold) {
        if (interval > noDataThreshold) {
            return null;
        }
        if (isMoving(previous, current, speedThreshold, distanceThreshold)) {
            return NoDataGap.STATE_MOVING;
        }
        if (previous.hasAttribute(Position.KEY_IGNITION) && !previous.getBoolean(Position.KEY_IGNITION)) {
            return NoDataGap.STATE_STOP;
        }
        return NoDataGap.STATE_IDLE;
    }

}
