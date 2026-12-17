/*
 * Copyright 2015 - 2026 Anton Tananaev (anton@traccar.org)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package org.traccar.api.resource;

import org.traccar.api.BaseResource;
import org.traccar.config.Config;
import org.traccar.config.Keys;
import org.traccar.model.User;
import org.traccar.storage.StorageException;

import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.StreamingOutput;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Server-side storage and range delivery for offline PMTiles map archives.
 * Archives are kept in a dedicated folder (offlineMaps.path) that is independent
 * of the web app folder, so re-deploying a new web build never removes them.
 */
@Path("offline-maps")
@Produces(MediaType.APPLICATION_JSON)
public class OfflineMapResource extends BaseResource {

    private static final Pattern FILE_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,119}");
    private static final List<String> DOWNLOAD_HOSTS = List.of("build.protomaps.com", "maps.protomaps.com", "data.source.coop");

    @Inject
    private Config config;

    private java.nio.file.Path root() {
        return java.nio.file.Paths.get(config.getString(Keys.OFFLINE_MAPS_PATH)).toAbsolutePath().normalize();
    }

    /*
     * Legacy storage location (inside the web override folder). Older builds kept
     * the offline maps there, which meant every new web deployment wiped the
     * uploaded files. Remaining files are moved to the new location the first
     * time the resource is used.
     */
    private static final java.util.concurrent.atomic.AtomicBoolean LEGACY_MIGRATION_DONE =
            new java.util.concurrent.atomic.AtomicBoolean();

    private java.nio.file.Path legacyRoot() {
        return java.nio.file.Paths.get(config.getString(Keys.WEB_OVERRIDE, config.getString(Keys.WEB_PATH)))
                .toAbsolutePath().normalize().resolve("offline-maps");
    }

    private void migrateLegacyFiles() {
        if (LEGACY_MIGRATION_DONE.getAndSet(true)) {
            return;
        }
        try {
            java.nio.file.Path legacy = legacyRoot();
            java.nio.file.Path target = root();
            if (!Files.isDirectory(legacy) || legacy.equals(target)) {
                return;
            }
            Files.createDirectories(target);
            try (var files = Files.list(legacy)) {
                files.forEach((source) -> {
                    String name = source.getFileName().toString();
                    try {
                        java.nio.file.Path destination = target.resolve(name).normalize();
                        if (!destination.startsWith(target)) {
                            return;
                        }
                        try {
                            Files.move(source, destination,
                                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                        } catch (AtomicMoveNotSupportedException exception) {
                            Files.move(source, destination, StandardCopyOption.REPLACE_EXISTING);
                        }
                    } catch (java.io.IOException exception) {
                        // Best effort: files that cannot be moved stay in place
                        // and can be uploaded again through the UI.
                    }
                });
            }
        } catch (java.io.IOException exception) {
            // Best effort migration; the list endpoint simply reports what is
            // available in the new location.
        }
    }

    private void checkAdministrator() throws StorageException {
        long userId = getUserId();
        permissionsService.checkAdmin(userId);
        if (userId == 1) {
            return;
        }
        User user = permissionsService.getUser(userId);
        Map<String, Object> attributes = user != null ? user.getAttributes() : null;
        Object rawPermissions = attributes != null ? attributes.get("uiPermissions") : null;
        if (rawPermissions instanceof Map<?, ?> permissions) {
            Object rawActions = permissions.get("actions");
            if (rawActions instanceof Map<?, ?> actions
                    && Boolean.FALSE.equals(actions.get("settings.offlineMapsManage"))) {
                throw new SecurityException("Offline map management is disabled for this account");
            }
        }
    }

    private String safeName(String name) {
        if (name == null || !FILE_NAME.matcher(name).matches()
                || name.contains("..") || name.contains("/") || name.contains("\\")) {
            throw new IllegalArgumentException("Invalid offline map file name");
        }
        return name;
    }

    private java.nio.file.Path file(String name) {
        String safe = safeName(name);
        java.nio.file.Path result = root().resolve(safe).normalize();
        if (!result.startsWith(root())) {
            throw new IllegalArgumentException("Invalid offline map path");
        }
        return result;
    }

    @GET
    public List<Map<String, Object>> list() throws Exception {
        migrateLegacyFiles();
        java.nio.file.Path directory = root();
        Files.createDirectories(directory);
        List<Map<String, Object>> result = new ArrayList<>();
        try (var files = Files.list(directory)) {
            files.filter(path -> path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".pmtiles"))
                    .sorted()
                    .forEach(path -> {
                        try {
                            String filename = path.getFileName().toString();
                            String base = filename.substring(0, filename.length() - ".pmtiles".length());
                            java.nio.file.Path style = file(base + ".json");
                            Map<String, Object> item = new LinkedHashMap<>();
                            item.put("name", filename);
                            item.put("id", base);
                            item.put("size", Files.size(path));
                            item.put("modified", Files.getLastModifiedTime(path).toMillis());
                            item.put("styleAvailable", Files.isRegularFile(style));
                            result.add(item);
                        } catch (Exception exception) {
                            throw new RuntimeException(exception);
                        }
                    });
        }
        return result;
    }

    @POST
    @Path("{filename}")
    @Consumes(MediaType.APPLICATION_OCTET_STREAM)
    public Response upload(@PathParam("filename") String filename, InputStream input) throws Exception {
        checkAdministrator();
        String safe = safeName(filename);
        String lower = safe.toLowerCase(Locale.ROOT);
        if (!lower.endsWith(".pmtiles") && !lower.endsWith(".json")) {
            throw new IllegalArgumentException("Only .pmtiles and style .json files are supported");
        }
        java.nio.file.Path target = file(safe);
        Files.createDirectories(root());
        java.nio.file.Path temporary = Files.createTempFile(root(), ".upload-", ".tmp");
        try {
            try (InputStream source = input; OutputStream output = Files.newOutputStream(temporary,
                    StandardOpenOption.TRUNCATE_EXISTING)) {
                source.transferTo(output);
            }
            if (Files.size(temporary) == 0) {
                throw new IllegalArgumentException("Offline map files cannot be empty");
            }
            try {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException exception) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
        return Response.ok(Map.of("name", safe, "size", Files.size(target))).build();
    }

    @POST
    @Path("download")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response download(Map<String, String> body) throws Exception {
        checkAdministrator();
        String name = safeName(body.get("name"));
        if (!name.toLowerCase(Locale.ROOT).endsWith(".pmtiles")) {
            throw new IllegalArgumentException("Download target must end in .pmtiles");
        }
        URI uri = URI.create(body.get("url"));
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null
                || DOWNLOAD_HOSTS.stream().noneMatch(host -> uri.getHost().equalsIgnoreCase(host)
                    || uri.getHost().toLowerCase(Locale.ROOT).endsWith("." + host))) {
            throw new SecurityException("Only HTTPS downloads from approved public map hosts are allowed");
        }
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30))
                .followRedirects(HttpClient.Redirect.NEVER).build();
        HttpRequest request = HttpRequest.newBuilder(uri).timeout(Duration.ofHours(12)).GET().build();
        HttpResponse<InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        if (response.statusCode() != 200) {
            response.body().close();
            throw new IllegalArgumentException("Map download failed with HTTP " + response.statusCode());
        }
        return upload(name, response.body());
    }

    @GET
    @Path("{name}/style")
    @Produces(MediaType.APPLICATION_JSON)
    public Response getStyle(@PathParam("name") String name) throws Exception {
        migrateLegacyFiles();
        java.nio.file.Path style = file(name + ".json");
        if (!Files.isRegularFile(style)) {
            return Response.status(Response.Status.NOT_FOUND).build();
        }
        StreamingOutput stream = output -> Files.copy(style, output);
        return Response.ok(stream, MediaType.APPLICATION_JSON).build();
    }

    @GET
    @Path("{filename}")
    @Produces("application/vnd.pmtiles")
    public Response getArchive(@PathParam("filename") String filename, @HeaderParam("Range") String range)
            throws Exception {
        migrateLegacyFiles();
        java.nio.file.Path archive = file(filename);
        if (!filename.toLowerCase(Locale.ROOT).endsWith(".pmtiles") || !Files.isRegularFile(archive)) {
            return Response.status(Response.Status.NOT_FOUND).build();
        }
        long size = Files.size(archive);
        long start = 0;
        long end = size - 1;
        boolean partial = range != null && range.startsWith("bytes=");
        if (partial) {
            String[] values = range.substring(6).split("-", 2);
            try {
                start = Long.parseLong(values[0]);
                if (values.length > 1 && !values[1].isEmpty()) {
                    end = Long.parseLong(values[1]);
                }
            } catch (NumberFormatException exception) {
                return Response.status(416).header("Content-Range", "bytes */" + size).build();
            }
            if (start < 0 || end < start || start >= size) {
                return Response.status(416).header("Content-Range", "bytes */" + size).build();
            }
            end = Math.min(end, size - 1);
        }
        long length = end - start + 1;
        long offset = start;
        StreamingOutput stream = output -> {
            try (var input = Files.newInputStream(archive)) {
                input.skipNBytes(offset);
                byte[] buffer = new byte[128 * 1024];
                long remaining = length;
                while (remaining > 0) {
                    int count = input.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                    if (count < 0) {
                        break;
                    }
                    output.write(buffer, 0, count);
                    remaining -= count;
                }
            }
        };
        Response.ResponseBuilder builder = Response.status(partial ? 206 : 200)
                .entity(stream).type("application/vnd.pmtiles")
                .header("Accept-Ranges", "bytes")
                .header("Content-Length", length)
                .header("Content-Disposition", "inline; filename=\"" + filename + "\"");
        if (partial) {
            builder.header("Content-Range", "bytes " + start + "-" + end + "/" + size);
        }
        return builder.build();
    }

    @DELETE
    @Path("{filename}")
    public Response remove(@PathParam("filename") String filename) throws Exception {
        checkAdministrator();
        String safe = safeName(filename);
        if (!safe.toLowerCase(Locale.ROOT).endsWith(".pmtiles")) {
            throw new IllegalArgumentException("Only PMTiles archives can be removed here");
        }
        Files.deleteIfExists(file(safe));
        String base = safe.substring(0, safe.length() - ".pmtiles".length());
        Files.deleteIfExists(file(base + ".json"));
        return Response.noContent().build();
    }
}
