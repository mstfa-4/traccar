/*
 * Copyright 2015 - 2026 Anton Tananaev (anton@traccar.org)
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
package org.traccar.api.resource;

import org.traccar.BaseProtocol;
import org.traccar.ServerManager;
import org.traccar.api.BaseResource;
import org.traccar.command.CommandSender;
import org.traccar.command.CommandSenderManager;
import org.traccar.config.Config;
import org.traccar.config.Keys;
import org.traccar.database.OpenIdProvider;
import org.traccar.geocoder.Geocoder;
import org.traccar.helper.Log;
import org.traccar.helper.LogAction;
import org.traccar.helper.model.UserUtil;
import org.traccar.mail.MailManager;
import org.traccar.model.Command;
import org.traccar.model.DataCollectionRequest;
import org.traccar.model.Device;
import org.traccar.model.ObjectOperation;
import org.traccar.model.Position;
import org.traccar.model.ProtocolSettings;
import org.traccar.model.Server;
import org.traccar.model.User;
import org.traccar.model.UserRestrictions;
import org.traccar.session.cache.CacheManager;
import org.traccar.sms.SmsManager;
import org.traccar.storage.StorageException;
import org.traccar.storage.query.Columns;
import org.traccar.storage.query.Condition;
import org.traccar.storage.query.Order;
import org.traccar.storage.query.Request;

import jakarta.annotation.Nullable;
import jakarta.annotation.security.PermitAll;
import jakarta.inject.Inject;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.StreamingOutput;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.stream.Stream;

@Path("server")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class ServerResource extends BaseResource {

    @Inject
    private Config config;

    @Inject
    private CacheManager cacheManager;

    @Inject
    private ServerManager serverManager;

    @Inject
    private CommandSenderManager commandSenderManager;

    @Inject
    private MailManager mailManager;

    @Inject
    @Nullable
    private SmsManager smsManager;

    @Inject
    @Nullable
    private OpenIdProvider openIdProvider;

    @Inject
    @Nullable
    private Geocoder geocoder;

    @Inject
    private LogAction actionLogger;

    @Context
    private HttpServletRequest request;

    @PermitAll
    @GET
    public Server get() throws StorageException {
        Server server = storage.getObject(Server.class, new Request(new Columns.All()));
        server.setEmailEnabled(mailManager.getEmailEnabled());
        server.setTextEnabled(smsManager != null);
        server.setGeocoderEnabled(geocoder != null);
        server.setOpenIdEnabled(openIdProvider != null);
        server.setOpenIdForce(openIdProvider != null && openIdProvider.getForce());
        User user = permissionsService.getUser(getUserId());
        if (user != null) {
            if (user.getAdministrator()) {
                server.setStorageSpace(Log.getStorageSpace());
            }
        } else {
            server.setNewServer(UserUtil.isEmpty(storage));
        }
        return server;
    }

    @PUT
    public Response update(Server server) throws Exception {
        permissionsService.checkAdmin(getUserId());
        Object faviconValue = server.getAttributes() != null ? server.getAttributes().get("ui.favicon") : null;
        if (faviconValue instanceof String favicon && !favicon.isBlank()) {
            if (!favicon.matches("(?iu)[\\p{L}\\p{N} _.-]+\\.(ico|png)")
                    || !Paths.get(favicon).getFileName().toString().equals(favicon)) {
                return Response.status(Response.Status.BAD_REQUEST).entity("Invalid favicon file name").build();
            }
            var root = getFileRoot().toAbsolutePath().normalize();
            var faviconPath = root.resolve(favicon).normalize();
            if (!faviconPath.startsWith(root) || !Files.isRegularFile(faviconPath)) {
                return Response.status(Response.Status.BAD_REQUEST).entity("Favicon file does not exist").build();
            }
            byte[] signature = new byte[8];
            try (var input = Files.newInputStream(faviconPath)) {
                int length = input.read(signature);
                boolean png = length == 8
                        && (signature[0] & 0xff) == 0x89 && signature[1] == 0x50
                        && signature[2] == 0x4e && signature[3] == 0x47
                        && signature[4] == 0x0d && signature[5] == 0x0a
                        && signature[6] == 0x1a && signature[7] == 0x0a;
                int icoImageCount = length >= 6
                        ? (signature[4] & 0xff) | ((signature[5] & 0xff) << 8) : 0;
                boolean ico = length >= 6 && signature[0] == 0 && signature[1] == 0
                        && signature[2] == 1 && signature[3] == 0 && icoImageCount > 0;
                if (!png && !ico) {
                    return Response.status(Response.Status.BAD_REQUEST).entity("Invalid favicon image").build();
                }
            }
        }
        storage.updateObject(server, new Request(
                new Columns.Exclude("id"),
                new Condition.Equals("id", server.getId())));
        cacheManager.invalidateObject(true, Server.class, server.getId(), ObjectOperation.UPDATE);
        actionLogger.edit(request, getUserId(), server);
        return Response.ok(server).build();
    }

    private void checkPrimaryAdministrator() throws StorageException {
        if (getUserId() != 1) {
            throw new SecurityException("Only the primary administrator (user 1) can manage data collection");
        }
        permissionsService.checkAdmin(getUserId());
    }

    private void checkDataCollectionPageAccess() throws StorageException {
        User user = permissionsService.getUser(getUserId());
        if (user == null || !user.hasUiPagePermission("settings")
                || !user.hasUiPagePermission("settings.dataCollection")) {
            throw new SecurityException("Data collection page access is disabled for this account");
        }
    }

    @Path("data-collection/capability")
    @GET
    public Map<String, Object> getDataCollectionCapability(@QueryParam("deviceId") long deviceId)
            throws StorageException {
        checkDataCollectionPageAccess();
        if (deviceId <= 0) {
            throw new BadRequestException("A valid device is required");
        }
        permissionsService.checkPermission(Device.class, getUserId(), deviceId);
        Device device = storage.getObject(Device.class, new Request(
                new Columns.All(), new Condition.Equals("id", deviceId)));
        if (device == null) {
            throw new BadRequestException("Device not found");
        }

        Map<String, Object> result = new LinkedHashMap<>();
        CommandSender sender = commandSenderManager.getSender(device);
        Position latestPosition = storage.getObject(Position.class, new Request(
                new Columns.Include("protocol"),
                new Condition.Equals("deviceId", deviceId),
                new Order("fixTime", true, 1)));
        if (latestPosition == null || latestPosition.getProtocol() == null) {
            result.put("supported", sender != null
                    ? sender.getSupportedCommands().contains(Command.TYPE_POSITION_SINGLE) : null);
            result.put("source", sender != null ? "commandSender" : "unknown");
            result.put("protocol", null);
            return result;
        }

        String protocolName = latestPosition.getProtocol();
        result.put("protocol", protocolName);
        if ("gt06".equalsIgnoreCase(protocolName)) {
            Server server = storage.getObject(Server.class, new Request(new Columns.All()));
            String profileCommand = server != null ? getGt06ProfileCommand(device, server) : null;
            boolean senderSupportsCustom = sender == null || sender.getSupportedCommands().contains(Command.TYPE_CUSTOM);
            result.put("supported", profileCommand != null && senderSupportsCustom);
            result.put("source", sender != null ? "gt06CommandSender" : "gt06Profile");
            result.put("command", profileCommand);
            result.put("deviceModel", device.getModel());
            return result;
        }

        if (sender != null) {
            result.put("supported", sender.getSupportedCommands().contains(Command.TYPE_POSITION_SINGLE));
            result.put("source", "commandSender");
            return result;
        }

        BaseProtocol protocol = serverManager.getProtocol(protocolName);
        result.put("supported", protocol != null
                && protocol.getSupportedDataCommands().contains(Command.TYPE_POSITION_SINGLE));
        result.put("source", "protocol");
        return result;
    }

    @Path("data-collection/report")
    @GET
    public List<Map<String, Object>> getDataCollectionReport(
            @QueryParam("deviceId") long deviceId,
            @QueryParam("from") Date from,
            @QueryParam("to") Date to) throws StorageException {
        checkDataCollectionPageAccess();
        permissionsService.checkRestriction(getUserId(), UserRestrictions::getDisableReports);
        if (deviceId <= 0 || from == null || to == null || to.before(from)) {
            throw new BadRequestException("A valid device and from/to date range are required");
        }
        permissionsService.checkPermission(Device.class, getUserId(), deviceId);
        int limit = config.getInteger(Keys.REPORT_MAX_POSITIONS);
        List<DataCollectionRequest> requests = storage.getObjects(DataCollectionRequest.class, new Request(
                new Columns.All(),
                new Condition.And(
                        new Condition.Equals("deviceId", deviceId),
                        new Condition.Between("requestedAt", from, to)),
                new Order("requestedAt", true, limit, 0)));

        List<Map<String, Object>> result = new java.util.ArrayList<>();
        for (DataCollectionRequest collectionRequest : requests) {
            boolean legacyLocationResponse = collectionRequest.getProtocol() == null
                    && collectionRequest.getResponsePositionId() > 0;
            boolean locationReceived = collectionRequest.getLocationReceived() || legacyLocationResponse;
            Position locationPosition = locationReceived && collectionRequest.getResponsePositionId() > 0
                    ? storage.getObject(Position.class, new Request(
                            new Columns.All(),
                            new Condition.Equals("id", collectionRequest.getResponsePositionId())))
                    : null;
            Position statusPosition = collectionRequest.getStatusReceived()
                    && collectionRequest.getStatusPositionId() > 0
                    ? storage.getObject(Position.class, new Request(
                            new Columns.All(),
                            new Condition.Equals("id", collectionRequest.getStatusPositionId())))
                    : null;
            Position statusSource = statusPosition != null ? statusPosition : locationPosition;
            boolean gt06Request = "gt06".equalsIgnoreCase(collectionRequest.getProtocol());
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", collectionRequest.getId());
            item.put("protocol", collectionRequest.getProtocol());
            item.put("deviceModel", collectionRequest.getDeviceModel());
            item.put("command", collectionRequest.getCommand());
            item.put("requestedAt", collectionRequest.getRequestedAt());
            item.put("sent", collectionRequest.getSent());
            item.put("sentAt", collectionRequest.getSentAt());
            item.put("responded", collectionRequest.getResponded());
            item.put("locationReceived", locationReceived);
            item.put("statusReceived", collectionRequest.getStatusReceived());
            item.put("responseAt", collectionRequest.getResponseAt());
            Date locationServerTime = locationPosition != null ? locationPosition.getServerTime() : null;
            Date statusServerTime = statusPosition != null ? statusPosition.getServerTime() : null;
            item.put("serverTime", locationServerTime == null ? statusServerTime
                    : statusServerTime == null || locationServerTime.after(statusServerTime)
                    ? locationServerTime : statusServerTime);
            item.put("fixTime", locationPosition != null
                    && (!gt06Request || hasCollectionAttribute(locationPosition, "dataCollectionFixTimeReceived"))
                    ? locationPosition.getFixTime() : null);
            item.put("latitude", locationPosition != null && locationPosition.getValid()
                    ? locationPosition.getLatitude() : null);
            item.put("longitude", locationPosition != null && locationPosition.getValid()
                    ? locationPosition.getLongitude() : null);
            item.put("speed", locationPosition != null
                    && (!gt06Request || hasCollectionAttribute(locationPosition, "dataCollectionSpeedReceived"))
                    ? locationPosition.getSpeed() : null);
            item.put("course", locationPosition != null
                    && (!gt06Request || hasCollectionAttribute(locationPosition, "dataCollectionCourseReceived"))
                    ? locationPosition.getCourse() : null);
            item.put("altitude", locationPosition != null
                    && (!gt06Request || hasCollectionAttribute(locationPosition, "dataCollectionAltitudeReceived"))
                    ? locationPosition.getAltitude() : null);
            item.put("ignition", getPositionAttribute(statusSource, Position.KEY_IGNITION));
            item.put("distance", getPositionAttribute(locationPosition, Position.KEY_DISTANCE));
            // Distance values are only meaningful for an actual location response.
            // Do not fill them from a heartbeat carrying no new GPS fix.
            item.put("totalDistance", getPositionAttribute(locationPosition, Position.KEY_TOTAL_DISTANCE));
            Object gsm = getPositionAttribute(statusSource, "gsmSignalLevel");
            if (gsm == null && !gt06Request) {
                gsm = getPositionAttribute(statusSource, Position.KEY_RSSI);
            }
            item.put("gsm", gsm);
            item.put("gprs", firstPositionAttribute(statusSource,
                    "gprsSignal", "gprsRssi", "gprsLevel", "gprsAntenna", "gprs", "gprsQuality"));
            Object batteryLevel = getPositionAttribute(statusSource, Position.KEY_BATTERY_LEVEL);
            if (batteryLevel instanceof Number number
                    && (number.doubleValue() < 0 || number.doubleValue() > 100)) {
                batteryLevel = null;
            }
            item.put("batteryLevel", batteryLevel);
            item.put("powerLevel", getPositionAttribute(statusSource, "powerLevel"));
            result.add(item);
        }
        return result;
    }

    private static boolean hasCollectionAttribute(Position position, String name) {
        return position != null && Boolean.TRUE.equals(position.getAttributes().get(name));
    }

    private static Object getPositionAttribute(Position position, String name) {
        return position != null ? position.getAttributes().get(name) : null;
    }

    private static Object firstPositionAttribute(Position position, String... names) {
        if (position == null) {
            return null;
        }
        for (String name : names) {
            Object value = position.getAttributes().get(name);
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    @Path("status")
    @GET
    public Map<String, Object> getSystemStatus() throws StorageException {
        permissionsService.checkAdmin(getUserId());
        User user = permissionsService.getUser(getUserId());
        if (user == null || !user.hasUiPagePermission("settings")
                || !user.hasUiPagePermission("settings.serverStatus")) {
            throw new SecurityException("Server status page access is disabled for this account");
        }

        var operatingSystem = ManagementFactory.getOperatingSystemMXBean();
        var runtime = ManagementFactory.getRuntimeMXBean();
        var memory = ManagementFactory.getMemoryMXBean();
        var heap = memory.getHeapMemoryUsage();
        var nonHeap = memory.getNonHeapMemoryUsage();
        var threads = ManagementFactory.getThreadMXBean();
        com.sun.management.OperatingSystemMXBean extendedOperatingSystem =
                operatingSystem instanceof com.sun.management.OperatingSystemMXBean extended
                        ? extended : null;

        long totalMemory = extendedOperatingSystem != null ? extendedOperatingSystem.getTotalMemorySize() : -1;
        long freeMemory = extendedOperatingSystem != null ? extendedOperatingSystem.getFreeMemorySize() : -1;
        long totalSwap = extendedOperatingSystem != null ? extendedOperatingSystem.getTotalSwapSpaceSize() : -1;
        long freeSwap = extendedOperatingSystem != null ? extendedOperatingSystem.getFreeSwapSpaceSize() : -1;
        double cpuLoad = extendedOperatingSystem != null ? extendedOperatingSystem.getCpuLoad() : -1;
        double processCpuLoad = extendedOperatingSystem != null ? extendedOperatingSystem.getProcessCpuLoad() : -1;

        File disk = new File(System.getProperty("user.dir", ".")).getAbsoluteFile();
        long diskTotal = disk.getTotalSpace();
        long diskFree = disk.getFreeSpace();

        Map<String, Object> status = new LinkedHashMap<>();
        status.put("timestamp", new Date());
        status.put("osName", operatingSystem.getName());
        status.put("osVersion", operatingSystem.getVersion());
        status.put("osArchitecture", operatingSystem.getArch());
        status.put("javaVersion", System.getProperty("java.version"));
        status.put("javaVm", runtime.getVmName());
        status.put("javaVendor", runtime.getVmVendor());
        status.put("javaHome", System.getProperty("java.home"));
        status.put("availableProcessors", operatingSystem.getAvailableProcessors());
        status.put("systemCpuPercent", asPercent(cpuLoad));
        status.put("processCpuPercent", asPercent(processCpuLoad));
        status.put("systemLoadAverage", operatingSystem.getSystemLoadAverage());
        status.put("systemMemoryTotal", totalMemory);
        status.put("systemMemoryFree", freeMemory);
        status.put("systemMemoryUsed", totalMemory >= 0 && freeMemory >= 0 ? totalMemory - freeMemory : -1);
        status.put("systemMemoryPercent", totalMemory > 0 && freeMemory >= 0
                ? asPercent((totalMemory - freeMemory) / (double) totalMemory) : -1);
        status.put("systemSwapTotal", totalSwap);
        status.put("systemSwapFree", freeSwap);
        status.put("systemSwapUsed", totalSwap >= 0 && freeSwap >= 0 ? totalSwap - freeSwap : -1);
        status.put("systemSwapPercent", totalSwap > 0 && freeSwap >= 0
                ? asPercent((totalSwap - freeSwap) / (double) totalSwap) : -1);
        status.put("heapUsed", heap.getUsed());
        status.put("heapCommitted", heap.getCommitted());
        status.put("heapMax", heap.getMax());
        status.put("heapPercent", heap.getMax() > 0 ? asPercent(heap.getUsed() / (double) heap.getMax()) : -1);
        status.put("nonHeapUsed", nonHeap.getUsed());
        status.put("nonHeapCommitted", nonHeap.getCommitted());
        status.put("diskPath", disk.getPath());
        status.put("diskTotal", diskTotal);
        status.put("diskFree", diskFree);
        status.put("diskUsable", disk.getUsableSpace());
        status.put("diskUsed", diskTotal > 0 ? diskTotal - diskFree : -1);
        status.put("diskPercent", diskTotal > 0 ? asPercent((diskTotal - diskFree) / (double) diskTotal) : -1);
        status.put("uptime", runtime.getUptime());
        status.put("threadCount", threads.getThreadCount());
        status.put("peakThreadCount", threads.getPeakThreadCount());
        status.put("timezone", TimeZone.getDefault().getID());
        return status;
    }

    private static double asPercent(double ratio) {
        return ratio < 0 ? -1 : Math.round(ratio * 10000.0) / 100.0;
    }

    private static final String DATA_COLLECTION_PROTOCOLS_ATTRIBUTE = "dataCollection.protocols";
    private static final String DATA_COLLECTION_GT06_PROFILES_ATTRIBUTE = "dataCollection.gt06Profiles";
    private static final Set<String> GT06_COLLECTION_COMMANDS = Set.of("DWXX#");

    private String getGt06ProfileCommand(Device device, Server server) {
        String model = device.getModel() != null ? device.getModel().trim() : "";
        if (model.isEmpty()) {
            return null;
        }
        for (Map<String, String> profile : getGt06Profiles(server)) {
            String profileModel = profile.get("model");
            if (!"*".equals(profileModel) && profileModel.equalsIgnoreCase(model)) {
                return profile.get("command");
            }
        }
        return null;
    }

    private List<Map<String, String>> getGt06Profiles(Server server) {
        Object value = server.getAttributes().get(DATA_COLLECTION_GT06_PROFILES_ATTRIBUTE);
        if (value instanceof Collection<?> profiles) {
            List<Map<String, String>> result = new ArrayList<>();
            for (Object profile : profiles) {
                if (profile instanceof Map<?, ?> map) {
                    Object modelValue = map.get("model");
                    Object commandValue = map.get("command");
                    if (modelValue instanceof String model && !model.isBlank() && !"*".equals(model.trim())
                            && commandValue instanceof String command
                            && GT06_COLLECTION_COMMANDS.contains(command)) {
                        result.add(Map.of("model", model.trim(), "command", command));
                    }
                }
            }
            return result;
        }
        // Do not assume that every GT06-compatible model accepts the same command.
        // Administrators must explicitly enable a query command for each exact model.
        return List.of();
    }

    private List<String> getAvailableDataCollectionProtocols() throws StorageException {
        return storage.getObjects(ProtocolSettings.class, new Request(
                new Columns.Include("protocol"), new Order("protocol")))
                .stream()
                .map(ProtocolSettings::getProtocol)
                .filter(protocol -> protocol != null && !protocol.isBlank())
                .toList();
    }

    private List<String> getSelectedDataCollectionProtocols(Server server) throws StorageException {
        List<String> availableProtocols = getAvailableDataCollectionProtocols();
        Object value = server.getAttributes().get(DATA_COLLECTION_PROTOCOLS_ATTRIBUTE);
        if (value instanceof Collection<?> configuredProtocols) {
            Set<String> available = new HashSet<>(availableProtocols);
            return configuredProtocols.stream()
                    .filter(String.class::isInstance)
                    .map(String.class::cast)
                    .filter(available::contains)
                    .distinct()
                    .toList();
        }
        if (server.getAttributes().containsKey(DATA_COLLECTION_PROTOCOLS_ATTRIBUTE)) {
            return List.of();
        }
        // Preserve the previous behavior for installations that have not saved a protocol selection yet.
        return availableProtocols;
    }

    @Path("data-collection")
    @GET
    public Map<String, Object> getDataCollectionSettings() throws StorageException {
        checkPrimaryAdministrator();
        Server server = storage.getObject(Server.class, new Request(new Columns.All()));
        if (server == null) {
            throw new BadRequestException("Server settings are not initialized");
        }
        return Map.of(
                "enabled", server.getBoolean("dataCollection.enabled"),
                "intervalMinutes", server.getInteger("dataCollection.intervalMinutes", 5),
                "protocols", getSelectedDataCollectionProtocols(server),
                "gt06Profiles", getGt06Profiles(server));
    }

    @Path("data-collection")
    @PUT
    public Map<String, Object> updateDataCollectionSettings(Map<String, Object> settings) throws Exception {
        checkPrimaryAdministrator();
        Object enabledValue = settings != null ? settings.get("enabled") : null;
        Object intervalValue = settings != null ? settings.get("intervalMinutes") : null;
        if (!(enabledValue instanceof Boolean enabled) || !(intervalValue instanceof Number intervalNumber)) {
            throw new BadRequestException("Both enabled and intervalMinutes are required");
        }
        int intervalMinutes = intervalNumber.intValue();
        if (intervalMinutes < 1 || intervalMinutes > 1440 || intervalNumber.doubleValue() != intervalMinutes) {
            throw new BadRequestException("intervalMinutes must be an integer between 1 and 1440");
        }

        Server server = storage.getObject(Server.class, new Request(new Columns.All()));
        if (server == null) {
            throw new BadRequestException("Server settings are not initialized");
        }

        List<String> selectedProtocols;
        if (settings != null && settings.containsKey("protocols")) {
            Object protocolsValue = settings.get("protocols");
            if (!(protocolsValue instanceof Collection<?> requestedProtocols)) {
                throw new BadRequestException("protocols must be an array of protocol names");
            }
            Set<String> availableProtocols = new HashSet<>(getAvailableDataCollectionProtocols());
            Set<String> uniqueProtocols = new LinkedHashSet<>();
            for (Object requestedProtocol : requestedProtocols) {
                if (!(requestedProtocol instanceof String protocolName)
                        || !availableProtocols.contains(protocolName)) {
                    throw new BadRequestException("Unknown data collection protocol: " + requestedProtocol);
                }
                uniqueProtocols.add(protocolName);
            }
            selectedProtocols = new ArrayList<>(uniqueProtocols);
        } else {
            // Older clients may omit the new field; retain the currently configured selection.
            selectedProtocols = getSelectedDataCollectionProtocols(server);
        }

        List<Map<String, String>> gt06Profiles = getGt06Profiles(server);
        if (settings != null && settings.containsKey("gt06Profiles")) {
            Object profilesValue = settings.get("gt06Profiles");
            if (!(profilesValue instanceof Collection<?> requestedProfiles)) {
                throw new BadRequestException("gt06Profiles must be an array");
            }
            List<Map<String, String>> validatedProfiles = new ArrayList<>();
            Set<String> configuredModels = new HashSet<>();
            for (Object profile : requestedProfiles) {
                if (!(profile instanceof Map<?, ?> profileMap)
                        || !(profileMap.get("model") instanceof String model)
                        || model.isBlank()
                        || "*".equals(model.trim())
                        || !(profileMap.get("command") instanceof String command)
                        || !GT06_COLLECTION_COMMANDS.contains(command)) {
                    throw new BadRequestException("Each GT06 profile requires an exact device model and a supported GPRS query command");
                }
                String normalizedModel = model.trim().toUpperCase(java.util.Locale.ROOT);
                if (!configuredModels.add(normalizedModel)) {
                    throw new BadRequestException("Duplicate GT06 model profile: " + model.trim());
                }
                validatedProfiles.add(Map.of("model", model.trim(), "command", command));
            }
            gt06Profiles = validatedProfiles;
        }

        server.set("dataCollection.enabled", enabled);
        server.set("dataCollection.intervalMinutes", intervalMinutes);
        server.getAttributes().put(DATA_COLLECTION_PROTOCOLS_ATTRIBUTE, selectedProtocols);
        server.getAttributes().put(DATA_COLLECTION_GT06_PROFILES_ATTRIBUTE, gt06Profiles);
        storage.updateObject(server, new Request(
                new Columns.Include("attributes"), new Condition.Equals("id", server.getId())));
        cacheManager.invalidateObject(true, Server.class, server.getId(), ObjectOperation.UPDATE);
        actionLogger.edit(request, getUserId(), server);
        return Map.of(
                "enabled", enabled,
                "intervalMinutes", intervalMinutes,
                "protocols", selectedProtocols,
                "gt06Profiles", gt06Profiles);
    }

    @Path("geocode")
    @GET
    public String geocode(@QueryParam("latitude") double latitude, @QueryParam("longitude") double longitude) {
        if (geocoder != null) {
            return geocoder.getAddress(latitude, longitude, null);
        } else {
            throw new RuntimeException("Reverse geocoding is not enabled");
        }
    }

    @Path("timezones")
    @GET
    public Collection<String> timezones() {
        return List.of(TimeZone.getAvailableIDs());
    }

    private java.nio.file.Path getFileRoot() {
        return Paths.get(config.getString(Keys.WEB_OVERRIDE, config.getString(Keys.WEB_PATH))).normalize();
    }

    @Path("file")
    @GET
    public List<String> getFiles() throws IOException, StorageException {
        permissionsService.checkAdmin(getUserId());
        var root = getFileRoot();
        try (var files = Files.exists(root) ? Files.list(root) : Stream.<java.nio.file.Path>empty()) {
            return files.filter(Files::isRegularFile)
                    .map(path -> path.getFileName().toString()).sorted().toList();
        }
    }

    /*
     * خواندن عمومی فایل‌های تصویری override (requirement #7 — رفع خطای 404 فاوآیکن):
     *
     * پیش‌تر مرورگر آدرس /override/favicon.ico را مستقیم از سرور می‌خواست؛ اما در
     * استقرار پشت nginx/CDN، مسیر /override/ به سرو «استاتیک» nginx می‌رود و
     * هرگز به سرولت override برنامه نمی‌رسد؛ نتیجه، خطای دائمی 404 بود حتی وقتی
     * مدیر فایل فاوآیکن را در تنظیمات سرور ذخیره کرده بود.
     *
     * این نقطه‌پایانی عمومی (PermitAll) همان فایل را از طریق API (که همیشه توسط
     * nginx به برنامه پراکسی می‌شود) ارائه می‌کند؛ بنابراین فاوآیکن انتخابی مدیر
     * واقعاً به‌عنوان آیکن سربرگ مرورگر استفاده می‌شود — حتی پیش از ورود کاربر.
     *
     * محدودیت‌ها: فقط فایل‌های سطح اول (بدون زیرپوشه) با پسوندهای تصویری
     * .ico/.png/.gif/.jpg/.jpeg/.webp/.svg ارائه می‌شوند تا محتوای غیر تصویری
     * پوشه override از این مسیر قابل دسترسی نباشد.
     */
    @Path("file/{path}")
    @GET
    @PermitAll
    public Response getFile(@PathParam("path") String path) throws IOException {
        if (path == null || !path.matches("(?iu)[\\p{L}\\p{N} _.-]+\\.(ico|png|gif|jpe?g|webp|svg)")
                || path.contains("..") || path.contains("/") || path.contains("\\")) {
            return Response.status(Response.Status.NOT_FOUND)
                    .header("Cache-Control", "no-store").build();
        }
        var root = getFileRoot();
        var file = root.resolve(path).normalize();
        if (!file.startsWith(root) || !Files.isRegularFile(file)) {
            /* 404 نباید در کش CDN/مرورگر بماند تا پس از بارگذاری فایل بی‌درنگ قابل نمایش باشد */
            return Response.status(Response.Status.NOT_FOUND)
                    .header("Cache-Control", "no-store").build();
        }
        String lower = path.toLowerCase(java.util.Locale.ROOT);
        String type;
        if (lower.endsWith(".ico")) {
            type = "image/x-icon";
        } else if (lower.endsWith(".png")) {
            type = "image/png";
        } else if (lower.endsWith(".gif")) {
            type = "image/gif";
        } else if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) {
            type = "image/jpeg";
        } else if (lower.endsWith(".webp")) {
            type = "image/webp";
        } else {
            type = "image/svg+xml";
        }
        StreamingOutput stream = output -> Files.copy(file, output);
        return Response.ok(stream, type)
                .header("Content-Length", Files.size(file))
                .header("Content-Disposition", "inline; filename=\"" + file.getFileName() + "\"")
                /* نام فایل ثابت است؛ کلاینت خودش پارامتر ?v= تاریخ می‌چسباند تا کش بشکند */
                .header("Cache-Control", "public, max-age=3600")
                .build();
    }

    @Path("file/{path}")
    @POST
    @Consumes("*/*")
    public Response uploadFile(@PathParam("path") String path, File inputFile) throws IOException, StorageException {
        permissionsService.checkAdmin(getUserId());
        var rootPath = getFileRoot();
        var outputPath = rootPath.resolve(path).normalize();
        if (!outputPath.startsWith(rootPath)) {
            return Response.status(Response.Status.BAD_REQUEST).build();
        }

        var directoryPath = outputPath.getParent();
        if (directoryPath != null) {
            Files.createDirectories(directoryPath);
        }

        try (var input = new FileInputStream(inputFile); var output = new FileOutputStream(outputPath.toFile())) {
            input.transferTo(output);
        }
        return Response.ok().build();
    }

    @Path("file/{path}")
    @DELETE
    public Response deleteFile(@PathParam("path") String path) throws IOException, StorageException {
        permissionsService.checkAdmin(getUserId());
        var root = getFileRoot();
        var file = root.resolve(path).normalize();
        if (!file.startsWith(root) || !Files.isRegularFile(file)) {
            return Response.status(Response.Status.BAD_REQUEST).build();
        }
        Files.delete(file);
        return Response.noContent().build();
    }

    @Path("gc")
    @GET
    public Response gc() throws StorageException {
        permissionsService.checkAdmin(getUserId());
        System.gc();
        return Response.ok().build();
    }

    @Path("cache")
    @GET
    public String cache() throws StorageException {
        permissionsService.checkAdmin(getUserId());
        return cacheManager.toString();
    }

    @Path("reboot")
    @POST
    public void reboot() throws StorageException {
        permissionsService.checkAdmin(getUserId());
        System.exit(130);
    }

}
