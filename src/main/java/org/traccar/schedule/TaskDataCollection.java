/*
 * Copyright 2026 OpenAI
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.schedule;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.traccar.BaseProtocol;
import org.traccar.ServerManager;
import org.traccar.command.CommandSender;
import org.traccar.command.CommandSenderManager;
import org.traccar.database.CommandsManager;
import org.traccar.database.DataCollectionPendingIndex;
import org.traccar.model.Command;
import org.traccar.model.DataCollectionRequest;
import org.traccar.model.Device;
import org.traccar.model.Position;
import org.traccar.model.ProtocolSettings;
import org.traccar.model.QueuedCommand;
import org.traccar.model.Server;
import org.traccar.storage.Storage;
import org.traccar.storage.query.Columns;
import org.traccar.storage.query.Condition;
import org.traccar.storage.query.Request;

import jakarta.inject.Inject;
import java.util.Collection;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

public class TaskDataCollection extends SingleScheduleTask {

    private static final Logger LOGGER = LoggerFactory.getLogger(TaskDataCollection.class);
    private static final long CHECK_PERIOD_MINUTES = 1;
    private static final int DEFAULT_INTERVAL_MINUTES = 5;
    private static final String SELECTED_PROTOCOLS_ATTRIBUTE = "dataCollection.protocols";

    private final Storage storage;
    private final CommandsManager commandsManager;
    private final CommandSenderManager commandSenderManager;
    private final ServerManager serverManager;
    private final DataCollectionPendingIndex dataCollectionPendingIndex;
    private volatile long lastExecutionTime;

    @Inject
    public TaskDataCollection(
            Storage storage,
            CommandsManager commandsManager,
            CommandSenderManager commandSenderManager,
            ServerManager serverManager,
            DataCollectionPendingIndex dataCollectionPendingIndex) {
        this.storage = storage;
        this.commandsManager = commandsManager;
        this.commandSenderManager = commandSenderManager;
        this.serverManager = serverManager;
        this.dataCollectionPendingIndex = dataCollectionPendingIndex;
    }

    @Override
    public void schedule(ScheduledExecutorService executor) {
        executor.scheduleAtFixedRate(
                this, CHECK_PERIOD_MINUTES, CHECK_PERIOD_MINUTES, TimeUnit.MINUTES);
    }

    @Override
    public synchronized void run() {
        try {
            Server server = storage.getObject(Server.class, new Request(new Columns.All()));
            if (server == null || !server.getBoolean("dataCollection.enabled")) {
                return;
            }

            int intervalMinutes = server.getInteger("dataCollection.intervalMinutes", DEFAULT_INTERVAL_MINUTES);
            if (intervalMinutes < 1 || intervalMinutes > 1440) {
                LOGGER.warn("Invalid data collection interval: {} minutes", intervalMinutes);
                return;
            }

            long now = System.currentTimeMillis();
            if (lastExecutionTime > 0
                    && now - lastExecutionTime < TimeUnit.MINUTES.toMillis(intervalMinutes)) {
                return;
            }
            lastExecutionTime = now;

            Set<String> selectedProtocols = getSelectedProtocols(server);
            if (selectedProtocols.isEmpty()) {
                LOGGER.info("Automatic data collection is enabled, but no protocols are selected");
                return;
            }

            int requested = 0;
            int filtered = 0;
            int skipped = 0;

            /*
             * بهینه‌سازی بهره‌وری: به جای دو کوئری جدا برای «هر» دستگاه
             * (آخرین موقعیت + فرمان‌های در صف)، هر دو فهرست یک‌جاری و فقط با
             * دو کوئری برای همه‌ی دستگاه‌ها خوانده می‌شوند؛ روی ناوگان‌های
             * بزرگ این تفاوت صدها کوئری در هر سیکل است.
             */
            Map<Long, String> deviceProtocols = storage.getObjects(Position.class, new Request(
                    new Columns.Include("deviceId", "protocol"),
                    new Condition.LatestPositions(null)))
                    .stream()
                    .filter(position -> position.getProtocol() != null)
                    .collect(Collectors.toMap(Position::getDeviceId, Position::getProtocol));

            Map<Long, List<QueuedCommand>> queuedByDevice = storage.getObjects(QueuedCommand.class,
                    new Request(new Columns.All()))
                    .stream()
                    .collect(Collectors.groupingBy(QueuedCommand::getDeviceId));

            for (Device device : storage.getObjects(Device.class, new Request(new Columns.All()))) {
                try {
                    RequestResult result = requestPosition(
                            device, deviceProtocols, queuedByDevice, selectedProtocols, server);
                    switch (result) {
                        case REQUESTED -> requested++;
                        case FILTERED -> filtered++;
                        case SKIPPED -> skipped++;
                    }
                } catch (Exception e) {
                    skipped++;
                    LOGGER.warn("Automatic position request failed for device {}", device.getId(), e);
                }
            }
            LOGGER.info("Automatic data collection cycle completed: {} request(s), {} device(s) excluded by protocol selection, "
                            + "{} skipped device(s)", requested, filtered, skipped);
            if (requested == 0 && skipped > 0) {
                LOGGER.warn("No automatic position requests were created in this cycle. Check the per-device skip messages; "
                        + "the selected protocol must be active and support positionSingle, or have a GT06 query profile.");
            }
        } catch (Exception e) {
            LOGGER.warn("Automatic data collection task failed", e);
        }
    }

    private Set<String> getSelectedProtocols(Server server) throws Exception {
        Object configuredProtocols = server.getAttributes().get(SELECTED_PROTOCOLS_ATTRIBUTE);
        if (configuredProtocols instanceof Collection<?> collection) {
            Set<String> selected = new HashSet<>();
            for (Object protocol : collection) {
                if (protocol instanceof String name && !name.isBlank()) {
                    selected.add(name);
                }
            }
            return selected;
        }
        if (server.getAttributes().containsKey(SELECTED_PROTOCOLS_ATTRIBUTE)) {
            return Set.of();
        }

        // Existing installations without this setting keep the former all-protocol behavior.
        Set<String> allProtocols = new HashSet<>();
        for (ProtocolSettings setting : storage.getObjects(
                ProtocolSettings.class, new Request(new Columns.Include("protocol")))) {
            allProtocols.add(setting.getProtocol());
        }
        return allProtocols;
    }

    private enum RequestResult {
        REQUESTED,
        FILTERED,
        SKIPPED,
    }

    private RequestResult requestPosition(
            Device device,
            Map<Long, String> deviceProtocols,
            Map<Long, List<QueuedCommand>> queuedByDevice,
            Set<String> selectedProtocols,
            Server server) throws Exception {
        String protocolName = deviceProtocols.get(device.getId());
        if (protocolName == null) {
            LOGGER.debug("Automatic position request skipped for device {}: protocol is not known yet", device.getId());
            return RequestResult.SKIPPED;
        }
        if (!selectedProtocols.contains(protocolName)) {
            return RequestResult.FILTERED;
        }

        boolean gt06 = "gt06".equalsIgnoreCase(protocolName);
        String commandData = null;
        CommandSender sender = commandSenderManager.getSender(device);
        if (gt06) {
            commandData = resolveGt06Command(device, server);
            if (commandData == null) {
                LOGGER.info("Automatic GT06 request skipped for device {}: no query profile matches model '{}'",
                        device.getId(), device.getModel());
                return RequestResult.SKIPPED;
            }
            if (sender != null && !sender.getSupportedCommands().contains(Command.TYPE_CUSTOM)) {
                LOGGER.info("Automatic GT06 request skipped for device {}: configured command sender does not support custom GT06 query commands",
                        device.getId());
                return RequestResult.SKIPPED;
            }
        } else if (sender != null) {
            if (!sender.getSupportedCommands().contains(Command.TYPE_POSITION_SINGLE)) {
                LOGGER.info("Automatic position request skipped for device {}: command {} is not supported by its command sender",
                        device.getId(), Command.TYPE_POSITION_SINGLE);
                return RequestResult.SKIPPED;
            }
        } else {
            BaseProtocol protocol = serverManager.getProtocol(protocolName);
            if (protocol == null
                    || !protocol.getSupportedDataCommands().contains(Command.TYPE_POSITION_SINGLE)) {
                LOGGER.info("Automatic position request skipped for device {}: selected protocol {} is inactive or does not support command {}",
                        device.getId(), protocolName, Command.TYPE_POSITION_SINGLE);
                return RequestResult.SKIPPED;
            }
        }

        // Do not queue another automatic request while an earlier one is already waiting for reconnection.
        for (QueuedCommand queuedCommand : queuedByDevice.getOrDefault(device.getId(), List.of())) {
            if (queuedCommand.toCommand().getLong(DataCollectionRequest.REQUEST_ID_ATTRIBUTE) != 0) {
                LOGGER.debug("Automatic data request skipped for device {}: an earlier request is already queued",
                        device.getId());
                return RequestResult.SKIPPED;
            }
        }

        DataCollectionRequest collectionRequest = new DataCollectionRequest();
        collectionRequest.setDeviceId(device.getId());
        collectionRequest.setRequestedAt(new Date());
        collectionRequest.setProtocol(protocolName);
        collectionRequest.setDeviceModel(device.getModel());
        collectionRequest.setCommand(gt06 && commandData != null ? commandData : Command.TYPE_POSITION_SINGLE);
        long requestId = storage.addObject(collectionRequest, new Request(new Columns.Exclude("id")));
        /*
         * دستگاه در شاخص درون‌حافظه‌ای علامت‌گذاری می‌شود تا همبست‌سازی پاسخ در
         * PositionBatchWriter بدون کوئری اضافه، فقط برای همین دستگاه‌ها فعال
         * بماند.
         */
        dataCollectionPendingIndex.markPending(device.getId());

        Command command = new Command();
        command.setDeviceId(device.getId());
        boolean customGt06Command = gt06 && commandData != null;
        command.setType(customGt06Command ? Command.TYPE_CUSTOM : Command.TYPE_POSITION_SINGLE);
        if (customGt06Command) {
            command.set(Command.KEY_DATA, commandData);
        }
        command.setTextChannel(false);
        command.set(DataCollectionRequest.REQUEST_ID_ATTRIBUTE, requestId);
        try {
            // GT06 queries are wrapped by its encoder as protocol 0x80; other protocols
            // use their native positionSingle implementation.
            commandsManager.sendCommand(command);
            return RequestResult.REQUESTED;
        } catch (Exception error) {
            storage.removeObject(DataCollectionRequest.class, new Request(new Condition.Equals("id", requestId)));
            throw error;
        }
    }

    private String resolveGt06Command(Device device, Server server) {
        Object value = server.getAttributes().get("dataCollection.gt06Profiles");
        if (!(value instanceof Collection<?> profiles)) {
            return null;
        }
        String model = device.getModel() != null ? device.getModel().trim() : "";
        if (model.isEmpty()) {
            return null;
        }
        for (Object profile : profiles) {
            if (!(profile instanceof java.util.Map<?, ?> map)
                    || !(map.get("model") instanceof String profileModel)
                    || !(map.get("command") instanceof String profileCommand)) {
                continue;
            }
            if (!"*".equals(profileModel.trim()) && profileModel.trim().equalsIgnoreCase(model)) {
                return "DWXX#".equals(profileCommand) ? profileCommand : null;
            }
        }
        return null;
    }

}
