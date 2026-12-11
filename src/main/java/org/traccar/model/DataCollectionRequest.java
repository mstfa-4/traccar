/*
 * Copyright 2026 OpenAI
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
package org.traccar.model;

import org.traccar.storage.StorageName;

import java.util.Date;

@StorageName("tc_data_collection_requests")
public class DataCollectionRequest extends BaseModel {

    public static final String REQUEST_ID_ATTRIBUTE = "dataCollectionRequestId";

    private long deviceId;

    public long getDeviceId() {
        return deviceId;
    }

    public void setDeviceId(long deviceId) {
        this.deviceId = deviceId;
    }

    private Date requestedAt;

    public Date getRequestedAt() {
        return requestedAt;
    }

    public void setRequestedAt(Date requestedAt) {
        this.requestedAt = requestedAt;
    }

    private String protocol;

    public String getProtocol() {
        return protocol;
    }

    public void setProtocol(String protocol) {
        this.protocol = protocol;
    }

    private String deviceModel;

    public String getDeviceModel() {
        return deviceModel;
    }

    public void setDeviceModel(String deviceModel) {
        this.deviceModel = deviceModel;
    }

    private String command;

    public String getCommand() {
        return command;
    }

    public void setCommand(String command) {
        this.command = command;
    }

    private boolean sent;

    public boolean getSent() {
        return sent;
    }

    public void setSent(boolean sent) {
        this.sent = sent;
    }

    private Date sentAt;

    public Date getSentAt() {
        return sentAt;
    }

    public void setSentAt(Date sentAt) {
        this.sentAt = sentAt;
    }

    private boolean responded;

    public boolean getResponded() {
        return responded;
    }

    public void setResponded(boolean responded) {
        this.responded = responded;
    }

    private boolean locationReceived;

    public boolean getLocationReceived() {
        return locationReceived;
    }

    public void setLocationReceived(boolean locationReceived) {
        this.locationReceived = locationReceived;
    }

    private boolean statusReceived;

    public boolean getStatusReceived() {
        return statusReceived;
    }

    public void setStatusReceived(boolean statusReceived) {
        this.statusReceived = statusReceived;
    }

    private long statusPositionId;

    public long getStatusPositionId() {
        return statusPositionId;
    }

    public void setStatusPositionId(long statusPositionId) {
        this.statusPositionId = statusPositionId;
    }

    private Date responseAt;

    public Date getResponseAt() {
        return responseAt;
    }

    public void setResponseAt(Date responseAt) {
        this.responseAt = responseAt;
    }

    private long responsePositionId;

    public long getResponsePositionId() {
        return responsePositionId;
    }

    public void setResponsePositionId(long responsePositionId) {
        this.responsePositionId = responsePositionId;
    }

}
