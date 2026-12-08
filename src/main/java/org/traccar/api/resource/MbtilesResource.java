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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.regex.Pattern;

@jakarta.ws.rs.Path("maps/mbtiles")
@Produces(MediaType.APPLICATION_JSON)
public class MbtilesResource extends BaseResource {

    private static final long MAX_FILE_SIZE = 2L * 1024 * 1024 * 1024;
    private static final int BUFFER_SIZE = 1024 * 1024;
    private static final Pattern ID_PATTERN = Pattern.compile("[a-zA-Z0-9_-]{1,60}");
    private static final byte[] SQLITE_HEADER = "SQLite format 3\0".getBytes(StandardCharsets.US_ASCII);
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    @Inject
    private Config config;

    private java.nio.file.Path getMbtilesRoot() {
        return Paths.get(config.getString(Keys.MEDIA_PATH)).resolve("maps").resolve("mbtiles").normalize();
    }

    private void requirePrimaryAdministrator() {
        if (getUserId() != 1) {
            throw new jakarta.ws.rs.ForbiddenException("فقط کاربر مدیر اصلی (شناسه ۱) مجاز به مدیریت فایل‌های MBTiles است.");
        }
    }

    @GET
    public List<Map<String, Object>> list() throws Exception {
        requirePrimaryAdministrator();
        java.nio.file.Path root = getMbtilesRoot();
        if (!Files.isDirectory(root)) {
            return List.of();
        }
        List<Map<String, Object>> result = new ArrayList<>();
        try (var files = Files.list(root)) {
            for (java.nio.file.Path file : files.filter(path -> path.getFileName().toString().endsWith(".properties")).toList()) {
                result.add(readMetadata(file));
            }
        }
        result.sort(Comparator.comparing(item -> String.valueOf(item.get("name")), String.CASE_INSENSITIVE_ORDER));
        return result;
    }

    @POST
    @Consumes(MediaType.APPLICATION_OCTET_STREAM)
    public Response upload(
            InputStream input,
            @QueryParam("name") String requestedName) throws Exception {
        requirePrimaryAdministrator();
        if (input == null || requestedName == null || requestedName.isBlank()) {
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity(Map.of("error", "نام نقشه و فایل MBTiles الزامی است.")).build();
        }

        String name = requestedName.trim();
        if (name.length() > 100) {
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity(Map.of("error", "نام نقشه حداکثر باید ۱۰۰ نویسه باشد.")).build();
        }

        String id = "mbt-" + UUID.randomUUID().toString().replace("-", "");
        java.nio.file.Path root = getMbtilesRoot();
        Files.createDirectories(root);
        java.nio.file.Path temporary = root.resolve(id + ".upload").normalize();
        java.nio.file.Path target = root.resolve(id + ".mbtiles").normalize();
        if (!temporary.startsWith(root) || !target.startsWith(root)) {
            return Response.status(Response.Status.BAD_REQUEST).build();
        }

        try {
            copyLimited(input, temporary);
            validateSqliteHeader(temporary);
            Map<String, Object> metadata = inspectMbtiles(temporary);
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException ignored) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            }

