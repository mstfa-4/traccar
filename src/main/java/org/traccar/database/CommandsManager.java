/*
 * Copyright 2017 - 2026 Anton Tananaev (anton@traccar.org)
 * Copyright 2017 Andrey Kunitsyn (andrey@traccar.org)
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

import org.traccar.BaseProtocol;
import org.traccar.ServerManager;
import org.traccar.broadcast.BroadcastInterface;
import org.traccar.broadcast.BroadcastService;
import org.traccar.command.CommandSender;
import org.traccar.command.CommandSenderManager;
import org.traccar.model.Command;
import org.traccar.model.DataCollectionRequest;
import org.traccar.model.Device;
import org.traccar.model.Event;
import org.traccar.model.ObjectOperation;
import org.traccar.model.Position;
import org.traccar.model.Server;
import org.traccar.model.QueuedCommand;
import org.traccar.session.ConnectionManager;
import org.traccar.session.DeviceSession;
import org.traccar.session.cache.CacheManager;
import org.traccar.sms.SmsManager;
import org.traccar.storage.Storage;
import org.traccar.storage.StorageException;
import org.traccar.storage.query.Columns;
import org.traccar.storage.query.Condition;
import org.traccar.storage.query.Order;
import org.traccar.storage.query.Request;

import jakarta.annotation.Nullable;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Singleton
public class CommandsManager implements BroadcastInterface {

    private final Storage storage;
    private final ServerManager serverManager;
    private final SmsManager smsManager;
    private final ConnectionManager connectionManager;
    private final BroadcastService broadcastService;
    private final NotificationManager notificationManager;
    private final CacheManager cacheManager;
    private final CommandSenderManager commandSenderManager;

    @Inject
    public CommandsManager(
            Storage storage, ServerManager serverManager, @Nullable SmsManager smsManager,
            ConnectionManager connectionManager, BroadcastService broadcastService,
            NotificationManager notificationManager, CacheManager cacheManager,
            CommandSenderManager commandSenderManager) {
        this.storage = storage;
        this.serverManager = serverManager;
        this.smsManager = smsManager;
        this.connectionManager = connectionManager;
        this.broadcastService = broadcastService;
        this.notificationManager = notificationManager;
        this.cacheManager = cacheManager;
        this.commandSenderManager = commandSenderManager;
        broadcastService.registerListener(this);
    }

    public QueuedCommand sendCommand(Command command) throws Exception {
        long deviceId = command.getDeviceId();
        Device device = storage.getObject(Device.class, new Request(
                new Columns.All(), new Condition.Equals("id", deviceId)));
        String data = command.getString(Command.KEY_DATA);
        if (data != null && data.contains("{uniqueId}")) {
            command.set(Command.KEY_DATA, data.replace("{uniqueId}", device.getUniqueId()));
        }
        Position position = storage.getObject(Position.class, new Request(
                new Columns.All(),
                new Condition.And(
                        new Condition.Equals("deviceId", deviceId),
                        new Condition.Equals("id", device.getPositionId()))));
        BaseProtocol protocol = position != null ? serverManager.getProtocol(position.getProtocol()) : null;

        if (command.getTextChannel()) {
            if (smsManager == null) {
                throw new RuntimeException("SMS not configured");
            }
            if (position != null) {
                protocol.sendTextCommand(device.getPhone(), command);
            } else if (command.getType().equals(Command.TYPE_CUSTOM)) {
                smsManager.sendMessage(device.getPhone(), command.getString(Command.KEY_DATA), true).get();
            } else {
                throw new RuntimeException("Command " + command.getType() + " is not supported");
            }
        } else {
            CommandSender sender = commandSenderManager.getSender(device);
            if (sender != null) {
                sender.sendCommand(device, command);
            } else {
                DeviceSession deviceSession = connectionManager.getDeviceSession(deviceId);
                if (deviceSession != null && deviceSession.supportsLiveCommands()) {
                    deviceSession.sendCommand(command);
                } else if (!command.getBoolean(Command.KEY_NO_QUEUE)) {
                    QueuedCommand queuedCommand = QueuedCommand.fromCommand(command);
                    queuedCommand.setId(storage.addObject(queuedCommand, new Request(new Columns.Exclude("id"))));
                    broadcastService.updateCommand(true, deviceId);
                    return queuedCommand;
                } else {
                    throw new RuntimeException("Failed to send command");
                }
            }
        }
        markDataCollectionRequestSent(command);
        return null;
    }

    private void markDataCollectionRequestSent(Command command) throws StorageException {
        long requestId = command.getLong(DataCollectionRequest.REQUEST_ID_ATTRIBUTE);
        if (requestId == 0) {
            return;
        }
        DataCollectionRequest collectionRequest = storage.getObject(DataCollectionRequest.class, new Request(
                new Columns.All(), new Condition.Equals("id", requestId)));
        if (collectionRequest != null && !collectionRequest.getSent()) {
            collectionRequest.setSent(true);
            collectionRequest.setSentAt(new Date());
            storage.updateObject(collectionRequest, new Request(
                    new Columns.Include("sent", "sentAt"), new Condition.Equals("id", requestId)));
        }
    }

    public Collection<Command> readQueuedCommands(long deviceId) {
        return readQueuedCommands(deviceId, Integer.MAX_VALUE);
    }

    private boolean isAutomaticDataCollectionRequestSelected(Command command) throws StorageException {
        long requestId = command.getLong(DataCollectionRequest.REQUEST_ID_ATTRIBUTE);
        if (requestId == 0) {
            return true;
        }

        DataCollectionRequest collectionRequest = storage.getObject(DataCollectionRequest.class, new Request(
                new Columns.All(), new Condition.Equals("id", requestId)));
        if (collectionRequest == null) {
            return false;
        }

        Server server = storage.getObject(Server.class, new Request(new Columns.All()));
        if (server == null || !server.getAttributes().containsKey("dataCollection.protocols")) {
            return true;
        }
        Object selectedProtocols = server.getAttributes().get("dataCollection.protocols");
        if (!(selectedProtocols instanceof Collection<?> protocols)) {
            return false;
        }

        Position latestPosition = storage.getObject(Position.class, new Request(
                new Columns.Include("protocol"),
                new Condition.Equals("deviceId", command.getDeviceId()),
                new Order("fixTime", true, 1)));
        if (latestPosition == null || latestPosition.getProtocol() == null
                || !protocols.contains(latestPosition.getProtocol())) {
            return false;
        }

        // Requests created before protocol metadata was added keep the former native-command behavior.
        if (collectionRequest.getProtocol() == null) {
            BaseProtocol legacyProtocol = serverManager.getProtocol(latestPosition.getProtocol());
            return Command.TYPE_POSITION_SINGLE.equals(command.getType()) && legacyProtocol != null
                    && legacyProtocol.getSupportedDataCommands().contains(Command.TYPE_POSITION_SINGLE);
        }

        if (!latestPosition.getProtocol().equalsIgnoreCase(collectionRequest.getProtocol())) {
            return false;
        }

        if ("gt06".equalsIgnoreCase(collectionRequest.getProtocol())) {
            if (!Command.TYPE_CUSTOM.equals(command.getType())) {
                return false;
            }
            Device device = storage.getObject(Device.class, new Request(
                    new Columns.All(), new Condition.Equals("id", command.getDeviceId())));
            if (device == null) {
                return false;
            }
            String selectedCommand = resolveGt06Command(device, server);
            return selectedCommand != null
                    && selectedCommand.equals(command.getString(Command.KEY_DATA))
                    && selectedCommand.equals(collectionRequest.getCommand());
        }

        BaseProtocol protocol = serverManager.getProtocol(latestPosition.getProtocol());
        return Command.TYPE_POSITION_SINGLE.equals(command.getType())
                && protocol != null && protocol.getSupportedDataCommands().contains(Command.TYPE_POSITION_SINGLE);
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
            if (!(profile instanceof Map<?, ?> map)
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

    public Collection<Command> readQueuedCommands(long deviceId, int count) {
        try {
            var commands = storage.getObjects(QueuedCommand.class, new Request(
                    new Columns.All(),
                    new Condition.Equals("deviceId", deviceId),
                    new Order("id", false, count)));
            Map<Event, Position> events = new HashMap<>();
            List<Command> result = new ArrayList<>();
            for (QueuedCommand queuedCommand : commands) {
                storage.removeObject(QueuedCommand.class, new Request(
                        new Condition.Equals("id", queuedCommand.getId())));

                Command command = queuedCommand.toCommand();
                if (!isAutomaticDataCollectionRequestSelected(command)) {
                    long requestId = command.getLong(DataCollectionRequest.REQUEST_ID_ATTRIBUTE);
                    if (requestId != 0) {
                        storage.removeObject(DataCollectionRequest.class, new Request(
                                new Condition.Equals("id", requestId)));
                    }
                    continue;
                }

                Event event = new Event(Event.TYPE_QUEUED_COMMAND_SENT, command.getDeviceId());
                event.set("id", queuedCommand.getId());
                events.put(event, null);
                markDataCollectionRequestSent(command);
                result.add(command);
            }
            notificationManager.updateEvents(events);
            return result;
        } catch (StorageException e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public void updateCommand(boolean local, long deviceId) {
        if (!local) {
            DeviceSession deviceSession = connectionManager.getDeviceSession(deviceId);
            if (deviceSession != null && deviceSession.supportsLiveCommands()) {
                for (Command command : readQueuedCommands(deviceId)) {
                    deviceSession.sendCommand(command);
                }
            }
        }
    }

    public void updateNotificationToken(long deviceId, String token) {
        try {
            cacheManager.withDevice(deviceId, () -> {
                Device device = cacheManager.getObject(Device.class, deviceId);
                device.set("notificationTokens", token);
                storage.updateObject(device, new Request(
                        new Columns.Include("attributes"),
                        new Condition.Equals("id", deviceId)));
                cacheManager.invalidateObject(true, Device.class, deviceId, ObjectOperation.UPDATE);
                return null;
            });
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

}
