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
package org.traccar.schedule;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.traccar.model.Device;
import org.traccar.model.DeviceAlert;
import org.traccar.model.Group;
import org.traccar.model.Permission;
import org.traccar.model.User;
import org.traccar.storage.Storage;
import org.traccar.storage.StorageException;
import org.traccar.storage.query.Columns;
import org.traccar.storage.query.Condition;
import org.traccar.storage.query.Request;

import jakarta.inject.Inject;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/*
 * بررسی دوره‌ای قطع ارتباط دستگاه‌های ردیاب و صدور اعلان مجزا برای هر کاربر.
 *
 * منطق (مطابق درخواست):
 *  - هر دستگاهی که آخرین ارتباط آن (lastUpdate) بیش از 24 ساعت قبل بوده و از
 *    آن زمان تاکنون هیچ ارتباطی نداشته است، «قطع ارتباط بیش از 24 ساعت» است.
 *  - برای همه کاربرانی که به آن دستگاه دسترسی دارند یک اعلان مجزا ساخته می‌شود.
 *    دسترسی به معنای همان دسترسی‌ای است که لیست دستگاه‌های API نشان می‌دهد:
 *     ۱) ردیف مستقیم مجوز در tc_user_device، یا
 *     ۲) مجوز گروهی در tc_user_group روی گروه خود دستگاه یا حداکثر تا دو سطح
 *        زیرِ آن گروه‌ها (همان گسترش گروهی Condition.Permission در DatabaseStorage)،
 *     ۳) کاربران administrator به همه دستگاه‌ها دسترسی دارند.
 *    پس حتی اگر کاربر فقط به «گروه» دستگاه دسترسی داشته باشد و مجوز مستقیم
 *    روی خود دستگاه نداشته باشد، اعلان را دریافت می‌کند؛ ولی اگر به گروه یا
 *    خود دستگاه دسترسی نداشته باشد، اعلانی برای او ارسال نمی‌شود.
 *  - اگر 24 ساعت پس از صدور آخرین اعلان، دستگاه همچنان آنلاین نشده بود،
 *    اعلان جدیدی برای همان کاربران صادر می‌شود (تکرار هر 24 ساعت تا زمان
 *    آنلاین شدن دستگاه).
 *  - هر کاربر می‌تواند اعلان خود را «خوانده‌شده» کند؛ اعلان خوانده‌شده به
 *    بخش تاریخچه منتقل می‌شود و برای سایر کاربران اثری ندارد.
 */
public class TaskDeviceAlertCheck extends SingleScheduleTask {

    private static final Logger LOGGER = LoggerFactory.getLogger(TaskDeviceAlertCheck.class);

    private static final long CHECK_PERIOD_MINUTES = 15;

    /*
     * آستانه «قطع ارتباط» و فاصله تکرار اعلان: هر دو 24 ساعت مطابق درخواست است.
     */
    public static final long OFFLINE_THRESHOLD_MS = TimeUnit.HOURS.toMillis(24);

    /*
     * پاک‌سازی خودکار تاریخچه‌ی قدیمی: جدول اعلان‌ها با گذر زمان بی‌اندازه
     * رشد می‌کرد (هر دستگاه آفلاین × هر کاربر × هر ۲۴ ساعت) و هر اجرای این
     * وظیفه کل جدول را می‌خواند؛ نتیجه‌اش کند شدن تدریجی سرور بود.
     * اکنون فقط اعلان‌های «مرتبط با تصمیم امروز» خوانده می‌شوند و ردیف‌های
     * خوانده‌شده‌ی قدیمی‌تر از ۹۰ روز به‌صورت دوره‌ای حذف می‌شوند.
     */
    private static final long READ_ALERTS_RETENTION_DAYS = 90;
    private static final long READ_ALERTS_CLEANUP_PERIOD_DAYS = 1;
    private long lastCleanupTime;

    private final Storage storage;

    @Inject
    public TaskDeviceAlertCheck(Storage storage) {
        this.storage = storage;
    }

