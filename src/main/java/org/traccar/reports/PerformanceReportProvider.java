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
import org.traccar.helper.UnitsConverter;
import org.traccar.helper.model.AttributeUtil;
import org.traccar.helper.model.DeviceUtil;
import org.traccar.helper.model.PositionUtil;
import org.traccar.model.Device;
import org.traccar.model.Group;
import org.traccar.model.Position;
import org.traccar.model.User;
import org.traccar.reports.ai.GapEstimate;
import org.traccar.reports.ai.IntervalClassifier;
import org.traccar.reports.ai.NoDataGap;
import org.traccar.reports.ai.PerformanceAiSettings;
import org.traccar.reports.ai.PerformanceGapEstimator;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * "Performance" report: aggregate device activity statistics (moving, idle,
 * power-on, switched-off and no-data durations plus distance and speeds) for
 * the selected devices inside the selected date range.
 *
 * Two modes are available:
 * - the real report is computed purely from the positions stored in the
 *   database;
 * - the analytical report additionally covers the no-data intervals with a
 *   probabilistic estimate (see {@link PerformanceGapEstimator}): every gap
 *   longer than the no-data threshold, including the time before the first
 *   and after the last position, is redistributed between moving / idle /
 * stop based on the device's own behaviour history and, when configured, the
 * local language model. Estimated portions are tracked in separate fields
 * so the report stays transparent.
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
    private final PerformanceGapEstimator gapEstimator;

    @Inject
    public PerformanceReportProvider(
            Config config, ReportUtils reportUtils, PermissionsService permissionsService,
            Storage storage, PerformanceGapEstimator gapEstimator) {
        this.config = config;
        this.reportUtils = reportUtils;
        this.permissionsService = permissionsService;
        this.storage = storage;
        this.gapEstimator = gapEstimator;
    }

    /**
     * Everything the analytical pass needs about one device: the report row,
     * the detected no-data gaps and the classification thresholds used for it.
     */
    private record DeviceCalculation(
            PerformanceReportItem item,
            List<NoDataGap> gaps,
            long noDataThreshold,
            double speedThreshold,
            double motionDistance,
            boolean ignoreOdometer) {

        private DeviceCalculation() {
            this(new PerformanceReportItem(), new ArrayList<>(), 0, 0, 0, false);
        }

    }

    /**
     * Detects real motion for the interval that follows the given position.
     * Delegates to the shared classifier, see {@link IntervalClassifier#isMoving}.
     */
    private boolean isMoving(Position previous, Position current, double speedThreshold, double distanceThreshold) {
        return IntervalClassifier.isMoving(previous, current, speedThreshold, distanceThreshold);
    }

    private DeviceCalculation calculateDeviceResult(
            Device device, String groupName, Date from, Date to) throws StorageException {

        var attributeProvider = new AttributeUtil.StorageProvider(config, storage, permissionsService, device);
        TripsConfig tripsConfig = new TripsConfig(attributeProvider);
        long noDataThreshold = tripsConfig.getMinimalNoDataDuration();
        boolean ignoreOdometer = tripsConfig.getIgnoreOdometer();
        double speedThreshold = AttributeUtil.lookup(attributeProvider, Keys.EVENT_MOTION_SPEED_THRESHOLD);
        double motionDistance = AttributeUtil.lookup(
                attributeProvider, Keys.REPORT_PERFORMANCE_MINIMAL_MOTION_DISTANCE).doubleValue();

        DeviceCalculation calculation = new DeviceCalculation(
                new PerformanceReportItem(), new ArrayList<>(),
                noDataThreshold, speedThreshold, motionDistance, ignoreOdometer);
        PerformanceReportItem result = calculation.item();
        result.setDeviceId(device.getId());
        result.setDeviceName(device.getName());
        result.setImei(device.getUniqueId());
        result.setGroupName(groupName);
        result.setStartTime(from);
        result.setEndTime(to);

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
                        calculation.gaps().add(new NoDataGap(
                                cursor, positionTime,
                                IntervalClassifier.stateOf(leading, speedThreshold),
                                IntervalClassifier.stateOf(position, speedThreshold)));
                    } else if (interval > noDataThreshold) {
                        // No data received during the whole gap.
                        result.setNoDataDuration(result.getNoDataDuration() + interval);
                        calculation.gaps().add(new NoDataGap(
                                cursor, positionTime,
                                IntervalClassifier.stateOf(previous, speedThreshold),
                                IntervalClassifier.stateOf(position, speedThreshold)));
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
                Position beforeGap = previous != null ? previous : leading;
                calculation.gaps().add(new NoDataGap(
                        cursor, to.getTime(),
                        IntervalClassifier.stateOf(beforeGap, speedThreshold),
                        null));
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

        return calculation;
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
        return getObjects(userId, deviceIds, groupIds, from, to, false);
    }

    /**
     * Builds the report. With {@code analytical} the no-data gaps are covered
     * by the hybrid estimator; when the AI feature is disabled on the server
     * the call silently degrades to the real report.
     */
    public Collection<PerformanceReportItem> getObjects(
            long userId, Collection<Long> deviceIds, Collection<Long> groupIds,
            Date from, Date to, boolean analytical) throws StorageException {
        reportUtils.checkPeriodLimit(from, to);

        PerformanceAiSettings settings = analytical
                ? PerformanceAiSettings.from(config, permissionsService.getServer())
                : null;
        boolean useAi = settings != null && settings.isEnabled();

        Map<Long, String> groupNames = getGroupNames(userId);
        ArrayList<PerformanceReportItem> result = new ArrayList<>();
        Map<Long, DeviceCalculation> calculations = new LinkedHashMap<>();

        for (Device device : DeviceUtil.getAccessibleDevices(storage, userId, deviceIds, groupIds)) {
            DeviceCalculation calculation = calculateDeviceResult(
                    device, groupNames.get(device.getGroupId()), from, to);
            result.add(calculation.item());
            if (useAi && !calculation.gaps().isEmpty()) {
                calculations.put(device.getId(), calculation);
            }
        }

        if (!calculations.isEmpty()) {
            List<PerformanceGapEstimator.DeviceGapInput> inputs = new ArrayList<>();
            for (DeviceCalculation calculation : calculations.values()) {
                inputs.add(new PerformanceGapEstimator.DeviceGapInput(
                        calculation.item().getDeviceId(), calculation.item().getDeviceName(),
                        calculation.gaps(), calculation.noDataThreshold(),
                        calculation.speedThreshold(), calculation.motionDistance()));
            }
            Map<Long, List<GapEstimate>> estimates =
                    gapEstimator.estimate(inputs, from, settings);
            for (PerformanceReportItem item : result) {
                DeviceCalculation calculation = calculations.get(item.getDeviceId());
                if (calculation != null) {
                    applyEstimates(item, calculation.gaps,
                            estimates.get(item.getDeviceId()), calculation.ignoreOdometer());
                }
            }
        }

        return result;
    }

    /**
     * Merges the gap estimates into one report row: the estimated durations
     * are added to moving / idle / stop, subtracted from the no-data time and
     * tracked separately, so the four main fields still add up to the whole
     * range while the estimated portion remains visible.
     */
    private void applyEstimates(PerformanceReportItem item, List<NoDataGap> gaps,
            List<GapEstimate> estimates, boolean ignoreOdometer) {
        if (estimates == null || estimates.isEmpty() || estimates.size() != gaps.size()) {
            return;
        }
        long estimatedMoving = 0;
        long estimatedIdle = 0;
        long estimatedStop = 0;
        double estimatedDistance = 0;
        double confidenceWeighted = 0;
        long covered = 0;
        for (int index = 0; index < gaps.size(); index++) {
            GapEstimate estimate = estimates.get(index);
            estimatedMoving += estimate.getMovingDuration();
            estimatedIdle += estimate.getIdleDuration();
            estimatedStop += estimate.getStopDuration();
            estimatedDistance += estimate.getEstimatedDistance();
            long gapDuration = gaps.get(index).getDuration();
            confidenceWeighted += estimate.getConfidence() * gapDuration;
            covered += gapDuration;
        }

        item.setMovingDuration(item.getMovingDuration() + estimatedMoving);
        item.setIdleDuration(item.getIdleDuration() + estimatedIdle);
        item.setStopDuration(item.getStopDuration() + estimatedStop);
        item.setNoDataDuration(Math.max(0, item.getNoDataDuration() - covered));
        item.setEstimated(true);
        item.setEstimatedNoDataDuration(covered);
        item.setEstimatedMovingDuration(estimatedMoving);
        item.setEstimatedIdleDuration(estimatedIdle);
        item.setEstimatedStopDuration(estimatedStop);

        double currentDistance = item.getDistance();
        double newDistance = ignoreOdometer
                ? currentDistance + estimatedDistance
                : Math.max(currentDistance, currentDistance + estimatedDistance);
        item.setEstimatedDistance(newDistance - currentDistance);
        item.setDistance(newDistance);

        if (covered > 0) {
            item.setEstimateConfidence(confidenceWeighted / covered);
        }
        if (item.getPowerOnDuration() > 0) {
            double poweredSeconds = item.getPowerOnDuration() / 1000.0;
            item.setAverageSpeed(UnitsConverter.knotsFromMps(item.getDistance() / poweredSeconds));
        }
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
            result.add(calculateDeviceResult(device, null, from, to).item);
        }
        return result;
    }

    public void getExcel(OutputStream outputStream,
            long userId, Collection<Long> deviceIds, Collection<Long> groupIds,
            Date from, Date to) throws StorageException, IOException {
        getExcel(outputStream, userId, deviceIds, groupIds, from, to, false);
    }

    public void getExcel(OutputStream outputStream,
            long userId, Collection<Long> deviceIds, Collection<Long> groupIds,
            Date from, Date to, boolean analytical) throws StorageException, IOException {
        Collection<PerformanceReportItem> performances =
                getObjects(userId, deviceIds, groupIds, from, to, analytical);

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
