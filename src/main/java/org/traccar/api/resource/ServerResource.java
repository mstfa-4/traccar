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

import org.traccar.api.BaseResource;
import org.traccar.config.Config;
import org.traccar.config.Keys;
import org.traccar.database.OpenIdProvider;
import org.traccar.geocoder.Geocoder;
import org.traccar.helper.Log;
import org.traccar.helper.LogAction;
import org.traccar.helper.model.UserUtil;
import org.traccar.mail.MailManager;
import org.traccar.model.Device;
import org.traccar.model.ObjectOperation;
import org.traccar.model.Position;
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
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Collection;
import java.util.Date;
import java.util.List;
import java.util.Map;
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

    @Path("data-collection/report")
    @GET
    public Stream<Position> getDataCollectionReport(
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
        return storage.getObjectsStream(Position.class, new Request(
                new Columns.All(),
                new Condition.And(
                        new Condition.Equals("deviceId", deviceId),
                        new Condition.Between("serverTime", from, to)),
                new Order("serverTime", false, limit, 0)));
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
                "intervalMinutes", server.getInteger("dataCollection.intervalMinutes", 5));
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
        server.set("dataCollection.enabled", enabled);
        server.set("dataCollection.intervalMinutes", intervalMinutes);
        storage.updateObject(server, new Request(
                new Columns.Include("attributes"), new Condition.Equals("id", server.getId())));
        cacheManager.invalidateObject(true, Server.class, server.getId(), ObjectOperation.UPDATE);
        actionLogger.edit(request, getUserId(), server);
        return Map.of("enabled", enabled, "intervalMinutes", intervalMinutes);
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