            Map<String, Object> saved = new HashMap<>(metadata);
            saved.put("id", id);
            saved.put("name", name);
            saved.put("storageType", "mbtiles");
            saved.put("url", "api/maps/mbtiles/" + id + "/{z}/{x}/{y}");
            saved.put("attribution", metadata.getOrDefault("attribution", "© OpenStreetMap contributors"));
            java.nio.file.Path metadataFile = root.resolve(id + ".properties");
            try {
                writeMetadata(metadataFile, saved);
                updateServerCatalog(saved, false);
            } catch (Exception error) {
                Files.deleteIfExists(target);
                Files.deleteIfExists(metadataFile);
                throw error;
            }
            return Response.status(Response.Status.CREATED).entity(saved).build();
        } catch (FileTooLargeException error) {
            Files.deleteIfExists(temporary);
            return Response.status(Response.Status.REQUEST_ENTITY_TOO_LARGE)
                    .entity(Map.of("error", "حداکثر حجم فایل MBTiles برابر ۲ گیگابایت است.")).build();
        } catch (IllegalArgumentException | SQLException | IOException error) {
            Files.deleteIfExists(temporary);
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity(Map.of("error", safeMessage(error))).build();
        } catch (Exception error) {
            Files.deleteIfExists(temporary);
            throw error;
        }
    }

    @GET
    @jakarta.ws.rs.Path("{id}/{z}/{x}/{y}")
    @Produces(MediaType.WILDCARD)
    public Response tile(
            @PathParam("id") String id,
            @PathParam("z") int zoom,
            @PathParam("x") int x,
            @PathParam("y") int y) throws Exception {
        if (!ID_PATTERN.matcher(id).matches() || zoom < 0 || zoom > 24) {
            return Response.status(Response.Status.NOT_FOUND).build();
        }
        long tileCount = 1L << zoom;
        if (x < 0 || y < 0 || x >= tileCount || y >= tileCount) {
            return Response.status(Response.Status.NOT_FOUND).build();
        }

        java.nio.file.Path file = getMbtilesRoot().resolve(id + ".mbtiles").normalize();
        if (!file.startsWith(getMbtilesRoot()) || !Files.isRegularFile(file)) {
            return Response.status(Response.Status.NOT_FOUND).build();
        }

        int tmsRow = (int) (tileCount - 1 - y);
        try (Connection connection = openReadOnly(file);
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT tile_data FROM tiles WHERE zoom_level = ? AND tile_column = ? AND tile_row = ? LIMIT 1")) {
            statement.setInt(1, zoom);
            statement.setInt(2, x);
            statement.setInt(3, tmsRow);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) {
                    return Response.status(Response.Status.NOT_FOUND)
                            .header("Cache-Control", "public, max-age=3600").build();
                }
                byte[] data = result.getBytes(1);
                if (data == null || data.length == 0) {
                    return Response.status(Response.Status.NOT_FOUND).build();
                }
                String format = readFormat(file);
                String contentType = switch (format) {
                    case "png" -> "image/png";
                    case "jpg", "jpeg" -> "image/jpeg";
                    case "webp" -> "image/webp";
                    default -> "application/vnd.mapbox-vector-tile";
                };
                Response.ResponseBuilder response = Response.ok(data, contentType)
                        .header("Cache-Control", "public, max-age=86400, immutable");
                if ("pbf".equals(format) && isGzip(data)) {
                    response.header("Content-Encoding", "gzip");
                }
                return response.build();
            }
        }
    }

    @DELETE
    @jakarta.ws.rs.Path("{id}")
    public Response remove(@PathParam("id") String id) throws Exception {
        requirePrimaryAdministrator();
        if (!ID_PATTERN.matcher(id).matches()) {
            return Response.status(Response.Status.BAD_REQUEST).build();
        }
        java.nio.file.Path root = getMbtilesRoot();
        java.nio.file.Path file = root.resolve(id + ".mbtiles").normalize();
        java.nio.file.Path metadata = root.resolve(id + ".properties").normalize();
        if (!file.startsWith(root) || !Files.isRegularFile(file)) {
            return Response.status(Response.Status.NOT_FOUND).build();
        }
        Files.deleteIfExists(file);
        Files.deleteIfExists(metadata);
        updateServerCatalog(Map.of("id", id), true);
        return Response.noContent().build();
    }

    private void copyLimited(InputStream input, java.nio.file.Path target) throws IOException, FileTooLargeException {
        long total = 0;
        byte[] buffer = new byte[BUFFER_SIZE];
        try (var output = Files.newOutputStream(target)) {
            int count;
            while ((count = input.read(buffer)) != -1) {
                total += count;
                if (total > MAX_FILE_SIZE) {
                    throw new FileTooLargeException();
                }
                output.write(buffer, 0, count);
            }
        }
    }

    private void validateSqliteHeader(java.nio.file.Path file) throws IOException {
        if (Files.size(file) < SQLITE_HEADER.length || Files.size(file) > MAX_FILE_SIZE) {
            throw new IllegalArgumentException("اندازه فایل MBTiles معتبر نیست.");
        }
        try (InputStream input = Files.newInputStream(file)) {
            byte[] header = input.readNBytes(SQLITE_HEADER.length);
            if (!java.util.Arrays.equals(header, SQLITE_HEADER)) {
                throw new IllegalArgumentException("فایل انتخاب‌شده یک پایگاه داده SQLite معتبر نیست.");
            }
        }
    }

    private Map<String, Object> inspectMbtiles(java.nio.file.Path file) throws SQLException, IOException {
        Map<String, String> values = new HashMap<>();
        long tileCount;
        int minZoom;
        int maxZoom;
        try (Connection connection = openReadOnly(file); Statement statement = connection.createStatement()) {
            try (ResultSet table = statement.executeQuery(
                    "SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name IN ('metadata', 'tiles')")) {
                if (!table.next() || table.getInt(1) != 2) {
                    throw new IllegalArgumentException("ساختار فایل MBTiles معتبر نیست؛ جدول‌های metadata و tiles لازم هستند.");
                }
            }
            try (ResultSet result = statement.executeQuery("SELECT name, value FROM metadata")) {
                while (result.next()) {
                    values.put(result.getString(1), result.getString(2));
                }
            }
            try (ResultSet result = statement.executeQuery(
                    "SELECT MIN(zoom_level), MAX(zoom_level), COUNT(*) FROM tiles")) {
                if (!result.next() || result.getLong(3) == 0) {
                    throw new IllegalArgumentException("فایل MBTiles هیچ کاشی نقشه‌ای ندارد.");
                }
                minZoom = result.getInt(1);
                maxZoom = result.getInt(2);
                tileCount = result.getLong(3);
            }
        }

        String format = values.getOrDefault("format", "").toLowerCase();
        if (!List.of("pbf", "png", "jpg", "jpeg", "webp").contains(format)) {
            throw new IllegalArgumentException("فرمت MBTiles باید یکی از PBF، PNG، JPG یا WEBP باشد.");
        }

        List<String> vectorLayers = parseVectorLayers(values.get("json"));
        if ("pbf".equals(format) && vectorLayers.isEmpty()) {
            throw new IllegalArgumentException("اطلاعات vector_layers در فایل MBTiles وجود ندارد؛ فایل برداری باید metadata استاندارد داشته باشد.");
        }

        Map<String, Object> metadata = new HashMap<>();
        metadata.put("format", format);
        metadata.put("minZoom", parseInteger(values.get("minzoom"), minZoom));
        metadata.put("maxZoom", parseInteger(values.get("maxzoom"), maxZoom));
        metadata.put("tileCount", tileCount);
        metadata.put("tileSize", 256);
        metadata.put("attribution", values.getOrDefault("attribution", "© OpenStreetMap contributors"));
        metadata.put("description", values.getOrDefault("description", ""));
        metadata.put("vectorLayers", vectorLayers);
        String bounds = values.get("bounds");
        if (bounds != null) {
            String[] parts = bounds.split(",");
            if (parts.length == 4) {
                try {
                    metadata.put("bounds", List.of(
                            Double.parseDouble(parts[0]), Double.parseDouble(parts[1]),
                            Double.parseDouble(parts[2]), Double.parseDouble(parts[3])));
                } catch (NumberFormatException ignored) {
                    // Invalid optional bounds do not invalidate otherwise usable tiles.
                }
            }
        }
        return metadata;
    }

    private List<String> parseVectorLayers(String json) throws IOException {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        JsonNode root = OBJECT_MAPPER.readTree(json);
        JsonNode layers = root.path("vector_layers");
        List<String> result = new ArrayList<>();
        if (layers.isArray()) {
            for (JsonNode layer : layers) {
                String id = layer.path("id").asText("");
                if (!id.isBlank() && !result.contains(id)) {
                    result.add(id);
                }
            }
        }
        return result;
    }

    private int parseInteger(String value, int fallback) {
        try {
            return value == null ? fallback : Integer.parseInt(value);
        } catch (NumberFormatException error) {
            return fallback;
        }
    }

    private Connection openReadOnly(java.nio.file.Path file) throws SQLException {
        return DriverManager.getConnection("jdbc:sqlite:file:" + file.toAbsolutePath() + "?mode=ro&immutable=1");
    }

    private String readFormat(java.nio.file.Path file) throws IOException {
        // The metadata sidecar is written and validated during upload. Reading it
        // avoids opening a second SQLite connection for every requested tile.
        java.nio.file.Path metadataFile = file.resolveSibling(
                file.getFileName().toString().replaceFirst("\\.mbtiles$", ".properties"));
        if (Files.isRegularFile(metadataFile)) {
            Properties properties = new Properties();
            try (InputStream input = Files.newInputStream(metadataFile)) {
                properties.load(input);
            }
            String format = properties.getProperty("format", "pbf").toLowerCase();
            if (List.of("pbf", "png", "jpg", "jpeg", "webp").contains(format)) {
                return format;
            }
        }
        return "pbf";
    }

    private boolean isGzip(byte[] data) {
        return data.length >= 2 && data[0] == (byte) 0x1f && data[1] == (byte) 0x8b;
    }

    private void updateServerCatalog(Map<String, Object> entry, boolean remove) throws StorageException {
        Server server = storage.getObject(Server.class, new Request(new Columns.All()));
        if (server == null) {
            return;
        }
        Map<String, Object> attributes = server.getAttributes() == null
                ? new HashMap<>() : new HashMap<>(server.getAttributes());
        List<Map<String, Object>> maps = new ArrayList<>();
        Object stored = attributes.get("mbtilesMaps");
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
            maps.add(new HashMap<>(entry));
        }
        attributes.put("mbtilesMaps", maps);
        server.setAttributes(new AttributeMap(attributes));
        storage.updateObject(server, new Request(new Columns.Include("attributes"),
                new Condition.Equals("id", server.getId())));
    }

    private Map<String, Object> readMetadata(java.nio.file.Path file) throws IOException {
        Properties properties = new Properties();
        try (var input = Files.newInputStream(file)) {
            properties.load(input);
        }
        Map<String, Object> result = new HashMap<>();
        for (String key : List.of("id", "name", "url", "format", "attribution", "description")) {
            result.put(key, properties.getProperty(key, ""));
        }
        for (String key : List.of("minZoom", "maxZoom", "tileSize")) {
            result.put(key, parseInteger(properties.getProperty(key), 0));
        }
        try {
            result.put("tileCount", Long.parseLong(properties.getProperty("tileCount", "0")));
        } catch (NumberFormatException error) {
            result.put("tileCount", 0L);
        }
        String layers = properties.getProperty("vectorLayers", "");
        result.put("vectorLayers", layers.isBlank() ? List.of() : List.of(layers.split(",")));
        String bounds = properties.getProperty("bounds", "");
        if (!bounds.isBlank()) {
            String[] parts = bounds.split(",");
            if (parts.length == 4) {
                try {
                    result.put("bounds", List.of(
                            Double.parseDouble(parts[0]), Double.parseDouble(parts[1]),
                            Double.parseDouble(parts[2]), Double.parseDouble(parts[3])));
                } catch (NumberFormatException ignored) {
                    // Ignore invalid optional bounds.
                }
            }
        }
        result.put("storageType", "mbtiles");
        return result;
    }

    private void writeMetadata(java.nio.file.Path file, Map<String, Object> metadata) throws IOException {
        Properties properties = new Properties();
        metadata.forEach((key, value) -> {
            if ("vectorLayers".equals(key) && value instanceof List<?> layers) {
                properties.setProperty(key, String.join(",", layers.stream().map(String::valueOf).toList()));
            } else if ("bounds".equals(key) && value instanceof List<?> bounds) {
                properties.setProperty(key, String.join(",", bounds.stream().map(String::valueOf).toList()));
            } else if (value != null) {
                properties.setProperty(key, String.valueOf(value));
            }
        });
        try (var output = Files.newOutputStream(file)) {
            properties.store(output, "GPS MBTiles metadata");
        }
    }

    private String safeMessage(Throwable error) {
        String message = error.getMessage();
        return message == null ? "فایل MBTiles معتبر نیست." : message.substring(0, Math.min(message.length(), 180));
    }

    private static final class FileTooLargeException extends Exception {
    }
}
