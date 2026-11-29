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
package org.traccar.model;

import org.traccar.storage.StorageName;

import java.util.Date;

/*
 * اعلان مجزا برای هر کاربر (اعلانات صفحه پیشخوان/اعلانات).
 * هر ردیف یک اعلان اختصاصی برای یک کاربر درباره یک دستگاه ردیاب است.
 * اعلان‌های خوانده‌نشده در بخش «اعلانات جدید» و اعلان‌های خوانده‌شده در
 * بخش «تاریخچه اعلانات» نمایش داده می‌شوند.
 *
 * فیلدهای deviceName و deviceUniqueId و deviceLastUpdate از اطلاعات دستگاه
 * در لحظه تولید اعلان عکس‌برداری می‌شوند تا حتی در صورت حذف یا ویرایش
 * دستگاه، محتوای اعلان‌های تاریخی معتبر باقی بماند.
 */
@StorageName("tc_device_alerts")
public class DeviceAlert extends BaseModel {

    /*
     * قطع ارتباط دستگاه بیش از 24 ساعت: آخرین ارتباط سرور با دستگاه قدیمی‌تر
     * از 24 ساعت بوده و از آن زمان تاکنون هیچ ارتباط جدیدی دریافت نشده است.
     */
    public static final String TYPE_DEVICE_OFFLINE = "deviceOffline24h";

    private long userId;

    public long getUserId() {
        return userId;
    }

    public void setUserId(long userId) {
        this.userId = userId;
    }

    private long deviceId;

    public long getDeviceId() {
        return deviceId;
    }

    public void setDeviceId(long deviceId) {
        this.deviceId = deviceId;
    }

    private String type;

    public String getType() {
        return type;
    }

    public void setType(String type) {
        this.type = type;
    }

    private Date creationTime;

    public Date getCreationTime() {
        return creationTime;
    }

    public void setCreationTime(Date creationTime) {
        this.creationTime = creationTime;
    }

    private String deviceName;

    public String getDeviceName() {
        return deviceName;
    }

    public void setDeviceName(String deviceName) {
        this.deviceName = deviceName;
    }

    private String deviceUniqueId;

    public String getDeviceUniqueId() {
        return deviceUniqueId;
    }

    public void setDeviceUniqueId(String deviceUniqueId) {
        this.deviceUniqueId = deviceUniqueId;
    }

    private Date deviceLastUpdate;

    public Date getDeviceLastUpdate() {
        return deviceLastUpdate;
    }

    public void setDeviceLastUpdate(Date deviceLastUpdate) {
        this.deviceLastUpdate = deviceLastUpdate;
    }

    /*
     * نام ستون readStatus (به جای read) انتخاب شده است؛ READ در برخی
     * پایگاه‌های داده (مثل MySQL) کلمه رزرو شده است و نباید نام ستون باشد.
     */
    private boolean readStatus;

    public boolean getReadStatus() {
        return readStatus;
    }

    public void setReadStatus(boolean readStatus) {
        this.readStatus = readStatus;
    }

    private Date readTime;

    public Date getReadTime() {
        return readTime;
    }

    public void setReadTime(Date readTime) {
        this.readTime = readTime;
    }

}
