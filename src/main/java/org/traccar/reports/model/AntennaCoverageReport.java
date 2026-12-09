/*
 * Copyright 2026 OpenAI
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.reports.model;

import java.util.List;

public class AntennaCoverageReport {

    private List<AntennaCoverageReportItem> items;
    private long maximumRecordCount;
    private String maximumDeviceName;
    private long minimumRecordCount;
    private String minimumDeviceName;

    public List<AntennaCoverageReportItem> getItems() {
        return items;
    }

    public void setItems(List<AntennaCoverageReportItem> items) {
        this.items = items;
    }

    public long getMaximumRecordCount() {
        return maximumRecordCount;
    }

    public void setMaximumRecordCount(long maximumRecordCount) {
        this.maximumRecordCount = maximumRecordCount;
    }

    public String getMaximumDeviceName() {
        return maximumDeviceName;
    }

    public void setMaximumDeviceName(String maximumDeviceName) {
        this.maximumDeviceName = maximumDeviceName;
    }

    public long getMinimumRecordCount() {
        return minimumRecordCount;
    }

    public void setMinimumRecordCount(long minimumRecordCount) {
        this.minimumRecordCount = minimumRecordCount;
    }

    public String getMinimumDeviceName() {
        return minimumDeviceName;
    }

    public void setMinimumDeviceName(String minimumDeviceName) {
        this.minimumDeviceName = minimumDeviceName;
    }
}
