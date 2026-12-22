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
import org.traccar.offlinemap.OfflineMapDownloadManager;
import org.traccar.offlinemap.PMTilesArchive;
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
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.StreamingOutput;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/** Server-side storage and range delivery for offline PMTiles map archives. */
@Path("offline-maps")
@Produces(MediaType.APPLICATION_JSON)
public class OfflineMapResource extends BaseResource {

    private static final Pattern FILE_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,119}");
    private static final List<String> DOWNLOAD_HOSTS = List.of(
            "build.protomaps.com", "maps.protomaps.com", "data.source.coop");

    @Inject
    private Config config;

    @Inject
    private OfflineMapDownloadManager downloadManager;

    /*
     * مسیر ذخیره‌سازی نقشه‌های آفلاین: به‌صورت پیش‌فرض داخل پوشه‌ی داده‌های
     * پایدار سرور (offlineMaps.path؛ پیش‌فرض ./data/offline-maps) و «نه» داخل
     * پوشه‌ی برنامه‌ی وب (web.path) — چون پوشه‌ی وب با هر استقرار بیلد جدید
     * پاک و جایگزین می‌شود و نقشه‌های بارگذاری‌شده را حذف می‌کرد (خطای
     * گزارش‌شده‌ی کاربر). فایل‌های باقی‌مانده در مسیر قدیمی یک‌بار به‌صورت
     * خودکار به مسیر جدید منتقل می‌شوند.
     */
    private java.nio.file.Path root() {
        java.nio.file.Path directory = java.nio.file.Paths.get(
                config.getString(Keys.OFFLINE_MAPS_PATH)).toAbsolutePath().normalize();
        try {
            Files.createDirectories(directory);
            migrateLegacyFiles(directory);
        } catch (Exception exception) {
            // ثبت خطای مهاجرت نباید سرویس ارائه‌ی نقشه را از کار بیندازد
        }
        return directory;
    }

    /*
     * مهاجرت از مسیر قدیمی (web path + "offline-maps"): یک‌بار در نخستین
     * دسترسی، فایل‌های pmtiles/json نیمه‌بازگشته به مسیر جدید منتقل می‌شوند.
     */
    private void migrateLegacyFiles(java.nio.file.Path directory) throws Exception {
        java.nio.file.Path legacy = java.nio.file.Paths.get(
                config.getString(Keys.WEB_OVERRIDE, config.getString(Keys.WEB_PATH)))
                .toAbsolutePath().normalize().resolve("offline-maps");
        if (!Files.isDirectory(legacy) || legacy.equals(directory)) {
            return;
        }
        boolean emptyTarget = true;
        try (var files = Files.list(directory)) {
            emptyTarget = files.findAny().isEmpty();
        }
        if (!emptyTarget) {
            return; // داده‌های تازه‌ای در مسیر جدید هست؛ مهاجرت نادیده گرفته می‌شود
        }
        try (var files = Files.list(legacy)) {
            for (java.nio.file.Path source : files.filter(Files::isRegularFile).toList()) {
                String name = source.getFileName().toString();
                boolean pmtiles = name.toLowerCase(Locale.ROOT).endsWith(".pmtiles");
                boolean style = name.toLowerCase(Locale.ROOT).endsWith(".json");
                if (!pmtiles && !style) {
                    continue;
                }
                if (name.startsWith(".upload-")) {
                    Files.deleteIfExists(source); // قطعه‌ی ناقص بارگذاری
                    continue;
                }
                try {
                    Files.move(source, directory.resolve(name), StandardCopyOption.REPLACE_EXISTING);
                } catch (Exception moveError) {
                    // فایل قابل جابه‌جایی نبود؛ در مسیر قدیمی باقی می‌ماند
                }
            }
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

    /*
     * باز کردن آرشیو PMTiles برای ارائهٔ سمت-سرورِ کاشی‌ها. نام میتواند با
     * پسوند .pmtiles باشد یا بدون آن (شناسهٔ پایه)؛ در هر دو حالت به نام
     * کامل فایل تبدیل میشود. اگر فایل یک آرشیو PMTiles معتبر نباشد خطای
     * 422 برگردانده میشود تا کلاینت به مسیر جایگزین (pmtiles://) بازگردد.
     */
    private PMTilesArchive openArchive(String name) throws Exception {
        String base = safeName(name);
        if (!base.toLowerCase(Locale.ROOT).endsWith(".pmtiles")) {
            base = base + ".pmtiles";
        }
        java.nio.file.Path archive = file(base);
        if (!Files.isRegularFile(archive)) {
            return null;
        }
        return PMTilesArchive.getInstance(archive);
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

    /*
     * بارگذاری قطعه‌ای (chunked) برای فایل‌های بزرگ PMTiles:
     *
     * در استقرارهای پشت پراکسی معکوس (مثل nginx) محدودیت اندازه‌ی بدنه‌ی
     * درخواست (client_max_body_size) باعث می‌شود بارگذاری یکجای فایل‌های
     * بزرگ نقشه با خطای HTTP 413 رد شود. با این نقاط پایانی، مرورگر فایل را
     * به قطعات کوچک می‌شکافد و هر قطعه را جداگانه ارسال می‌کند:
     *
     *   POST api/offline-maps/{name}/chunk?offset=N   → نوشتن یک قطعه در موقعیت N
     *   POST api/offline-maps/{name}/complete?size=M   → نهایی‌سازی و اعتبارسنجی اندازه
     *   DELETE api/offline-maps/{name}/upload           → لغو و حذف فایل ناقص
     *
     * هر قطعه اندازه‌ای بسیار کوچک‌تر از محدودیت‌های معمول پراکسی دارد؛ بنابراین
     * بارگذاری مستقل از تنظیم client_max_body_size کار می‌کند.
     */
    private java.nio.file.Path partialFile(String safe) {
        return root().resolve(".upload-" + safe + ".part").normalize();
    }

    private Response chunkResponse(String safe) throws Exception {
        return Response.ok(Map.of(
                "name", safe,
                "received", Files.exists(partialFile(safe)) ? Files.size(partialFile(safe)) : 0L)).build();
    }

    @POST
    @Path("{filename}/chunk")
    @Consumes(MediaType.APPLICATION_OCTET_STREAM)
    public Response uploadChunk(
            @PathParam("filename") String filename,
            @QueryParam("offset") long offset,
            InputStream input) throws Exception {
        checkAdministrator();
        String safe = safeName(filename);
        if (!safe.toLowerCase(Locale.ROOT).endsWith(".pmtiles")) {
            throw new IllegalArgumentException("Chunked upload is only supported for .pmtiles files");
        }
        if (offset < 0) {
            throw new IllegalArgumentException("Chunk offset must not be negative");
        }
        Files.createDirectories(root());
        java.nio.file.Path partial = partialFile(safe);
        if (offset == 0) {
            Files.deleteIfExists(partial);
        }
        long currentSize = Files.exists(partial) ? Files.size(partial) : 0;
        if (offset != currentSize) {
            throw new IllegalArgumentException(
                    "Chunk offset " + offset + " does not match already received " + currentSize + " bytes");
        }
        try (InputStream source = input;
                var output = java.nio.channels.FileChannel.open(partial,
                        StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.READ)) {
            output.position(offset);
            var buffer = ByteBuffer.allocate(128 * 1024);
            int read;
            while ((read = source.read(buffer.array())) >= 0) {
                if (read > 0) {
                    buffer.limit(read);
                    output.write(buffer);
                    buffer.clear();
                }
            }
        }
        return chunkResponse(safe);
    }

    @POST
    @Path("{filename}/complete")
    public Response completeChunkedUpload(
            @PathParam("filename") String filename,
            @QueryParam("size") long expectedSize) throws Exception {
        checkAdministrator();
        String safe = safeName(filename);
        if (!safe.toLowerCase(Locale.ROOT).endsWith(".pmtiles")) {
            throw new IllegalArgumentException("Chunked upload is only supported for .pmtiles files");
        }
        java.nio.file.Path partial = partialFile(safe);
        if (!Files.isRegularFile(partial) || Files.size(partial) == 0) {
            throw new IllegalArgumentException("No uploaded data found for " + safe);
        }
        if (expectedSize > 0 && Files.size(partial) != expectedSize) {
            throw new IllegalArgumentException("Uploaded size " + Files.size(partial)
                    + " does not match expected " + expectedSize + " bytes");
        }
        java.nio.file.Path target = file(safe);
        try {
            Files.move(partial, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException exception) {
            Files.move(partial, target, StandardCopyOption.REPLACE_EXISTING);
        }
        return Response.ok(Map.of("name", safe, "size", Files.size(target))).build();
    }

    @DELETE
    @Path("{filename}/upload")
    public Response cancelChunkedUpload(@PathParam("filename") String filename) throws Exception {
        checkAdministrator();
        String safe = safeName(filename);
        Files.deleteIfExists(partialFile(safe));
        return Response.noContent().build();
    }

    /*
     * دریافت مستقیم توسط سرور به‌صورت «کار پس‌زمینه» (requirement #10):
     *
     * درخواست HTTP فقط کار جدید می‌سازد و بلافاصله پاسخ می‌دهد؛ خودِ دانلود
     * روی نخ‌های پس‌زمینه‌ی سرور انجام می‌شود و با بسته شدن صفحه‌ی مرورگر یا
     * ترک صفحه توسط کاربر لغو نمی‌شود. پیشرفت، سرعت و زمان باقیمانده‌ی
     * لحظه‌ای از GET download-jobs قابل مشاهده است و دکمه‌های مکث، ادامه و
     * لغو از نقاط پایانی پایین در دسترس‌اند.
     */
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
        return Response.ok(downloadManager.snapshot(
                downloadManager.create(uri.toString(), name, getUserId()))).build();
    }

    /*
     * فهرست کارهای دریافت به همراه وضعیت لحظه‌ای هر کار. کلاینت تا زمانی که
     * کارِ فعال وجود دارد این نقطه را هر ثانیه می‌پرسد؛ پس از بازگشت کاربر
     * به صفحه نیز همین فهرست وضعیت پس‌زمینه را نشان می‌دهد.
     */
    @GET
    @Path("download-jobs")
    public List<Map<String, Object>> downloadJobs() throws Exception {
        checkAdministrator();
        return downloadManager.getJobs().stream()
                .map(downloadManager::snapshot)
                .toList();
    }

    @POST
    @Path("download-jobs/{id}/pause")
    public Map<String, Object> pauseDownloadJob(@PathParam("id") String id) throws Exception {
        checkAdministrator();
        return downloadManager.pause(id);
    }

    @POST
    @Path("download-jobs/{id}/resume")
    public Map<String, Object> resumeDownloadJob(@PathParam("id") String id) throws Exception {
        checkAdministrator();
        return downloadManager.resume(id);
    }

    @POST
    @Path("download-jobs/{id}/cancel")
    public Map<String, Object> cancelDownloadJob(@PathParam("id") String id) throws Exception {
        checkAdministrator();
        return downloadManager.cancel(id);
    }

    /*
     * حذف کارِ پایانی‌شده از فهرست (پاک‌سازی کامل فایل ناقص کارِ ناموفق).
     */
    @DELETE
    @Path("download-jobs/{id}")
    public Response removeDownloadJob(@PathParam("id") String id) throws Exception {
        checkAdministrator();
        downloadManager.remove(id);
        return Response.noContent().build();
    }

    @GET
    @Path("{name}/style")
    @Produces(MediaType.APPLICATION_JSON)
    public Response getStyle(@PathParam("name") String name,
            @HeaderParam("If-None-Match") String ifNoneMatch) throws Exception {
        java.nio.file.Path style = file(name + ".json");
        if (!Files.isRegularFile(style)) {
            return Response.status(Response.Status.NOT_FOUND).build();
        }
        String etag = "\"" + Files.size(style) + "-" + Files.getLastModifiedTime(style).toMillis() + "\"";
        if (etag.equals(ifNoneMatch)) {
            return Response.notModified().header("Etag", etag).build();
        }
        StreamingOutput stream = output -> Files.copy(style, output);
        return Response.ok(stream, MediaType.APPLICATION_JSON)
                .header("Etag", etag)
                .header("Cache-Control", "no-cache")
                .build();
    }

    /*
     * TileJSON برای نقشههای آفلاین (بهینهسازی سرعت بارگذاری):
     *
     * بهجای آنکه مرورگر خودش با درخواستهای Range فایل عظیم pmtiles را
     * جستجو کند (هدر + پوشههای ریشه و برگ + داده کاشی = ۲ تا ۳ درخواست
     * برای هر کاشی و بدون هیچ کش مرورگری)، سرور آرشیو را میخواند و هر
     * کاشی را با یک پاسخ HTTP کامل و قابلکش ارائه میکند. این نقطهٔ
     * پایانی، مشخصات کاشیها (زوم، محدوده) و نشانی نسخهگذاریشدهٔ آنها را
     * میدهد؛ پارامتر ?v= بر اساس اثر انگشت فایل است تا با جایگزینی
     * نقشه، نشانی کاشیها تغییر کند و کشهای قبلی بهطور خودکار بیاعتبار
     * شوند.
     */
    @GET
    @Path("{name}/tilejson")
    @Produces(MediaType.APPLICATION_JSON)
    public Response getTileJson(@PathParam("name") String name,
            @HeaderParam("If-None-Match") String ifNoneMatch) throws Exception {
        PMTilesArchive archive = openArchive(name);
        if (archive == null) {
            return Response.status(Response.Status.NOT_FOUND).build();
        }
        if (!archive.isTileServingSupported()) {
            return Response.status(Response.Status.NOT_IMPLEMENTED).build();
        }
        String etag = "\"" + archive.getFingerprint() + "\"";
        if (etag.equals(ifNoneMatch)) {
            return Response.notModified().header("Etag", etag).build();
        }
        String base = name.toLowerCase(Locale.ROOT).endsWith(".pmtiles") ? name : name + ".pmtiles";
        PMTilesArchive.Header header = archive.getHeader();
        Map<String, Object> tileJson = new LinkedHashMap<>();
        tileJson.put("tilejson", "3.0.0");
        tileJson.put("scheme", "xyz");
        tileJson.put("tiles", List.of("api/offline-maps/" + base
                + "/tiles/{z}/{x}/{y}?v=" + archive.getFingerprint()));
        tileJson.put("minzoom", (int) header.minZoom());
        tileJson.put("maxzoom", (int) header.maxZoom());
        tileJson.put("bounds", List.of(
                header.minLon(), header.minLat(), header.maxLon(), header.maxLat()));
        tileJson.put("attribution", "© OpenStreetMap contributors");
        return Response.ok(tileJson)
                .header("Etag", etag)
                .header("Cache-Control", "no-cache")
                .build();
    }

    /*
     * ارائهٔ تکتک کاشیها از آرشیو PMTiles روی سرور:
     *
     * هر کاشی با یک پاسخ کامل 200 (و نه 206 جزئی) ارائه میشود؛ بنابراین
     * مرورگر و Service Worker میتوانند آن را برای مدت طولانی کش کنند
     * (Cache-Control immutable + ETag برای اعتبارسنجی 304). کاشیهای MVT
     * داخل آرشیوهای پروتومپس با gzip فشرده شدهاند؛ همان بایتهای فشرده
     * با Content-Encoding: gzip تحویل میشوند تا بدون بازکردن فشردهسازیِ
     * سمت سرور، در مرورگر باز شوند. بارگذاری تکراری نقشه برای هر کاربر
     * تقریباً به صفر درخواست شبکهای میرسد.
     */
    @GET
    @Path("{name}/tiles/{z}/{x}/{y}")
    public Response getTile(@PathParam("name") String name,
            @PathParam("z") int z, @PathParam("x") long x, @PathParam("y") long y,
            @HeaderParam("If-None-Match") String ifNoneMatch) throws Exception {
        PMTilesArchive archive = openArchive(name);
        if (archive == null || !archive.isTileServingSupported()) {
            return Response.status(Response.Status.NOT_FOUND)
                    .header("Cache-Control", "no-store").build();
        }
        String etag = "\"" + archive.getFingerprint() + "\"";
        if (etag.equals(ifNoneMatch)) {
            return Response.notModified()
                    .header("Etag", etag)
                    .header("Cache-Control", "public, max-age=31536000, immutable")
                    .build();
        }
        byte[] data = archive.getTile(z, x, y);
        if (data == null) {
            return Response.status(Response.Status.NOT_FOUND)
                    .header("Cache-Control", "no-store").build();
        }
        Response.ResponseBuilder builder = Response.ok(data)
                .type(archive.getTileContentType())
                .header("Etag", etag)
                .header("Cache-Control", "public, max-age=31536000, immutable");
        if (archive.isTileCompressionGzip()) {
            builder.header("Content-Encoding", "gzip");
        }
        return builder.build();
    }

    @GET
    @Path("{filename}")
    @Produces("application/vnd.pmtiles")
    public Response getArchive(@PathParam("filename") String filename, @HeaderParam("Range") String range)
            throws Exception {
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
                .header("Content-Disposition", "inline; filename=\"" + filename + "\"")
                /*
                 * هدرهای کش برای مسیر جایگزین pmtiles://: کتابخانهٔ pmtiles
                 * مقدار ETag پاسخها را چک میکند و مرورگر هم میتواند
                 * بخشهای تکراری را از کش HTTP بخواند؛ بنابراین مرورهای بعدی
                 * سریعتر میشوند.
                 */
                .header("Etag", "\"" + size + "-" + Files.getLastModifiedTime(archive).toMillis() + "\"")
                .header("Cache-Control", "max-age=3600");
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
        /*
         * نمونهٔ کششدهٔ آرشیو باید آزاد شود تا هدر/پوشههای موجودی از فایل
         * حذفشده دوباره استفاده نشوند.
         */
        PMTilesArchive.close(file(safe));
        String base = safe.substring(0, safe.length() - ".pmtiles".length());
        Files.deleteIfExists(file(base + ".json"));
        return Response.noContent().build();
    }
}
