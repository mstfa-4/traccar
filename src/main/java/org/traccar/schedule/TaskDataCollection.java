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
import org.traccar.model.Command;
import org.traccar.model.DataCollectionRequest;
import org.traccar.model.Device;
import org.traccar.model.Position;
import org.traccar.model.QueuedCommand;
import org.traccar.model.Server;
import org.traccar.storage.Storage;
import org.traccar.storage.query.Columns;
import org.traccar.storage.query.Condition;
import org.traccar.storage.query.Order;
import org.traccar.storage.query.Request;

import jakarta.inject.Inject;
import java.util.Date;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public class TaskDataCollection extends SingleScheduleTask {

    private static final Logger LOGGER = LoggerFactory.getLogger(TaskDataCollection.class);
    private static final long CHECK_PERIOD_MINUTES = 1;
    private static final int DEFAULT_INTERVAL_MINUTES = 5;

    private final Storage storage;
    private final CommandsManager commandsManager;
    private final CommandSenderManager commandSenderManager;
    private final ServerManager serverManager;

    private volatile long lastExecutionTime;

    @Inject
    public TaskDataCollection(
            Storage storage,
            CommandsManager commandsManager,
            CommandSenderManager commandSenderManager,
            ServerManager serverManager) {
        this.storage = storage;
        this.commandsManager = commandsManager;
        this.commandSenderManager = commandSenderManager;
        this.serverManager = serverManager;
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

            int requested = 0;
            int skipped = 0;
            for (Device device : storage.getObjects(Device.class, new Request(new Columns.All()))) {
                try {
                    if (requestPosition(device)) {
                        requested++;
                    } else {
                        skipped++;
                    }
                } catch (Exception e) {
                    skipped++;
                    LOGGER.warn("Automatic position request failed for device {}", device.getId(), e);
                }
            }
            LOGGER.info("Automatic data collection cycle completed: {} request(s), {} skipped device(s)",
                    requested, skipped);
            if (requested == 0 && skipped > 0) {
                LOGGER.warn("No automatic position requests were created in this cycle. Check the per-device skip messages; "
                        + "the protocol or command sender must support the positionSingle command.");
            }
        } catch (Exception e) {
            LOGGER.warn("Automatic data collection task failed", e);
        }
    }

    private boolean requestPosition(Device device) throws Exception {
        CommandSender sender = commandSenderManager.getSender(device);
        if (sender != null) {
            if (!sender.getSupportedCommands().contains(Command.TYPE_POSITION_SINGLE)) {
                LOGGER.info("Automatic position request skipped for device {}: command {} is not supported by its command sender",
                        device.getId(), Command.TYPE_POSITION_SINGLE);
                return false;
            }
        } else {
            Position latestPosition = storage.getObject(Position.class, new Request(
                    new Columns.Include("protocol"),
                    new Condition.Equals("deviceId", device.getId()),
                    new Order("fixTime", true, 1)));
            // A device without any saved position can still receive the request:
            // if it is offline, CommandsManager queues it until the first reconnect.
            // Once a protocol is known, avoid queuing a command that protocol cannot handle.
            if (latestPosition != null) {
                BaseProtocol protocol = serverManager.getProtocol(latestPosition.getProtocol());
                if (protocol == null
                        || !protocol.getSupportedDataCommands().contains(Command.TYPE_POSITION_SINGLE)) {
                    LOGGER.info("Automatic position request skipped for device {}: protocol {} does not support command {}",
                            device.getId(), latestPosition.getProtocol(), Command.TYPE_POSITION_SINGLE);
                    return false;
                }
            }
        }

        // Offline devices are intentionally included. CommandsManager queues the
        // request until the device reconnects; avoid adding duplicate queue entries.
        QueuedCommand queuedCommand = storage.getObject(QueuedCommand.class, new Request(
                new Columns.Include("id"),
                new Condition.And(
                        new Condition.Equals("deviceId", device.getId()),
                        new Condition.Equals("type", Command.TYPE_POSITION_SINGLE))));
        if (queuedCommand != null) {
            LOGGER.debug("Automatic position request skipped for device {}: a position request is already queued",
                    device.getId());
            return false;
        }

        DataCollectionRequest collectionRequest = new DataCollectionRequest();
        collectionRequest.setDeviceId(device.getId());
        collectionRequest.setRequestedAt(new Date());
        long requestId = storage.addObject(collectionRequest, new Request(new Columns.Exclude("id")));

        Command command = new Command();
        command.setDeviceId(device.getId());
        command.setType(Command.TYPE_POSITION_SINGLE);
        command.setTextChannel(false);
        command.set(DataCollectionRequest.REQUEST_ID_ATTRIBUTE, requestId);
        try {
            commandsManager.sendCommand(command);
            return true;
        } catch (Exception error) {
            // Failed sends and unsupported devices must not appear in the report.
            storage.removeObject(DataCollectionRequest.class, new Request(new Condition.Equals("id", requestId)));
            throw error;
        }
    }
}
