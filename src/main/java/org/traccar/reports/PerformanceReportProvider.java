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
package org.traccar.reports;

import org.jxls.util.JxlsHelper;
import org.traccar.api.security.PermissionsService;
import org.traccar.config.Config;
import org.traccar.config.Keys;
import org.traccar.helper.DistanceCalculator;
import org.traccar.helper.UnitsConverter;
import org.traccar.helper.model.AttributeUtil;
import org.traccar.helper.model.DeviceUtil;
import org.traccar.helper.model.PositionUtil;
import org.traccar.model.Device;
import org.traccar.model.Group;
import org.traccar.model.Position;
import org.traccar.model.User;
import org.traccar.reports.common.ReportUtils;
import org.traccar.reports.common.TripsConfig;
import org.traccar.reports.model.PerformanceReportItem;
import org.traccar.storage.Storage;
import org.traccar.storage.StorageException;
import org.traccar.storage.query.Columns;
import org.traccar.storage.query.Condition;
import org.traccar.storage.query.Request;

import jakarta.inject.Inject;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;

/**
 * "Performance" report: aggregate device activity statistics (moving, idle,
 * power-on, switched-off and no-data durations plus distance and speeds) for
 * the selected devices inside the selected date range.
 *
 * Classification of every interval between consecutive positions:
 * - gap longer than the no-data threshold (attribute report.trip.minimalNoDataDuration,
 *   one hour by default), including the time before the first and after the last
 *   received position, is counted as "no data";
 * - when the device kept reporting and real motion is detected during the
 *   interval, it is counted as "moving". Motion is detected from any of:
 *   speed above the motion speed threshold (event.motion.speedThreshold), an
 *   explicit motion attribute, or the distance travelled since the previous
 *   position (the per-position distance attribute, or the geometric distance
 *   between the two fixes) above report.performance.minimalMotionDistance
 *   (50 meters by default). Motion takes precedence over the ignition state,
 *   so a machine that is relocated with the ignition off (e.g. transported on
 *   a trailer) still counts as moving;
 * - otherwise, when the device kept reporting and its position carries the
 *   ignition attribute set to false, the interval is counted as "stop" (device
 *   powered but switched off);
 * - the remaining intervals (device reporting, no motion, ignition on or
 *   unknown) are counted as "idle".
 */
public class PerformanceReportProvider {

    private final Config config;
    private final ReportUtils reportUtils;
    private final PermissionsService permissionsService;
    private final Storage storage;

    @Inject
    public PerformanceReportProvider(
            Config config, ReportUtils reportUtils, PermissionsService permissionsService, Storage storage) {
        this.config = config;
        this.reportUtils = reportUtils;
        this.permissionsService = permissionsService;
        this.storage = storage;
    }

