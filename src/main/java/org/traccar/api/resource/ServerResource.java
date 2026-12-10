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
        if (sender != null) {
            result.put("supported", sender.getSupportedCommands().contains(Command.TYPE_POSITION_SINGLE));
            result.put("source", "commandSender");
            result.put("protocol", null);
            return result;
        }

        Position latestPosition = storage.getObject(Position.class, new Request(
                new Columns.Include("protocol"),
                new Condition.Equals("deviceId", deviceId),
                new Order("fixTime", true, 1)));
        if (latestPosition == null) {
            result.put("supported", null);
            result.put("source", "unknown");
            result.put("protocol", null);
            return result;
        }

        String protocolName = latestPosition.getProtocol();
        BaseProtocol protocol = serverManager.getProtocol(protocolName);
        result.put("supported", protocol != null
                && protocol.getSupportedDataCommands().contains(Command.TYPE_POSITION_SINGLE));
        result.put("source", "protocol");
        result.put("protocol", protocolName);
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
            Position position = collectionRequest.getResponded()
                    ? storage.getObject(Position.class, new Request(
                            new Columns.All(),
                            new Condition.Equals("id", collectionRequest.getResponsePositionId())))
                    : null;
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", collectionRequest.getId());
            item.put("requestedAt", collectionRequest.getRequestedAt());
            item.put("sent", collectionRequest.getSent());
            item.put("sentAt", collectionRequest.getSentAt());
            item.put("responded", collectionRequest.getResponded() && position != null);
            item.put("responseAt", position != null ? collectionRequest.getResponseAt() : null);
            item.put("serverTime", position != null ? position.getServerTime() : null);
            item.put("fixTime", position != null ? position.getFixTime() : null);
            item.put("latitude", position != null ? position.getLatitude() : null);
            item.put("longitude", position != null ? position.getLongitude() : null);
            result.add(item);
        }
        return result;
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
                "protocols", getSelectedDataCollectionProtocols(server));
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

        server.set("dataCollection.enabled", enabled);
        server.set("dataCollection.intervalMinutes", intervalMinutes);
        server.getAttributes().put(DATA_COLLECTION_PROTOCOLS_ATTRIBUTE, selectedProtocols);
        storage.updateObject(server, new Request(
                new Columns.Include("attributes"), new Condition.Equals("id", server.getId())));
        cacheManager.invalidateObject(true, Server.class, server.getId(), ObjectOperation.UPDATE);
        actionLogger.edit(request, getUserId(), server);
        return Map.of("enabled", enabled, "intervalMinutes", intervalMinutes, "protocols", selectedProtocols);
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
