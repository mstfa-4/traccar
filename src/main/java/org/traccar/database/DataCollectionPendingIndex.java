/*
 * Copyright 2026 - Traccar fork customization
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.database;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.traccar.model.DataCollectionRequest;
import org.traccar.storage.Storage;
import org.traccar.storage.StorageException;
import org.traccar.storage.query.Columns;
import org.traccar.storage.query.Request;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * شاخص درون‌حافظه‌ای دستگاه‌هایی که «درخواست جمع‌آوری داده» فعال دارند.
 *
 * زمینه بهره‌وری: همبست‌سازی پاسخ‌های جمع‌آوری داده در PositionBatchWriter
 * برای هر موقعیت ثبت‌شده اجرا می‌شود. بدون این شاخص، برای هر موقعیت یک تا
 * دو کوئری اضافه روی پایگاه داده اجرا می‌شد — حتی وقتی هیچ درخواست
 * جمع‌آوری داده‌ای در کار نیست. با انبوهی از دستگاه‌ها این کوئری‌های اضافه
 * بار محسوسی روی پایگاه داده ایجاد می‌کرد و سرعت ذخیره‌سازی موقعیت‌ها
 * (و به تبع آن روانی نمایش موقعیت‌ها در نقشه) را کاهش می‌داد.
 *
 * با این شاخص، PositionBatchWriter فقط زمانی به پایگاه داده نگاه می‌کند که
 * دستگاه واقعاً درخواست فعال داشته باشد؛ شاخص توسط TaskDataCollection در
 * لحظه‌ی ارسال درخواست پر می‌شود و هنگام خالی بودن پاسخ، به‌صورت تنبل
 * پاک می‌شود.
 */
@Singleton
public class DataCollectionPendingIndex {

    private static final Logger LOGGER = LoggerFactory.getLogger(DataCollectionPendingIndex.class);

    private final Storage storage;
    private final Set<Long> pendingDevices = ConcurrentHashMap.newKeySet();
    private volatile boolean initialized = false;

    @Inject
    public DataCollectionPendingIndex(Storage storage) {
        this.storage = storage;
    }

    /**
     * بارگذاری اولیه پس از راه‌اندازی سرور: دستگاه‌هایی که درخواست ارسال‌شده‌ی
     * ناتمام دارند (به‌عنوان مثال موقعیتیابی ارسال شده ولی پاسخی نرسیده)
     * علامت‌گذاری می‌شوند. جدول درخواست‌ها کوچک است و فقط یک بار خوانده می‌شود.
     */
    private void initialize() {
        try {
            for (DataCollectionRequest request : storage.getObjects(
                    DataCollectionRequest.class, new Request(new Columns.All()))) {
                if (request.getSent() && (!request.getLocationReceived() || !request.getStatusReceived())) {
                    pendingDevices.add(request.getDeviceId());
                }
            }
        } catch (StorageException error) {
            LOGGER.warn("Failed to load pending data collection requests", error);
        }
        initialized = true;
    }

    public void markPending(long deviceId) {
        pendingDevices.add(deviceId);
    }

    /**
     * آیا برای این دستگاه احتمالاً درخواست فعالی وجود دارد؟ اگر مطمئن نیستیم
     * (اولین فراخوانی پس از راه‌اندازی)، فهرست اولیه ساخته می‌شود.
     */
    public boolean mayHavePending(long deviceId) {
        if (!initialized) {
            synchronized (this) {
                if (!initialized) {
                    initialize();
                }
            }
        }
        return pendingDevices.contains(deviceId);
    }

    /**
     * حذف تنبل دستگاه از شاخص؛ اگر بعداً درخواست جدیدی برای همان دستگاه ساخته
     * شود، TaskDataCollection دوباره آن را علامت‌گذاری می‌کند.
     */
    public void clearPending(long deviceId) {
        pendingDevices.remove(deviceId);
    }

}