    /**
     * Detects real motion for the interval that follows the given position.
     * The current position may be null — that is the trailing interval after
     * the last fix, where only the previous position's own indicators are
     * available.
     *
     * Many devices (e.g. heavy machinery trackers wired without a speed
     * signal) always report zero speed and never send a motion attribute, so
     * movement has to be derived from position deltas:
     * - the speed reported with the previous or the current position, above
     *   the motion threshold (event.motion.speedThreshold) — considering the
     *   current position too keeps intervals where the vehicle starts moving
     *   in the middle of them from being misclassified as stationary;
     * - an explicit motion attribute on the previous or the current position;
     * - the distance travelled since the position before the previous one
     *   (the per-position "distance" attribute maintained by DistanceHandler);
     * - the geometric displacement between the two fixes of this interval.
     *   GPS trackers with static navigation often freeze their coordinates
     *   while relocating (e.g. a machine transported on a trailer with the
     *   ignition off) and then jump, so the displacement between the endpoints
     *   of the interval is checked in addition to the previous position's own
     *   distance attribute.
     */
    private boolean isMoving(Position previous, Position current, double speedThreshold, double distanceThreshold) {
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

    private PerformanceReportItem calculateDeviceResult(
            Device device, String groupName, Date from, Date to) throws StorageException {

        PerformanceReportItem result = new PerformanceReportItem();
        result.setDeviceId(device.getId());
        result.setDeviceName(device.getName());
        result.setImei(device.getUniqueId());
        result.setGroupName(groupName);
        result.setStartTime(from);
        result.setEndTime(to);

        var attributeProvider = new AttributeUtil.StorageProvider(config, storage, permissionsService, device);
        TripsConfig tripsConfig = new TripsConfig(attributeProvider);
        long noDataThreshold = tripsConfig.getMinimalNoDataDuration();
        boolean ignoreOdometer = tripsConfig.getIgnoreOdometer();
        double speedThreshold = AttributeUtil.lookup(attributeProvider, Keys.EVENT_MOTION_SPEED_THRESHOLD);
        double motionDistance = AttributeUtil.lookup(
                attributeProvider, Keys.REPORT_PERFORMANCE_MINIMAL_MOTION_DISTANCE).doubleValue();

        Position first = null;
        Position previous = null;
        long cursor = from.getTime();

        /*
         * Last position before the range start: when the device reported
         * continuously over the midnight boundary, the leading interval
         * [00:00, first fix) is not "no data" — it has exactly the same state
         * as the fix before midnight (reporting, moving/idle/stop). Fetching it
         * fixes the previous behaviour that always counted the first interval
         * of the day as "no data" even for continuously reporting devices.
         */
        Position leading = PositionUtil.getEdgePosition(
                storage, device.getId(), new Date(0), new Date(from.getTime() - 1), true);

        try (var positions = PositionUtil.getPositionsStream(storage, device.getId(), from, to, 0, 0)) {
            for (var iterator = positions.iterator(); iterator.hasNext();) {
                Position position = iterator.next();
                long positionTime = position.getFixTime().getTime();
                long interval = positionTime - cursor;
                if (interval > 0) {
                    if (previous == null && leading != null && leading.getFixTime().getTime() < from.getTime()
                            && interval <= noDataThreshold) {
                        // The device was reporting right before the range started;
                        // classify the leading interval by the last pre-range fix.
                        if (isMoving(leading, position, speedThreshold, motionDistance)) {
                            result.setMovingDuration(result.getMovingDuration() + interval);
                        } else if (leading.hasAttribute(Position.KEY_IGNITION)
                                && !leading.getBoolean(Position.KEY_IGNITION)) {
                            result.setStopDuration(result.getStopDuration() + interval);
                        } else {
                            result.setIdleDuration(result.getIdleDuration() + interval);
                        }
                    } else if (previous == null) {
                        // No fix before the range: nothing received between the
                        // start of the range and the first fix.
                        result.setNoDataDuration(result.getNoDataDuration() + interval);
                    } else if (interval > noDataThreshold) {
                        // No data received during the whole gap.
                        result.setNoDataDuration(result.getNoDataDuration() + interval);
                    } else if (isMoving(previous, position, speedThreshold, motionDistance)) {
                        // Real movement wins over the ignition state, so a
                        // machine relocated with the ignition off (e.g. on a
                        // trailer) still counts as moving.
                        result.setMovingDuration(result.getMovingDuration() + interval);
                    } else if (previous.hasAttribute(Position.KEY_IGNITION)
                            && !previous.getBoolean(Position.KEY_IGNITION)) {
                        // Device kept reporting, but ignition was off.
                        result.setStopDuration(result.getStopDuration() + interval);
                    } else {
                        result.setIdleDuration(result.getIdleDuration() + interval);
                    }
                }
                if (position.getSpeed() > result.getMaxSpeed()) {
                    result.setMaxSpeed(position.getSpeed());
                }
                if (first == null) {
                    first = position;
                }
                previous = position;
                cursor = positionTime;
            }
        }

        /*
         * Trailing interval [last fix, end of range]: when the gap is within
         * the reporting threshold the device was still reporting normally, so
         * the interval is classified by the state of the last fix instead of
         * being blanket-counted as "no data" (e.g. the dashboard queries up to
         * "now" — the last minutes of live activity are real moving/idle time,
         * not missing data). Only gaps longer than the threshold (device
         * actually went offline) count as no data.
         */
        long trailing = to.getTime() - cursor;
        if (trailing > 0) {
            if (previous != null && trailing <= noDataThreshold) {
                if (isMoving(previous, null, speedThreshold, motionDistance)) {
                    result.setMovingDuration(result.getMovingDuration() + trailing);
                } else if (previous.hasAttribute(Position.KEY_IGNITION)
                        && !previous.getBoolean(Position.KEY_IGNITION)) {
                    result.setStopDuration(result.getStopDuration() + trailing);
                } else {
                    result.setIdleDuration(result.getIdleDuration() + trailing);
                }
            } else {
                result.setNoDataDuration(result.getNoDataDuration() + trailing);
            }
        }

        if (first != null && previous != null) {
            result.setDistance(Math.max(0, PositionUtil.calculateDistance(first, previous, !ignoreOdometer)));
            // Average speed over the whole powered-on time (moving + idle).
            // Deriving it from the moving time alone would overstate the
            // value whenever the GPS buffers positions and reports them in a
            // burst (short moving time for the same distance).
            if (result.getPowerOnDuration() > 0) {
                double poweredSeconds = result.getPowerOnDuration() / 1000.0;
                result.setAverageSpeed(UnitsConverter.knotsFromMps(result.getDistance() / poweredSeconds));
            }
        }

        return result;
    }

    private Map<Long, String> getGroupNames(long userId) throws StorageException {
        Map<Long, String> groupNames = new HashMap<>();
        var groups = storage.getObjects(Group.class, new Request(
                new Columns.All(),
                new Condition.Permission(User.class, userId, Group.class)));
        for (Group group : groups) {
            groupNames.put(group.getId(), group.getName());
        }
        return groupNames;
    }

    public Collection<PerformanceReportItem> getObjects(
            long userId, Collection<Long> deviceIds, Collection<Long> groupIds,
            Date from, Date to) throws StorageException {
        reportUtils.checkPeriodLimit(from, to);

        Map<Long, String> groupNames = getGroupNames(userId);
        ArrayList<PerformanceReportItem> result = new ArrayList<>();
        for (Device device : DeviceUtil.getAccessibleDevices(storage, userId, deviceIds, groupIds)) {
            result.add(calculateDeviceResult(device, groupNames.get(device.getGroupId()), from, to));
        }
        return result;
    }

    /**
     * Same computation as {@link #getObjects(long, Collection, Collection, Date, Date)}
     * but for an explicit device list, without any user permission filtering.
     * Intended for the trusted machine-to-machine external API
     * (Keyhan integration) which performs its own authentication and resolves
     * devices by machine coding / IMEI directly.
     */
    public Collection<PerformanceReportItem> getObjectsByDevices(
            Collection<Device> devices, Date from, Date to) throws StorageException {
        reportUtils.checkPeriodLimit(from, to);

        ArrayList<PerformanceReportItem> result = new ArrayList<>();
        for (Device device : devices) {
            result.add(calculateDeviceResult(device, null, from, to));
        }
        return result;
    }

    public void getExcel(OutputStream outputStream,
            long userId, Collection<Long> deviceIds, Collection<Long> groupIds,
            Date from, Date to) throws StorageException, IOException {
        Collection<PerformanceReportItem> performances = getObjects(userId, deviceIds, groupIds, from, to);

        File file = Paths.get(config.getString(Keys.TEMPLATES_ROOT), "export", "performance.xlsx").toFile();
        try (InputStream inputStream = new FileInputStream(file)) {
            var context = reportUtils.initializeContext(userId);
            context.putVar("performances", performances);
            context.putVar("from", from);
            context.putVar("to", to);
            JxlsHelper.getInstance().setUseFastFormulaProcessor(false)
                    .processTemplate(inputStream, outputStream, context);
        }
    }
}
