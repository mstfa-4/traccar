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
package org.traccar.database;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.traccar.config.Config;
import org.traccar.config.Keys;
import org.traccar.model.DataCollectionRequest;
import org.traccar.model.Position;
import org.traccar.storage.Storage;
import org.traccar.storage.StorageException;
import org.traccar.storage.query.Columns;
import org.traccar.storage.query.Condition;
import org.traccar.storage.query.Order;
import org.traccar.storage.query.Request;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

@Singleton
public class PositionBatchWriter {

    private static final Logger LOGGER = LoggerFactory.getLogger(PositionBatchWriter.class);
    private static final Request INSERT_REQUEST = new Request(new Columns.Exclude("id"));

    private record Entry(Position position, CompletableFuture<Long> future) {}

    private final Storage storage;
    /*
     * شاخص درون‌حافظه‌ای دستگاه‌های دارای درخواست جمع‌آوری داده فعال؛
     * همبست‌سازی پاسخ‌ها فقط برای همین دستگاه‌ها به پایگاه داده نگاه می‌کند.
     */
    private final DataCollectionPendingIndex dataCollectionPendingIndex;
    private final ConcurrentLinkedQueue<Entry> queue;
    private final int batchSize;

    @Inject
    public PositionBatchWriter(
            Config config, Storage storage, DataCollectionPendingIndex dataCollectionPendingIndex) {
        this.storage = storage;
        this.dataCollectionPendingIndex = dataCollectionPendingIndex;
        this.batchSize = config.getInteger(Keys.DATABASE_POSITION_BATCH_SIZE);
        long interval = config.getLong(Keys.DATABASE_POSITION_BATCH_INTERVAL);
        if (interval > 0) {
            queue = new ConcurrentLinkedQueue<>();
            ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(
                    Thread.ofPlatform().daemon().name("PositionBatchWriter").factory());
            scheduler.scheduleWithFixedDelay(this::flush, interval, interval, TimeUnit.MILLISECONDS);
        } else {
            queue = null;
        }
    }

    public CompletableFuture<Long> submit(Position position) {
        CompletableFuture<Long> future = new CompletableFuture<>();
        if (queue == null) {
            try {
                long id = storage.addObject(position, INSERT_REQUEST);
                registerDataCollectionResponse(position, id);
                future.complete(id);
            } catch (StorageException error) {
                future.completeExceptionally(error);
            }
        } else {
            queue.offer(new Entry(position, future));
        }
        return future;
    }


