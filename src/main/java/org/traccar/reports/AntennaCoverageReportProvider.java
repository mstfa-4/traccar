/*
 * Copyright 2026 OpenAI
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.reports;

import org.traccar.helper.model.DeviceUtil;
import org.traccar.model.Device;
import org.traccar.model.Group;
import org.traccar.model.Position;
import org.traccar.reports.common.ReportUtils;
import org.traccar.reports.model.AntennaCoverageReport;
import org.traccar.reports.model.AntennaCoverageReportItem;
import org.traccar.storage.Storage;
import org.traccar.storage.StorageException;
import org.traccar.storage.query.Columns;
import org.traccar.storage.query.Condition;
import org.traccar.storage.query.Request;

import jakarta.inject.Inject;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

public class AntennaCoverageReportProvider {

    private final Storage storage;
    private final ReportUtils reportUtils;

    @Inject
    public AntennaCoverageReportProvider(Storage storage, ReportUtils reportUtils) {
        this.storage = storage;
        this.reportUtils = reportUtils;
    }

    public AntennaCoverageReport getObjects(
            long userId, Collection<Long> deviceIds, Collection<Long> groupIds, Date from, Date to)
            throws StorageException {
        if (from == null || to == null || to.before(from)) {
            throw new IllegalArgumentException("A valid from and to date range is required");
        }
        reportUtils.checkPeriodLimit(from, to);

        // Count all stored position records in one streaming query. The maximum is
        // deliberately global so every displayed percentage has the same baseline.
        Map<Long, Long> recordCounts = new HashMap<>();
        try (var positions = storage.getObjectsStream(Position.class, new Request(
                new Columns.Include("deviceId"), new Condition.Between("fixTime", from, to)))) {
            positions.forEach(position -> recordCounts.merge(position.getDeviceId(), 1L, Long::sum));
        }

        List<Device> allDevices = storage.getObjects(Device.class, new Request(new Columns.All())).stream()
                .sorted(Comparator.comparing(Device::getName, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER))
                        .thenComparingLong(Device::getId))
                .toList();

        Device maximumDevice = null;
        Device minimumDevice = null;
        long maximumCount = 0;
        long minimumCount = Long.MAX_VALUE;
        for (Device device : allDevices) {
            long count = recordCounts.getOrDefault(device.getId(), 0L);
            if (maximumDevice == null || count > maximumCount) {
                maximumDevice = device;
                maximumCount = count;
            }
            // Zero-record devices must not become the minimum. The report's
            // minimum represents the lowest positive record count in the range.
            if (count > 0 && (minimumDevice == null || count < minimumCount)) {
                minimumDevice = device;
                minimumCount = count;
            }
        }

        // Capture the global baseline in an effectively-final local for the lambda below.
        final long coverageBaseline = maximumCount;

        List<Long> selectedDeviceIds = deviceIds != null ? List.copyOf(deviceIds) : List.of();
        List<Long> selectedGroupIds = groupIds != null ? List.copyOf(groupIds) : List.of();
        Collection<Device> visibleDevices = DeviceUtil.getAccessibleDevices(
                storage, userId, List.of(), List.of());
        Set<Long> visibleDeviceIds = visibleDevices.stream().map(Device::getId).collect(Collectors.toSet());
        Collection<Device> selectedDevices = DeviceUtil.getAccessibleDevices(
                storage, userId, selectedDeviceIds, selectedGroupIds);

        Map<Long, String> groupNames = storage.getObjects(Group.class, new Request(new Columns.All())).stream()
                .collect(Collectors.toMap(Group::getId, Group::getName, (first, second) -> first));

        List<AntennaCoverageReportItem> items = new ArrayList<>();
        selectedDevices.stream()
                .sorted(Comparator.comparing(Device::getName, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER))
                        .thenComparingLong(Device::getId))
                .forEach(device -> {
                    long count = recordCounts.getOrDefault(device.getId(), 0L);
                    AntennaCoverageReportItem item = new AntennaCoverageReportItem();
                    item.setDeviceId(device.getId());
                    item.setDeviceName(device.getName());
                    item.setGroupName(groupNames.getOrDefault(device.getGroupId(), ""));
                    item.setFrom(from);
                    item.setTo(to);
                    item.setRecordCount(count);
                    item.setCoveragePercent(coverageBaseline > 0 ? count * 100.0 / coverageBaseline : 0.0);
                    items.add(item);
                });

        AntennaCoverageReport result = new AntennaCoverageReport();
        result.setItems(items);
        result.setMaximumRecordCount(maximumCount);
        result.setMaximumDeviceName(
                maximumDevice != null && visibleDeviceIds.contains(maximumDevice.getId())
                        ? maximumDevice.getName() : null);
        result.setMinimumRecordCount(minimumDevice != null ? minimumCount : null);
        result.setMinimumDeviceName(
                minimumDevice != null && visibleDeviceIds.contains(minimumDevice.getId())
                        ? minimumDevice.getName() : null);
        return result;
    }
}