    @Override
    public void schedule(ScheduledExecutorService executor) {
        executor.scheduleAtFixedRate(this, CHECK_PERIOD_MINUTES, CHECK_PERIOD_MINUTES, TimeUnit.MINUTES);
    }

    @Override
    public void run() {
        try {
            long currentTime = System.currentTimeMillis();

            cleanupOldReadAlerts(currentTime);

            List<Device> devices = storage.getObjects(Device.class, new Request(new Columns.All()));
            List<User> users = storage.getObjects(User.class, new Request(new Columns.All()));

            Map<Long, Set<Long>> deviceUsers = new HashMap<>();
            for (Permission permission : storage.getPermissions(User.class, Device.class)) {
                deviceUsers.computeIfAbsent(permission.getPropertyId(), key -> new HashSet<>())
                        .add(permission.getOwnerId());
            }

            Map<Long, Set<Long>> groupUsers = new HashMap<>();
            for (Permission permission : storage.getPermissions(User.class, Group.class)) {
                groupUsers.computeIfAbsent(permission.getPropertyId(), key -> new HashSet<>())
                        .add(permission.getOwnerId());
            }

            List<Group> groups = storage.getObjects(Group.class, new Request(new Columns.All()));
            Map<Long, List<Long>> groupChildren = new HashMap<>();
            for (Group group : groups) {
                if (group.getGroupId() > 0) {
                    groupChildren.computeIfAbsent(group.getGroupId(), key -> new ArrayList<>())
                            .add(group.getId());
                }
            }

            /*
             * آخرین زمان صدور اعلان برای هر جفت (کاربر، دستگاه)؛ برای تصمیم
             * درباره تکرار اعلان پس از 24 ساعت استفاده می‌شود.
             *
             * بهینه‌سازی: پیش از این کل جدول اعلان‌ها (حتی ردیف‌های سال‌ها
             * پیش) در هر اجرای ۱۵ دقیقه‌ای بارگذاری می‌شد؛ برای تصمیم تکرار
             * فقط اعلان‌های ۲۴ ساعت اخیر به‌همراه حاشیه‌ی یک دوره‌ی بررسی
             * کافی است — کوئری از طریق ایندکس (userid, readstatus) و
             * (deviceid, creationtime) پاسخ داده می‌شود.
             */
            Map<Long, Map<Long, Date>> latestAlerts = new HashMap<>();
            Date relevantSince = new Date(
                    currentTime - OFFLINE_THRESHOLD_MS - TimeUnit.MINUTES.toMillis(CHECK_PERIOD_MINUTES));
            for (DeviceAlert alert : storage.getObjects(DeviceAlert.class, new Request(
                    new Columns.All(), new Condition.Compare("creationTime", ">=", relevantSince)))) {
                Map<Long, Date> deviceAlerts =
                        latestAlerts.computeIfAbsent(alert.getUserId(), key -> new HashMap<>());
                Date creationTime = alert.getCreationTime();
                Date previous = deviceAlerts.get(alert.getDeviceId());
                if (previous == null || creationTime.after(previous)) {
                    deviceAlerts.put(alert.getDeviceId(), creationTime);
                }
            }

            Set<Long> administrators = users.stream()
                    .filter(User::getAdministrator)
                    .map(User::getId)
                    .collect(Collectors.toSet());

            Map<Long, User> usersById = users.stream()
                    .collect(Collectors.toMap(User::getId, user -> user));

            List<DeviceAlert> toCreate = new ArrayList<>();

            for (Device device : devices) {
                if (device.getLastUpdate() == null) {
                    continue;
                }
                long silence = currentTime - device.getLastUpdate().getTime();
                if (silence < OFFLINE_THRESHOLD_MS) {
                    continue;
                }

                Set<Long> recipients = new HashSet<>(administrators);
                recipients.addAll(deviceUsers.getOrDefault(device.getId(), Set.of()));
                recipients.addAll(groupRecipients(device.getGroupId(), groupUsers, groupChildren));

                for (Long userId : recipients) {
                    User user = usersById.get(userId);
                    if (user == null || user.getBlocked() || user.getDisabled()) {
                        continue;
                    }
                    Map<Long, Date> deviceAlerts =
                            latestAlerts.computeIfAbsent(userId, key -> new HashMap<>());
                    Date lastAlertTime = deviceAlerts.get(device.getId());
                    boolean needAlert = lastAlertTime == null
                            || currentTime - lastAlertTime.getTime() >= OFFLINE_THRESHOLD_MS;
                    if (needAlert) {
                        DeviceAlert alert = new DeviceAlert();
                        alert.setUserId(userId);
                        alert.setDeviceId(device.getId());
                        alert.setType(DeviceAlert.TYPE_DEVICE_OFFLINE);
                        alert.setCreationTime(new Date(currentTime));
                        alert.setDeviceName(device.getName());
                        alert.setDeviceUniqueId(device.getUniqueId());
                        alert.setDeviceLastUpdate(device.getLastUpdate());
                        alert.setReadStatus(false);
                        toCreate.add(alert);
                        deviceAlerts.put(device.getId(), alert.getCreationTime());
                    }
                }
            }

            for (DeviceAlert alert : toCreate) {
                storage.addObject(alert, new Request(new Columns.Exclude("id")));
            }
            if (!toCreate.isEmpty()) {
                LOGGER.info("Generated {} device offline alert(s)", toCreate.size());
            }
        } catch (StorageException e) {
            LOGGER.warn("Database error", e);
        }
    }