    private void registerDataCollectionResponse(Position position, long positionId) {
        try {
            Date serverTime = position.getServerTime() != null ? position.getServerTime() : new Date();
            Object requestIdValue = position.getAttributes().get(DataCollectionRequest.REQUEST_ID_ATTRIBUTE);
            long requestId = requestIdValue instanceof Number number ? number.longValue() : 0;
            if (requestId > 0) {
                DataCollectionRequest request = storage.getObject(DataCollectionRequest.class, new Request(
                        new Columns.All(), new Condition.Equals("id", requestId)));
                if (request != null && request.getSent()) {
                    boolean locationReceived = Boolean.TRUE.equals(
                            position.getAttributes().get("dataCollectionLocationReceived"));
                    request.setResponded(true);
                    request.setResponseAt(serverTime);
                    if (locationReceived) {
                        request.setLocationReceived(true);
                        request.setResponsePositionId(positionId);
                    }
                    storage.updateObject(request, new Request(
                            new Columns.Include("responded", "responseAt", "locationReceived", "responsePositionId"),
                            new Condition.Equals("id", request.getId())));
                }
                return;
            }

            /*
             * بهینه‌سازی مهم بهره‌وری: پیش از این برای «هر» موقعیت ثبت‌شده
             * دو کوئری اضافه روی جدول درخواست‌های جمع‌آوری داده اجرا می‌شد، حتی
             * وقتی هیچ درخواست فعالی وجود نداشت. اکنون فقط اگر دستگاه در شاخص
             * درون‌حافظه‌ای دستگاه‌های دارای درخواست فعال باشد (یا پیام، شناسه‌ی
             * درخواست صریح داشته باشد) به پایگاه داده نگاه می‌شود. در نتیجه
             * مسیر داغ ذخیره‌سازی موقعیت‌ها سبک و سریع می‌ماند.
             */
            if (!dataCollectionPendingIndex.mayHavePending(position.getDeviceId())) {
                return;
            }

            boolean gt06Heartbeat = "gt06".equalsIgnoreCase(position.getProtocol())
                    && position.getAttributes().get(Position.KEY_TYPE) instanceof Number type
                    && type.intValue() == 0x13;
            DataCollectionRequest pendingRequest;
            if (gt06Heartbeat) {
                pendingRequest = storage.getObject(DataCollectionRequest.class, new Request(
                        new Columns.All(),
                        new Condition.And(
                                new Condition.Equals("deviceId", position.getDeviceId()),
                                new Condition.And(
                                        new Condition.Equals("protocol", "gt06"),
                                        new Condition.And(
                                                new Condition.Equals("sent", true),
                                                new Condition.And(
                                                        new Condition.Equals("statusReceived", false),
                                                        new Condition.Compare("sentAt", "<=", serverTime))))),
                        new Order("sentAt", false, 1)));
                if (pendingRequest != null) {
                    pendingRequest.setResponded(true);
                    pendingRequest.setStatusReceived(true);
                    pendingRequest.setStatusPositionId(positionId);
                    pendingRequest.setResponseAt(serverTime);
                    storage.updateObject(pendingRequest, new Request(
                            new Columns.Include("responded", "statusReceived", "statusPositionId", "responseAt"),
                            new Condition.Equals("id", pendingRequest.getId())));
                } else {
                    dataCollectionPendingIndex.clearPending(position.getDeviceId());
                }
                return;
            }

            pendingRequest = storage.getObject(DataCollectionRequest.class, new Request(
                    new Columns.All(),
                    new Condition.And(
                            new Condition.Equals("deviceId", position.getDeviceId()),
                            new Condition.And(
                                    new Condition.Equals("sent", true),
                                    new Condition.And(
                                            new Condition.Equals("locationReceived", false),
                                            new Condition.Compare("sentAt", "<=", serverTime)))),
                    new Order("sentAt", false, 1)));
            if (pendingRequest != null) {
                pendingRequest.setResponded(true);
                pendingRequest.setLocationReceived(true);
                pendingRequest.setResponseAt(serverTime);
                pendingRequest.setResponsePositionId(positionId);
                storage.updateObject(pendingRequest, new Request(
                        new Columns.Include("responded", "locationReceived", "responseAt", "responsePositionId"),
                        new Condition.Equals("id", pendingRequest.getId())));
            } else {
                dataCollectionPendingIndex.clearPending(position.getDeviceId());
            }
        } catch (StorageException error) {
            // Position storage must remain successful even if response correlation fails.
            LOGGER.warn("Failed to correlate automatic data collection response for device {}",
                    position.getDeviceId(), error);
        }
    }

    private void flush() {
        List<Entry> batch = new ArrayList<>(batchSize);
        Entry entry;
        while (batch.size() < batchSize && (entry = queue.poll()) != null) {
            batch.add(entry);
        }
        if (batch.isEmpty()) {
            return;
        }
        try {
            List<Position> positions = batch.stream().map(Entry::position).toList();
            List<Long> ids = storage.addObjects(positions, INSERT_REQUEST);
            for (int i = 0; i < batch.size(); i++) {
                registerDataCollectionResponse(positions.get(i), ids.get(i));
                batch.get(i).future().complete(ids.get(i));
            }
        } catch (Exception error) {
            batch.forEach(e -> e.future().completeExceptionally(error));
        }
    }

}
