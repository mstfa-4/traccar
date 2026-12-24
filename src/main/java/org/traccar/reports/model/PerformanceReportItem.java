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
package org.traccar.reports.model;

import java.util.Date;

/**
 * One row of the "Performance" report: aggregate device activity statistics for
 * the selected date range. All durations are in milliseconds, distance in
 * meters and speeds in knots (standard Traccar internal units).
 */
public class PerformanceReportItem {

    private long deviceId;

    public long getDeviceId() {
        return deviceId;
    }

    public void setDeviceId(long deviceId) {
        this.deviceId = deviceId;
    }

    private String deviceName;

    public String getDeviceName() {
        return deviceName;
    }

    public void setDeviceName(String deviceName) {
        this.deviceName = deviceName;
    }

    private String imei;

    public String getImei() {
        return imei;
    }

    public void setImei(String imei) {
        this.imei = imei;
    }

    private String groupName;

    public String getGroupName() {
        return groupName;
    }

    public void setGroupName(String groupName) {
        this.groupName = groupName;
    }

    private Date startTime;

    public Date getStartTime() {
        return startTime;
    }

    public void setStartTime(Date startTime) {
        this.startTime = startTime;
    }

    private Date endTime;

    public Date getEndTime() {
        return endTime;
    }

    public void setEndTime(Date endTime) {
        this.endTime = endTime;
    }

    /**
     * Total time inside the range when the device was powered and moving
     * (ignition on / reporting and motion detected).
     */
    private long movingDuration;

    public long getMovingDuration() {
        return movingDuration;
    }

    public void setMovingDuration(long movingDuration) {
        this.movingDuration = movingDuration;
    }

    /**
     * Total time inside the range when the device was powered but stationary
     * (ignition on / reporting and no motion).
     */
    private long idleDuration;

    public long getIdleDuration() {
        return idleDuration;
    }

    public void setIdleDuration(long idleDuration) {
        this.idleDuration = idleDuration;
    }

    /**
     * Power-on duration: moving + idle time (the whole time the device was
     * powered and communicating while classified as "on").
     */
    public long getPowerOnDuration() {
        return movingDuration + idleDuration;
    }

    /**
     * Total time inside the range when the device was powered but switched off
     * (device kept reporting data with the ignition attribute set to false).
     */
    private long stopDuration;

    public long getStopDuration() {
        return stopDuration;
    }

    public void setStopDuration(long stopDuration) {
        this.stopDuration = stopDuration;
    }

    /**
     * Total time inside the range when the device did not send any data to the
     * server: the period before the first and after the last received position
     * plus every gap between consecutive positions longer than the configured
     * no-data threshold.
     */
    private long noDataDuration;

    public long getNoDataDuration() {
        return noDataDuration;
    }

    public void setNoDataDuration(long noDataDuration) {
        this.noDataDuration = noDataDuration;
    }

    private double distance; // meters

    public double getDistance() {
        return distance;
    }

    public void setDistance(double distance) {
        this.distance = distance;
    }

    private double averageSpeed; // knots

    public double getAverageSpeed() {
        return averageSpeed;
    }

    public void setAverageSpeed(double averageSpeed) {
        this.averageSpeed = averageSpeed;
    }

    private double maxSpeed; // knots

    public double getMaxSpeed() {
        return maxSpeed;
    }

    public void setMaxSpeed(double maxSpeed) {
        this.maxSpeed = maxSpeed;
    }

    /*
     * Analytical (AI-estimated) additions. In the analytical mode the original
     * no-data time is redistributed into moving / idle / stop according to the
     * estimation, so the four main duration fields always add up to the whole
     * range. The fields below keep the estimation transparent: how much
     * no-data time was covered, how it was split, and how confident the
     * estimator was.
     */

    /**
     * True when this row was produced by the analytical mode and contains at
     * least one estimated interval. Real-data rows keep it false.
     */
    private boolean estimated;

    public boolean getEstimated() {
        return estimated;
    }

    public void setEstimated(boolean estimated) {
        this.estimated = estimated;
    }

    /**
     * Portion of the original no-data time that the estimator was able to
     * cover (in milliseconds). The remaining uncovered time stays in the
     * noDataDuration field.
     */
    private long estimatedNoDataDuration;

    public long getEstimatedNoDataDuration() {
        return estimatedNoDataDuration;
    }

    public void setEstimatedNoDataDuration(long estimatedNoDataDuration) {
        this.estimatedNoDataDuration = estimatedNoDataDuration;
    }

    /**
     * Moving time that came from the estimation (subset of movingDuration).
     */
    private long estimatedMovingDuration;

    public long getEstimatedMovingDuration() {
        return estimatedMovingDuration;
    }

    public void setEstimatedMovingDuration(long estimatedMovingDuration) {
        this.estimatedMovingDuration = estimatedMovingDuration;
    }

    /**
     * Idle time that came from the estimation (subset of idleDuration).
     */
    private long estimatedIdleDuration;

    public long getEstimatedIdleDuration() {
        return estimatedIdleDuration;
    }

    public void setEstimatedIdleDuration(long estimatedIdleDuration) {
        this.estimatedIdleDuration = estimatedIdleDuration;
    }

    /**
     * Stop time that came from the estimation (subset of stopDuration).
     */
    private long estimatedStopDuration;

    public long getEstimatedStopDuration() {
        return estimatedStopDuration;
    }

    public void setEstimatedStopDuration(long estimatedStopDuration) {
        this.estimatedStopDuration = estimatedStopDuration;
    }

    /**
     * Distance that came from the estimation, in meters (subset of distance).
     */
    private double estimatedDistance;

    public double getEstimatedDistance() {
        return estimatedDistance;
    }

    public void setEstimatedDistance(double estimatedDistance) {
        this.estimatedDistance = estimatedDistance;
    }

    /**
     * Overall confidence of the estimation, 0.0 to 1.0. Derived from the
     * amount of historical data backing the estimate and from whether the
     * language model confirmed the statistical draft.
     */
    private double estimateConfidence;

    public double getEstimateConfidence() {
        return estimateConfidence;
    }

    public void setEstimateConfidence(double estimateConfidence) {
        this.estimateConfidence = estimateConfidence;
    }

}
