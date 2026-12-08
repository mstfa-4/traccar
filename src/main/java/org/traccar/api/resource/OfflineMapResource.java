/*
 * Copyright 2026 OpenAI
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
import org.traccar.model.AttributeMap;
import org.traccar.model.Server;
import org.traccar.storage.StorageException;
import org.traccar.storage.query.Columns;
import org.traccar.storage.query.Condition;
import org.traccar.storage.query.Request;

import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.io.IOException;
import java.io.InputStream;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

@Path("maps/offline")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class OfflineMapResource extends BaseResource {

    private static final int MAX_TILES = 20_000;
    private static final int MAX_ZOOM = 18;
    private static final int MAX_TILE_BYTES = 5 * 1024 * 1024;
    private static final long MAX_TOTAL_MAP_BYTES = 1024L * 1024 * 1024;
    private static final Pattern ID_PATTERN = Pattern.compile("[a-zA-Z0-9_-]{1,60}");

    @Inject
    private Config config;

    private java.nio.file.Path getWebRoot() {
        return Paths.get(config.getString(Keys.WEB_OVERRIDE, config.getString(Keys.WEB_PATH))).normalize();
    }

    private java.nio.file.Path getOfflineRoot() {
        return Paths.get(config.getString(Keys.MEDIA_PATH)).resolve("maps").resolve("offline").normalize();
    }

    private java.nio.file.Path getLegacyOfflineRoot() {
        return getWebRoot().resolve("maps").resolve("offline").normalize();
    }

    @GET
    public List<Map<String, Object>> list() throws Exception {
        permissionsService.checkAdmin(getUserId());
        migrateLegacyOfflineMaps();
        var root = getOfflineRoot();
        if (!Files.isDirectory(root)) {
            return List.of();
        }
        List<Map<String, Object>> result = new ArrayList<>();
        try (var directories = Files.list(root)) {
            for (var directory : directories.filter(Files::isDirectory).toList()) {
                var metadataFile = directory.resolve("metadata.properties");
                if (Files.isRegularFile(metadataFile)) {
                    result.add(readMetadata(metadataFile));
                }
            }
        }
        result.sort(Comparator.comparing(item -> String.valueOf(item.get("name")), String.CASE_INSENSITIVE_ORDER));
        return result;
    }

    @POST
    public Response download(Map<String, Object> input) throws Exception {
        permissionsService.checkAdmin(getUserId());
        if (!Boolean.TRUE.equals(input.get("offlinePermissionConfirmed"))) {
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity(Map.of("error", "Confirm that the tile provider permits bulk download and offline storage"))
                    .build();
        }

        String id = stringValue(input, "id", "map-" + UUID.randomUUID().toString().replace("-", ""));
        String name = stringValue(input, "name", "نقشه آفلاین");
        String tileUrl = stringValue(input, "tileUrl", "");
        if (!ID_PATTERN.matcher(id).matches()) {
            return Response.status(Response.Status.BAD_REQUEST).entity(Map.of("error", "Invalid map id")).build();
        }
        try {
            validateTileUrl(tileUrl);
        } catch (Exception error) {
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity(Map.of("error", "Invalid public HTTPS XYZ tile URL")).build();
        }

        int minZoom = integerValue(input, "minZoom", 0);
        int maxZoom = integerValue(input, "maxZoom", 10);
        int tileSize = integerValue(input, "tileSize", 256);
        double west;
        double south;
        double east;
        double north;
        try {
            west = doubleValue(input, "west");
            south = doubleValue(input, "south");
            east = doubleValue(input, "east");
            north = doubleValue(input, "north");
        } catch (NumberFormatException error) {
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity(Map.of("error", "Invalid geographic bounds")).build();
        }
        if (minZoom < 0 || maxZoom < minZoom || maxZoom > MAX_ZOOM
                || (tileSize != 256 && tileSize != 512)
                || !Double.isFinite(west) || !Double.isFinite(south)
                || !Double.isFinite(east) || !Double.isFinite(north)
                || west < -180 || east > 180 || west >= east
                || south < -85.0511 || north > 85.0511 || south >= north) {
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity(Map.of("error", "Invalid bounds, zoom range, or tile size")).build();
        }

        List<Tile> tiles = calculateTiles(west, south, east, north, minZoom, maxZoom);
        if (tiles.size() > MAX_TILES) {
            return Response.status(Response.Status.REQUEST_ENTITY_TOO_LARGE)
                    .entity(Map.of("error", "The selected area contains too many tiles", "tileLimit", MAX_TILES,
                            "tileCount", tiles.size())).build();
        }

        var mapDirectory = getOfflineRoot().resolve(id).normalize();
        if (!mapDirectory.startsWith(getOfflineRoot())) {
            return Response.status(Response.Status.BAD_REQUEST).build();
        }
        if (Files.exists(mapDirectory)) {
            return Response.status(Response.Status.CONFLICT)
                    .entity(Map.of("error", "An offline map with this id already exists")).build();
        }
        Files.createDirectories(mapDirectory);
        String extension = tileExtension(tileUrl);
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(12))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        ExecutorService executor = Executors.newFixedThreadPool(8);
        List<Future<?>> tasks = new ArrayList<>(tiles.size());
        AtomicInteger downloaded = new AtomicInteger();
        AtomicLong downloadedBytes = new AtomicLong();
        try {
            for (Tile tile : tiles) {
                tasks.add(executor.submit(() -> {
                    String url = tileUrl.replace("{z}", Integer.toString(tile.zoom()))
                            .replace("{x}", Integer.toString(tile.x()))
                            .replace("{y}", Integer.toString(tile.y()));
                    var target = mapDirectory.resolve(Integer.toString(tile.zoom()))
                            .resolve(Integer.toString(tile.x())).resolve(tile.y() + "." + extension);
                    try {
                        Files.createDirectories(target.getParent());
                        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                                .timeout(Duration.ofSeconds(30))
                                .header("User-Agent", "GPS-Offline-Map-Downloader/1.0")
                                .GET().build();
                        HttpResponse<InputStream> response = client.send(
                                request, HttpResponse.BodyHandlers.ofInputStream());
                        if (response.statusCode() < 200 || response.statusCode() >= 300) {
                            response.body().close();
                            throw new IOException("Tile request failed with HTTP " + response.statusCode());
                        }
                        String contentType = response.headers().firstValue("Content-Type").orElse("");
                        if (!contentType.toLowerCase().startsWith("image/")) {
                            response.body().close();
                            throw new IOException("The tile service did not return an image tile");
                        }
                        byte[] tileData;
                        try (InputStream body = response.body()) {
                            tileData = body.readNBytes(MAX_TILE_BYTES + 1);
                        }
                        if (tileData.length == 0 || tileData.length > MAX_TILE_BYTES) {
                            throw new IOException("Tile response exceeded the size limit");
                        }
                        long totalBytes = downloadedBytes.addAndGet(tileData.length);
                        if (totalBytes > MAX_TOTAL_MAP_BYTES) {
                            downloadedBytes.addAndGet(-tileData.length);
                            throw new IOException("Offline map exceeded the 1 GiB storage limit");
                        }
                        var temporary = target.resolveSibling(target.getFileName() + ".part");
                        Files.write(temporary, tileData);
                        try {
                            Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING,
                                    StandardCopyOption.ATOMIC_MOVE);
                        } catch (java.nio.file.AtomicMoveNotSupportedException ignored) {
                            Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
                        }
                        downloaded.incrementAndGet();
                    } catch (Exception error) {
                        throw new RuntimeException(error);
                    }
                }));
            }
            for (Future<?> task : tasks) {
                task.get();
            }
        } catch (ExecutionException error) {
            executor.shutdownNow();
            executor.awaitTermination(5, TimeUnit.SECONDS);
            deleteDirectory(mapDirectory);
            Throwable cause = error.getCause() != null ? error.getCause() : error;
            return Response.status(Response.Status.BAD_GATEWAY)
                    .entity(Map.of("error", "Tile download failed", "detail", safeMessage(cause))).build();
        } catch (InterruptedException error) {
            executor.shutdownNow();
            executor.awaitTermination(5, TimeUnit.SECONDS);
            deleteDirectory(mapDirectory);
            Thread.currentThread().interrupt();
            throw error;
        } finally {
            executor.shutdownNow();
        }

        Map<String, Object> metadata = new HashMap<>();
        metadata.put("id", id);
        metadata.put("name", name);
        metadata.put("url", offlineTileUrl(id));
        metadata.put("tileExtension", extension);
        metadata.put("minZoom", minZoom);
        metadata.put("maxZoom", maxZoom);
        metadata.put("tileSize", tileSize);
        metadata.put("tileCount", downloaded.get());
        metadata.put("attribution", stringValue(input, "attribution", "ذخیره‌شده روی سرور"));
        metadata.put("west", west);
        metadata.put("south", south);
        metadata.put("east", east);
        metadata.put("north", north);
        writeMetadata(mapDirectory.resolve("metadata.properties"), metadata);
        updateServerCatalog(metadata, false);
        return Response.ok(metadata).build();
    }

    @Path("{id}/{z}/{x}/{y}")
    @GET
    @Produces(MediaType.WILDCARD)
    public Response tile(
            @PathParam("id") String id,
            @PathParam("z") int zoom,
            @PathParam("x") int x,
            @PathParam("y") int y) throws Exception {
        if (!ID_PATTERN.matcher(id).matches() || zoom < 0 || zoom > MAX_ZOOM) {
            return Response.status(Response.Status.NOT_FOUND).build();
        }
        long tileCount = 1L << zoom;
        if (x < 0 || y < 0 || x >= tileCount || y >= tileCount) {
            return Response.status(Response.Status.NOT_FOUND).build();
        }
        java.nio.file.Path root = getOfflineRoot();
        java.nio.file.Path directory = root.resolve(id).normalize();
        java.nio.file.Path metadataFile = directory.resolve("metadata.properties");
        if (!directory.startsWith(root) || !Files.isRegularFile(metadataFile)) {
            return Response.status(Response.Status.NOT_FOUND).build();
        }
        Map<String, Object> metadata = readMetadata(metadataFile);
        int minZoom = ((Number) metadata.getOrDefault("minZoom", 0)).intValue();
        int maxZoom = ((Number) metadata.getOrDefault("maxZoom", MAX_ZOOM)).intValue();
        if (zoom < minZoom || zoom > maxZoom) {
            return Response.status(Response.Status.NOT_FOUND).build();
        }
        String extension = String.valueOf(metadata.getOrDefault("tileExtension", "png")).toLowerCase();
        java.nio.file.Path tileFile = directory.resolve(Integer.toString(zoom))
                .resolve(Integer.toString(x)).resolve(y + "." + extension).normalize();
        if (!tileFile.startsWith(directory) || !Files.isRegularFile(tileFile)
                || Files.size(tileFile) > MAX_TILE_BYTES) {
            return Response.status(Response.Status.NOT_FOUND)
                    .header("Cache-Control", "public, max-age=3600").build();
        }
        String contentType = switch (extension) {
            case "jpg", "jpeg" -> "image/jpeg";
            case "webp" -> "image/webp";
            default -> "image/png";
        };
        return Response.ok(Files.readAllBytes(tileFile), contentType)
                .header("Cache-Control", "public, max-age=86400, immutable")
                .build();
    }

    @Path("{id}")
    @DELETE
    public Response remove(@PathParam("id") String id) throws Exception {
        permissionsService.checkAdmin(getUserId());
        if (!ID_PATTERN.matcher(id).matches()) {
            return Response.status(Response.Status.BAD_REQUEST).build();
        }
        var directory = getOfflineRoot().resolve(id).normalize();
        if (!directory.startsWith(getOfflineRoot()) || !Files.isDirectory(directory)) {
            return Response.status(Response.Status.NOT_FOUND).build();
        }
        deleteDirectory(directory);
        java.nio.file.Path legacyDirectory = getLegacyOfflineRoot().resolve(id).normalize();
        if (legacyDirectory.startsWith(getLegacyOfflineRoot()) && Files.isDirectory(legacyDirectory)) {
            deleteDirectory(legacyDirectory);
        }
        updateServerCatalog(Map.of("id", id), true);
        return Response.noContent().build();
    }

    private void updateServerCatalog(Map<String, Object> entry, boolean remove) throws StorageException {
        Server server = storage.getObject(Server.class, new Request(new Columns.All()));
        if (server == null) {
            return;
        }
        Map<String, Object> attributes = server.getAttributes() == null
                ? new HashMap<>() : new HashMap<>(server.getAttributes());
        List<Map<String, Object>> maps = new ArrayList<>();
        Object stored = attributes.get("offlineMaps");
        if (stored instanceof List<?> entries) {
            for (Object value : entries) {
                if (value instanceof Map<?, ?> mapEntry) {
                    Map<String, Object> map = new HashMap<>();
                    mapEntry.forEach((key, mapValue) -> map.put(String.valueOf(key), mapValue));
                    maps.add(map);
                }
            }
        }
        String id = String.valueOf(entry.get("id"));
        maps.removeIf(map -> id.equals(String.valueOf(map.get("id"))));
        if (!remove) {
            maps.add(entry);
        }
        attributes.put("offlineMaps", maps);
        server.setAttributes(new AttributeMap(attributes));
        storage.updateObject(server, new Request(new Columns.Include("attributes"),
                new Condition.Equals("id", server.getId())));
    }

    private Map<String, Object> readMetadata(java.nio.file.Path path) throws IOException {
        Properties properties = new Properties();
        try (var input = Files.newInputStream(path)) {
            properties.load(input);
        }
        Map<String, Object> result = new HashMap<>();
        String id = properties.getProperty("id", "");
        result.put("id", id);
        result.put("name", properties.getProperty("name", ""));
        result.put("url", offlineTileUrl(id));
        result.put("attribution", properties.getProperty("attribution", ""));
        String extension = properties.getProperty("tileExtension", "").toLowerCase();
        if (extension.isBlank()) {
            String oldUrl = properties.getProperty("url", "");
            java.util.regex.Matcher matcher = Pattern.compile("\\{y\\}\\.([a-zA-Z0-9]+)$").matcher(oldUrl);
            extension = matcher.find() ? matcher.group(1).toLowerCase() : "png";
        }
        if (!List.of("png", "jpg", "jpeg", "webp").contains(extension)) {
            extension = "png";
        }
        result.put("tileExtension", extension);
        for (String key : List.of("minZoom", "maxZoom", "tileSize", "tileCount")) {
            result.put(key, Integer.parseInt(properties.getProperty(key, "0")));
        }
        for (String key : List.of("west", "south", "east", "north")) {
            result.put(key, Double.parseDouble(properties.getProperty(key, "0")));
        }
        return result;
    }

    private String offlineTileUrl(String id) {
        return "api/maps/offline/" + id + "/{z}/{x}/{y}";
    }

    private void migrateLegacyOfflineMaps() throws Exception {
        java.nio.file.Path legacyRoot = getLegacyOfflineRoot();
        java.nio.file.Path targetRoot = getOfflineRoot();
        if (legacyRoot.equals(targetRoot) || !Files.isDirectory(legacyRoot)) {
            return;
        }
        Files.createDirectories(targetRoot);
        try (var directories = Files.list(legacyRoot)) {
            for (java.nio.file.Path source : directories.filter(Files::isDirectory).toList()) {
                String id = source.getFileName().toString();
                if (!ID_PATTERN.matcher(id).matches()) {
                    continue;
                }
                java.nio.file.Path target = targetRoot.resolve(id).normalize();
                if (!target.startsWith(targetRoot)) {
                    continue;
                }
                // Merge as well as migrate: an interrupted earlier copy should not
                // leave an incomplete offline map on the persistent media path.
                copyDirectory(source, target);
                java.nio.file.Path metadataFile = target.resolve("metadata.properties");
                if (Files.isRegularFile(metadataFile)) {
                    Map<String, Object> metadata = readMetadata(metadataFile);
                    writeMetadata(metadataFile, metadata);
                    updateServerCatalog(metadata, false);
                }
            }
        }
    }

    private void copyDirectory(java.nio.file.Path source, java.nio.file.Path target) throws IOException {
        try (var paths = Files.walk(source)) {
            for (java.nio.file.Path path : paths.toList()) {
                java.nio.file.Path destination = target.resolve(source.relativize(path)).normalize();
                if (!destination.startsWith(target)) {
                    throw new IOException("Invalid legacy offline map path");
                }
                if (Files.isDirectory(path)) {
                    Files.createDirectories(destination);
                } else {
                    Files.createDirectories(destination.getParent());
                    Files.copy(path, destination, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    private void writeMetadata(java.nio.file.Path path, Map<String, Object> metadata) throws IOException {
        Properties properties = new Properties();
        metadata.forEach((key, value) -> properties.setProperty(key, String.valueOf(value)));
        try (var output = Files.newOutputStream(path)) {
            properties.store(output, "GPS offline map metadata");
        }
    }

    private void validateTileUrl(String value) throws IOException {
        if (value.isBlank() || value.length() > 2048
                || !value.contains("{z}") || !value.contains("{x}") || !value.contains("{y}")) {
            throw new IllegalArgumentException("Tile URL must contain {z}, {x}, and {y} placeholders");
        }
        String sample = value.replace("{z}", "1").replace("{x}", "1").replace("{y}", "1");
        URI uri = URI.create(sample);
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null
                || uri.getUserInfo() != null || uri.getFragment() != null) {
            throw new IllegalArgumentException("Only public HTTPS tile URLs are supported");
        }
        String host = uri.getHost().toLowerCase();
        if (host.equals("google.com") || host.endsWith(".google.com")
                || host.equals("googleapis.com") || host.endsWith(".googleapis.com")
                || host.equals("gstatic.com") || host.endsWith(".gstatic.com")) {
            throw new IllegalArgumentException("Google Maps tiles cannot be bulk-downloaded or stored for offline use");
        }
        if (host.equals("tile.openstreetmap.org") || host.endsWith(".tile.openstreetmap.org")) {
            throw new IllegalArgumentException("The public OpenStreetMap tile server prohibits bulk downloading and offline use");
        }
        for (InetAddress address : InetAddress.getAllByName(uri.getHost())) {
            if (isNonPublicAddress(address)) {
                throw new IllegalArgumentException("Private tile service addresses are not allowed");
            }
        }
    }

    private boolean isNonPublicAddress(InetAddress address) {
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                || address.isSiteLocalAddress() || address.isMulticastAddress()) {
            return true;
        }
        if (address instanceof Inet4Address) {
            byte[] bytes = address.getAddress();
            int first = Byte.toUnsignedInt(bytes[0]);
            int second = Byte.toUnsignedInt(bytes[1]);
            int third = Byte.toUnsignedInt(bytes[2]);
            return first == 0 || first == 10 || first == 127 || first >= 224
                    || first == 100 && second >= 64 && second <= 127
                    || first == 169 && second == 254
                    || first == 172 && second >= 16 && second <= 31
                    || first == 192 && (second == 0 || second == 168)
                    || first == 198 && (second == 18 || second == 19 || second == 51)
                    || first == 203 && second == 0 && third == 113;
        }
        if (address instanceof Inet6Address) {
            byte[] bytes = address.getAddress();
            int first = Byte.toUnsignedInt(bytes[0]);
            int second = Byte.toUnsignedInt(bytes[1]);
            return (first & 0xfe) == 0xfc
                    || first == 0xfe && (second & 0xc0) == 0x80
                    || first == 0x20 && second == 0x01
                    && bytes[2] == 0x0d && bytes[3] == (byte) 0xb8;
        }
        return false;
    }

    private List<Tile> calculateTiles(double west, double south, double east, double north, int minZoom, int maxZoom) {
        List<Tile> result = new ArrayList<>();
        for (int zoom = minZoom; zoom <= maxZoom; zoom++) {
            int minX = longitudeToTileX(west, zoom);
            int maxX = longitudeToTileX(east, zoom);
            int minY = latitudeToTileY(north, zoom);
            int maxY = latitudeToTileY(south, zoom);
            for (int x = minX; x <= maxX; x++) {
                for (int y = minY; y <= maxY; y++) {
                    result.add(new Tile(zoom, x, y));
                    if (result.size() > MAX_TILES) {
                        return result;
                    }
                }
            }
        }
        return result;
    }

    private int longitudeToTileX(double longitude, int zoom) {
        int count = 1 << zoom;
        return Math.max(0, Math.min(count - 1, (int) Math.floor((longitude + 180) / 360 * count)));
    }

    private int latitudeToTileY(double latitude, int zoom) {
        int count = 1 << zoom;
        double radians = Math.toRadians(latitude);
        double value = (1 - Math.log(Math.tan(radians) + 1 / Math.cos(radians)) / Math.PI) / 2 * count;
        return Math.max(0, Math.min(count - 1, (int) Math.floor(value)));
    }

    private String tileExtension(String tileUrl) {
        String path = URI.create(tileUrl.replace("{z}", "1").replace("{x}", "1").replace("{y}", "1")).getPath();
        String extension = path.substring(path.lastIndexOf('.') + 1).toLowerCase();
        return switch (extension) {
            case "jpg", "jpeg", "webp" -> extension;
            default -> "png";
        };
    }

    private void deleteDirectory(java.nio.file.Path directory) throws IOException {
        if (Files.exists(directory)) {
            try (var paths = Files.walk(directory)) {
                for (var path : paths.sorted(Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(path);
                }
            }
        }
    }

    private String stringValue(Map<String, Object> map, String key, String defaultValue) {
        Object value = map.get(key);
        return value == null ? defaultValue : String.valueOf(value);
    }

    private int integerValue(Map<String, Object> map, String key, int defaultValue) {
        Object value = map.get(key);
        if (value instanceof Number number) {
            return number.intValue();
        }
        try {
            return value == null ? defaultValue : Integer.parseInt(String.valueOf(value));
        } catch (NumberFormatException error) {
            return defaultValue;
        }
    }

    private double doubleValue(Map<String, Object> map, String key) {
        Object value = map.get(key);
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        return value == null ? Double.NaN : Double.parseDouble(String.valueOf(value));
    }

    private String safeMessage(Throwable error) {
        String message = error.getMessage();
        return message == null ? "Unexpected tile download error"
                : message.substring(0, Math.min(message.length(), 180));
    }

    private record Tile(int zoom, int x, int y) {
    }
}