    /*
     * حذف دوره‌ای اعلان‌های خوانده‌شده‌ی قدیمی‌تر از دوره نگهداری (۹۰ روز).
     * اعلان‌های خوانده‌نشده حذف نمی‌شوند تا چیزی از قلم نیفتد.
     */
    private void cleanupOldReadAlerts(long currentTime) {
        long cleanupIntervalMs = TimeUnit.DAYS.toMillis(READ_ALERTS_CLEANUP_PERIOD_DAYS);
        if (lastCleanupTime > 0 && currentTime - lastCleanupTime < cleanupIntervalMs) {
            return;
        }
        lastCleanupTime = currentTime;
        try {
            Date cutoff = new Date(currentTime - TimeUnit.DAYS.toMillis(READ_ALERTS_RETENTION_DAYS));
            storage.removeObject(DeviceAlert.class, new Request(new Condition.And(
                    new Condition.Compare("creationTime", "<", cutoff),
                    new Condition.Equals("readStatus", true))));
        } catch (StorageException e) {
            LOGGER.warn("Failed to clean up old device alerts", e);
        }
    }

    /*
     * کاربران دارای مجوز گروهی روی گروه دستگاه یا حداکثر دو سطح زیرمجموعه‌های
     * آن گروه؛ دقیقاً همان گسترش گروهی که کوئری مجوزهای لیست دستگاه‌ها
     * (Condition.Permission با includeGroups) اعمال می‌کند.
     */
    private Set<Long> groupRecipients(long deviceGroupId, Map<Long, Set<Long>> groupUsers,
            Map<Long, List<Long>> groupChildren) {
        Set<Long> recipients = new HashSet<>();
        if (deviceGroupId <= 0) {
            return recipients;
        }
        Set<Long> accessibleGroups = new HashSet<>();
        accessibleGroups.add(deviceGroupId);
        List<Long> children = groupChildren.get(deviceGroupId);
        if (children != null) {
            accessibleGroups.addAll(children);
            for (Long child : children) {
                List<Long> grandchildren = groupChildren.get(child);
                if (grandchildren != null) {
                    accessibleGroups.addAll(grandchildren);
                }
            }
        }
        for (Long groupId : accessibleGroups) {
            recipients.addAll(groupUsers.getOrDefault(groupId, Set.of()));
        }
        return recipients;
    }

}
