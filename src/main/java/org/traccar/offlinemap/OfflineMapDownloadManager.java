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
package org.traccar.offlinemap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.traccar.config.Config;
import org.traccar.config.Keys;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Server-side background download jobs for offline PMTiles map archives.
 *
 * <p>هر درخواست «دریافت مستقیم توسط سرور» به‌جای آنکه درخواست HTTP را تا پایان
 * دانلود باز نگه دارد، یک «کار» (job) مستقل می‌سازد که روی نخ‌های پس‌زمینه‌ی
 * سرور اجرا می‌شود؛ بنابراین بسته شدن صفحه‌ی مرورگر یا ترک صفحه توسط کاربر
 * هیچ تأثیری روی ادامه‌ی دانلود ندارد. وضعیت لحظه‌ای کارها (بایت دریافت‌شده،
 * حجم کل، سرعت، زمان باقیمانده) از طریق نقطه‌ی پایانی فهرست کارها قابل پرس‌وجو
 * است و دکمه‌های مکث، ادامه و لغو در دسترس‌اند.</p>
 *
 * <p>مکث با بستن اتصال فعلی و نگه‌داشتن فایل ناقص انجام می‌شود و «ادامه» با
 * درخواست HTTP Range از همان بایتِ مانده شروع می‌شود؛ اگر میزبان Range را
 * پشتیبانی نکند، دانلود از صفر شروع خواهد شد. اطلاعات هر کار در یک فایل
 * همراه (sidecar) کنار فایل ناقص ذخیره می‌شود تا پس از راه‌اندازی مجدد سرور،
 * کارهای ناتمام به حالت «متوقف» بازگردند و قابل ادامه باشند.</p>
 */
@Singleton
public class OfflineMapDownloadManager {

    private static final Logger LOGGER = LoggerFactory.getLogger(OfflineMapDownloadManager.class);

    public static final String STATUS_QUEUED = "queued";
    public static final String STATUS_CONNECTING = "connecting";
    public static final String STATUS_DOWNLOADING = "downloading";
    public static final String STATUS_PAUSED = "paused";
    public static final String STATUS_COMPLETED = "completed";
    public static final String STATUS_FAILED = "failed";
    public static final String STATUS_CANCELLED = "cancelled";

    /*
     * نام فایل‌های داخلی: فایل ناقص دانلود (.part) و فایل فراداده‌ی همراه
     * (.meta) با پیشوند نقطه شروع می‌شوند تا هم در فهرست نقشه‌ها دیده نشوند و
     * هم با فایل‌های «بارگذاری قطعه‌ای» (.upload-) تداخل نکنند.
     */
    private static final String PART_PREFIX = ".download-";
    private static final String PART_SUFFIX = ".part";
    private static final String META_SUFFIX = ".meta";

    private static final Pattern CONTENT_RANGE = Pattern.compile("bytes (\\d+)-(\\d+)/(\\d+|\\*)");

    /*
     * فاصله‌ی نمونه‌گیری سرعت: به‌جای محاسبه‌ی سرعت روی هر قطعه (که نوسان زیادی
     * دارد)، هر ۵۰۰ میلی‌ثانیه یک نمونه گرفته و با میانگین متحرک نمایی نرم
     * می‌شود تا عدد نمایش‌داده‌شده در رابط کاربری پایدار و خوانا بماند.
     */
    private static final long SPEED_SAMPLE_INTERVAL_MS = 500;

    private final Path root;
    private final Map<String, DownloadJob> jobs = new ConcurrentHashMap<>();
    private final Semaphore slots;
    private final ExecutorService executor = Executors.newCachedThreadPool(runnable -> {
        Thread thread = new Thread(runnable, "offline-map-download");
        thread.setDaemon(true);
        return thread;
    });

    @Inject
    public OfflineMapDownloadManager(Config config) {
        this.root = Paths.get(config.getString(Keys.OFFLINE_MAPS_PATH)).toAbsolutePath().normalize();
        this.slots = new Semaphore(Math.max(1, config.getInteger(Keys.OFFLINE_MAPS_DOWNLOAD_CONCURRENCY)));
        restoreInterruptedJobs();
    }

    public static boolean isTerminal(String status) {
        return STATUS_COMPLETED.equals(status) || STATUS_FAILED.equals(status) || STATUS_CANCELLED.equals(status);
    }

    /*
     * بازگرداندن کارهای ناتمام پس از راه‌اندازی مجدد سرور: فایل‌های فراداده‌ی
     * باقی‌مانده به کارهای «متوقف» تبدیل می‌شوند تا مدیر بتواند آنها را ادامه
     * دهد؛ فایل‌های ناقصِ بدون فراداده (ناشی از قطع ناگهانی حین نوشتن
     * فراداده) حذف می‌شوند.
     */
    private void restoreInterruptedJobs() {
        try {
            Files.createDirectories(root);
            List<Path> entries;
            try (var files = Files.list(root)) {
                entries = files.filter(Files::isRegularFile).toList();
            }
            for (Path meta : entries) {
                String filename = meta.getFileName().toString();
                if (!filename.startsWith(PART_PREFIX) || !filename.endsWith(META_SUFFIX)) {
                    continue;
                }
                try {
                    String name = filename.substring(PART_PREFIX.length(),
                            filename.length() - META_SUFFIX.length());
                    String url = null;
                    long userId = 0;
                    for (String line : Files.readAllLines(meta)) {
                        if (line.startsWith("url=")) {
                            url = line.substring(4);
                        } else if (line.startsWith("user=")) {
                            userId = Long.parseLong(line.substring(5));
                        }
                    }
                    if (url == null || name.isEmpty()) {
                        throw new IllegalStateException("Incomplete download metadata");
                    }
                    DownloadJob job = new DownloadJob(url, name, userId);
                    Path partial = partialFile(name);
                    job.setDownloaded(Files.exists(partial) ? Files.size(partial) : 0);
                    job.setStatus(STATUS_PAUSED);
                    job.setError("Download was interrupted by a server restart");
                    jobs.put(job.getId(), job);
                    LOGGER.info("Restored interrupted offline map download: {} ({} bytes)",
                            name, job.getDownloaded());
                } catch (Exception restoreError) {
                    LOGGER.warn("Failed to restore download job from {}", meta, restoreError);
                }
            }
            for (Path part : entries) {
                String filename = part.getFileName().toString();
                if (filename.startsWith(PART_PREFIX) && filename.endsWith(PART_SUFFIX)) {
                    String name = filename.substring(PART_PREFIX.length(),
                            filename.length() - PART_SUFFIX.length());
                    if (!Files.exists(metaFile(name))) {
                        Files.deleteIfExists(part);
                    }
                }
            }
        } catch (Exception exception) {
            LOGGER.warn("Failed to restore offline map download jobs", exception);
        }
    }

    /*
     * ساخت کار جدید: نام و نشانی از قبل در منبع API اعتبارسنجی شده‌اند؛ اینجا
     * فقط تکراری نبودن کارِ فعالِ هم‌نام بررسی می‌شود تا دو کار هم‌زمان روی یک
     * فایل ننویسند. کار بلافاصله در صف اجرا قرار می‌گیرد و پاسخ به کلاینت
     * برمی‌گردد؛ ادامه‌ی دانلود مستقل از درخواست HTTP است.
     */
    public synchronized DownloadJob create(String url, String name, long userId) {
        for (DownloadJob existing : jobs.values()) {
            if (existing.getName().equals(name) && !isTerminal(existing.getStatus())) {
                throw new IllegalArgumentException(
                        "An active download job already exists for " + name);
            }
        }
        DownloadJob job = new DownloadJob(url, name, userId);
        jobs.put(job.getId(), job);
        writeMeta(job);
        submit(job);
        LOGGER.info("Created offline map download job {} for {}", job.getId(), name);
        return job;
    }

    public List<DownloadJob> getJobs() {
        List<DownloadJob> result = new ArrayList<>(jobs.values());
        result.sort(Comparator.comparingLong((DownloadJob job) -> job.getCreatedAt()).reversed());
        return result;
    }

    public DownloadJob getJob(String id) {
        return jobs.get(id);
    }

    public Map<String, Object> snapshot(DownloadJob job) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", job.getId());
        result.put("name", job.getName());
        result.put("url", job.getUrl());
        result.put("status", job.getStatus());
        result.put("downloaded", job.getDownloaded());
        result.put("total", job.getTotal());
        result.put("progress", job.getTotal() > 0 ? (int) (job.getDownloaded() * 100 / job.getTotal()) : 0);
        boolean downloading = STATUS_DOWNLOADING.equals(job.getStatus());
        result.put("speed", downloading ? job.getSpeed() : 0);
        long eta = 0;
        if (downloading && job.getSpeed() > 0 && job.getTotal() > job.getDownloaded()) {
            eta = (job.getTotal() - job.getDownloaded()) / job.getSpeed();
        }
        result.put("eta", eta);
        result.put("error", job.getError());
        result.put("createdAt", job.getCreatedAt());
        result.put("startedAt", job.getStartedAt());
        result.put("finishedAt", job.getFinishedAt());
        return result;
    }

    /*
     * مکث: پرچم درخواست تنظیم و اتصال فعلی بسته می‌شود تا نخِ دانلود بدون
     * انتظار برای قطعه‌ی بعدی متوقف شود. برای کارهای هنوز شروع‌نشده (در صف)
     * وضعیت بلافاصله «متوقف» می‌شود؛ برای کارِ در جریان، نخِ اجرا در نخستین
     * بررسی وضعیت آن را قطع و تأیید می‌کند.
     */
    public Map<String, Object> pause(String id) {
        DownloadJob job = requireJob(id);
        job.setPauseRequested(true);
        closeActiveInput(job);
        synchronized (job) {
            if (isTerminal(job.getStatus())) {
                throw new IllegalArgumentException("Download job is already finished");
            }
            job.setStatus(STATUS_PAUSED);
            job.setSpeed(0);
        }
        LOGGER.info("Offline map download paused: {} ({} bytes)", job.getName(), job.getDownloaded());
        return snapshot(job);
    }

    /*
     * ادامه: کار متوقف یا ناموفق دوباره در صف قرار می‌گیرد. اگر میزبان
     * درخواست Range را بپذیرد، دانلود از همان بایتِ مانده ادامه پیدا می‌کند؛
     * در غیر این صورت از ابتدا شروع می‌شود.
     */
    public Map<String, Object> resume(String id) {
        DownloadJob job = requireJob(id);
        synchronized (job) {
            if (!STATUS_PAUSED.equals(job.getStatus()) && !STATUS_FAILED.equals(job.getStatus())) {
                throw new IllegalArgumentException("Only paused or failed download jobs can be resumed");
            }
            job.setPauseRequested(false);
            job.setCancelRequested(false);
            job.setError(null);
            job.setStatus(STATUS_QUEUED);
            job.setSpeed(0);
        }
        submit(job);
        LOGGER.info("Offline map download resumed: {}", job.getName());
        return snapshot(job);
    }

    /*
     * لغو کامل: کار متوقف می‌شود، فایل ناقص و فراداده‌ی آن حذف می‌شوند و
     * کار به حالت پایانی «لغوشده» می‌رود.
     */
    public Map<String, Object> cancel(String id) {
        DownloadJob job = requireJob(id);
        job.setCancelRequested(true);
        job.setPauseRequested(false);
        closeActiveInput(job);
        synchronized (job) {
            if (!isTerminal(job.getStatus())) {
                job.setStatus(STATUS_CANCELLED);
                job.setSpeed(0);
                job.setFinishedAt(System.currentTimeMillis());
            }
        }
        deletePartial(job.getName());
        deleteMeta(job.getName());
        LOGGER.info("Offline map download cancelled: {}", job.getName());
        return snapshot(job);
    }

    /*
     * حذف کارِ پایانی‌شده از فهرست؛ اگر کار ناموفق بوده و فایل ناقصی بر جای
     * مانده، همان‌جا پاکسازی کامل انجام می‌شود.
     */
    public void remove(String id) {
        DownloadJob job = requireJob(id);
        synchronized (job) {
            if (!isTerminal(job.getStatus())) {
                throw new IllegalArgumentException("Only finished download jobs can be removed from the list");
            }
        }
        jobs.remove(id);
        deletePartial(job.getName());
        deleteMeta(job.getName());
    }

    private DownloadJob requireJob(String id) {
        DownloadJob job = jobs.get(id);
        if (job == null) {
            throw new IllegalArgumentException("Download job not found");
        }
        return job;
    }

    private void submit(DownloadJob job) {
        executor.execute(() -> {
            /*
             * قفل هر کار تضمین می‌کند در هر لحظه حداکثر یک نخِ فعال برای آن
             * وجود دارد؛ اگر کار هم‌زمان با توقفِ نخِ قبلی «ادامه» داده شود،
             * نخِ تازه پس از آزاد شدن قفل شروع می‌شود و وضعیت را دوباره
             * بررسی می‌کند.
             */
            job.getWorkerLock().lock();
            try {
                runWorker(job);
            } finally {
                job.getWorkerLock().unlock();
            }
        });
    }

    private void runWorker(DownloadJob job) {
        try {
            /*
             * انتظار برای جایگاه اجرای آزاد: تعداد دانلودهای هم‌زمان با
             * کلید offlineMaps.downloadConcurrency محدود می‌شود تا فشار روی
             * پهنای باند و دیسک سرور کنترل بماند.
             */
            slots.acquire();
            try {
                synchronized (job) {
                    if (isTerminal(job.getStatus()) || STATUS_PAUSED.equals(job.getStatus())) {
                        return; // پیش از شروع، کار متوقف یا لغو شده است
                    }
                    job.setStatus(STATUS_CONNECTING);
                    job.setSpeed(0);
                    if (job.getStartedAt() == 0) {
                        job.setStartedAt(System.currentTimeMillis());
                    }
                }
                performDownload(job);
            } finally {
                slots.release();
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            synchronized (job) {
                if (!isTerminal(job.getStatus())) {
                    job.setStatus(STATUS_PAUSED);
                }
            }
        }
    }

    private void performDownload(DownloadJob job) {
        Path partial = partialFile(job.getName());
        Path target = root.resolve(job.getName()).normalize();
        HttpResponse<InputStream> response = null;
        try {
            Files.createDirectories(root);
            long offset = Files.exists(partial) ? Files.size(partial) : 0;
            job.setDownloaded(offset);
            job.setSpeed(0);
            job.setLastSampleTime(System.currentTimeMillis());
            job.setLastSampleBytes(offset);

            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(30))
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .build();
            HttpRequest.Builder requestBuilder = HttpRequest.newBuilder(URI.create(job.getUrl()))
                    .timeout(Duration.ofHours(12))
                    .GET();
            if (offset > 0) {
                requestBuilder.header("Range", "bytes=" + offset + "-");
            }
            response = client.send(requestBuilder.build(), HttpResponse.BodyHandlers.ofInputStream());
            InputStream input = response.body();
            job.setActiveInput(input);

            int code = response.statusCode();
            long contentLength = response.headers().firstValueAsLong("Content-Length").orElse(0);
            if (code == 206) {
                /*
                 * پاسخ بخشی (پشتیبانی از Range): سرآیند Content-Range هم نقطه‌ی
                 * شروع و هم حجم کل را می‌دهد. اگر میزبان از جای دیگری جز درخواست
                 * شروع کرده باشد، برای جلوگیری از خرابی فایل، دانلود متوقف
                 * می‌شود.
                 */
                String contentRange = response.headers().firstValue("Content-Range").orElse("");
                Matcher matcher = CONTENT_RANGE.matcher(contentRange);
                if (matcher.find()) {
                    long start = Long.parseLong(matcher.group(1));
                    if (start != offset) {
                        throw new IllegalStateException(
                                "Server resumed the download from byte " + start + " instead of " + offset);
                    }
                    job.setTotal("*".equals(matcher.group(3))
                            ? 0 : Long.parseLong(matcher.group(3)));
                } else {
                    job.setTotal(contentLength > 0 ? offset + contentLength : 0);
                }
            } else if (code == 200) {
                /*
                 * میزبان درخواست Range را نادیده گرفت و کل فایل را از ابتدا
                 * می‌فرستد؛ فایل ناقص از صفر بازنویسی می‌شود.
                 */
                offset = 0;
                job.setDownloaded(0);
                job.setTotal(contentLength);
            } else {
                throw new IllegalStateException("Map download failed with HTTP " + code);
            }

            synchronized (job) {
                if (job.isCancelRequested()) {
                    finishCancelled(job);
                    return;
                }
                job.setStatus(STATUS_DOWNLOADING);
            }

            Set<StandardOpenOption> options = new HashSet<>();
            options.add(StandardOpenOption.CREATE);
            options.add(StandardOpenOption.WRITE);
            if (offset == 0) {
                options.add(StandardOpenOption.TRUNCATE_EXISTING);
            }
            try (FileChannel channel = FileChannel.open(partial, options)) {
                channel.position(offset);
                byte[] buffer = new byte[64 * 1024];
                while (true) {
                    if (job.isCancelRequested()) {
                        finishCancelled(job);
                        return;
                    }
                    if (job.isPauseRequested()) {
                        finishPaused(job);
                        return;
                    }
                    int read = input.read(buffer);
                    if (read < 0) {
                        break; // پایان جریان؛ دانلود کامل شد
                    }
                    channel.write(ByteBuffer.wrap(buffer, 0, read));
                    job.setDownloaded(job.getDownloaded() + read);
                    updateSpeed(job);
                }
                channel.force(true);
            }

            if (job.getTotal() > 0 && job.getDownloaded() != job.getTotal()) {
                throw new IllegalStateException("Incomplete download: received "
                        + job.getDownloaded() + " of " + job.getTotal() + " bytes");
            }

            try {
                Files.move(partial, target, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException moveError) {
                Files.move(partial, target, StandardCopyOption.REPLACE_EXISTING);
            }
            deleteMeta(job.getName());
            synchronized (job) {
                job.setSpeed(0);
                job.setStatus(STATUS_COMPLETED);
                job.setFinishedAt(System.currentTimeMillis());
            }
            LOGGER.info("Offline map download completed: {} ({} bytes)", job.getName(), job.getDownloaded());
        } catch (Exception exception) {
            /*
             * اگر خطا در پی مکث یا لغوِ هم‌زمان رخ داده باشد (بستن اتصال توسط
             * کاربر)، وضعیت همان مکث/لغو در نظر گرفته می‌شود؛ در غیر این صورت
             * کار «ناموفق» می‌شود اما فایل ناقص و فراداده نگه داشته می‌شوند تا
             * مدیر بتواند با «ادامه» از همان نقطه دوباره تلاش کند.
             */
            if (job.isCancelRequested()) {
                finishCancelled(job);
            } else if (job.isPauseRequested()) {
                finishPaused(job);
            } else {
                synchronized (job) {
                    job.setSpeed(0);
                    job.setStatus(STATUS_FAILED);
                    job.setError(exception.getMessage() != null
                            ? exception.getMessage() : exception.getClass().getSimpleName());
                    job.setFinishedAt(System.currentTimeMillis());
                }
                LOGGER.warn("Offline map download failed: " + job.getName(), exception);
            }
        } finally {
            job.setActiveInput(null);
            if (response != null) {
                try {
                    response.body().close();
                } catch (Exception closeError) {
                    LOGGER.trace("Failed to close download response", closeError);
                }
            }
        }
    }

    /*
     * سرعت لحظه‌ای با میانگین متحرک نمایی (EMA) روی نمونه‌های نیم‌ثانیه‌ای
     * محاسبه می‌شود تا نوسان‌های ناگهانی شبکه در عدد نمایشی اثر محسوس نگذارد.
     */
    private void updateSpeed(DownloadJob job) {
        long now = System.currentTimeMillis();
        long elapsed = now - job.getLastSampleTime();
        if (elapsed >= SPEED_SAMPLE_INTERVAL_MS) {
            double instant = (job.getDownloaded() - job.getLastSampleBytes()) / (elapsed / 1000.0);
            job.setSpeed((long) (job.getSpeed() == 0 ? instant : job.getSpeed() * 0.3 + instant * 0.7));
            job.setLastSampleTime(now);
            job.setLastSampleBytes(job.getDownloaded());
        }
    }

    private void finishPaused(DownloadJob job) {
        synchronized (job) {
            if (!isTerminal(job.getStatus())) {
                job.setStatus(STATUS_PAUSED);
                job.setSpeed(0);
            }
        }
        LOGGER.info("Offline map download paused: {} ({} bytes)", job.getName(), job.getDownloaded());
    }

    private void finishCancelled(DownloadJob job) {
        synchronized (job) {
            job.setStatus(STATUS_CANCELLED);
            job.setSpeed(0);
            job.setFinishedAt(System.currentTimeMillis());
        }
        deletePartial(job.getName());
        deleteMeta(job.getName());
        LOGGER.info("Offline map download cancelled: {}", job.getName());
    }

    private void closeActiveInput(DownloadJob job) {
        InputStream input = job.getActiveInput();
        if (input != null) {
            try {
                input.close();
            } catch (Exception closeError) {
                LOGGER.trace("Failed to close download input", closeError);
            }
        }
    }

    private void writeMeta(DownloadJob job) {
        try {
            Files.createDirectories(root);
            Files.writeString(metaFile(job.getName()),
                    "url=" + job.getUrl() + "\nname=" + job.getName() + "\nuser=" + job.getUserId() + "\n");
        } catch (Exception exception) {
            LOGGER.warn("Failed to persist download job metadata for " + job.getName(), exception);
        }
    }

    private void deleteMeta(String name) {
        try {
            Files.deleteIfExists(metaFile(name));
        } catch (Exception exception) {
            LOGGER.warn("Failed to delete download job metadata for " + name, exception);
        }
    }

    private void deletePartial(String name) {
        try {
            Files.deleteIfExists(partialFile(name));
        } catch (Exception exception) {
            LOGGER.warn("Failed to delete partial download for " + name, exception);
        }
    }

    private Path partialFile(String name) {
        return root.resolve(PART_PREFIX + name + PART_SUFFIX).normalize();
    }

    private Path metaFile(String name) {
        return root.resolve(PART_PREFIX + name + META_SUFFIX).normalize();
    }

    /**
     * Mutable state of a single server-side download job. Fields read by the API
     * layer are volatile because they are written by the worker thread while
     * being read by request threads.
     */
    public static final class DownloadJob {

        private final String id = UUID.randomUUID().toString();
        private final String name;
        private final String url;
        private final long userId;
        private final long createdAt = System.currentTimeMillis();
        private final ReentrantLock workerLock = new ReentrantLock();

        private volatile String status = STATUS_QUEUED;
        private volatile long downloaded;
        private volatile long total;
        private volatile long speed;
        private volatile String error;
        private volatile boolean pauseRequested;
        private volatile boolean cancelRequested;
        private volatile long startedAt;
        private volatile long finishedAt;
        private volatile InputStream activeInput;
        private volatile long lastSampleTime;
        private volatile long lastSampleBytes;

        DownloadJob(String url, String name, long userId) {
            this.url = url;
            this.name = name;
            this.userId = userId;
        }

        public String getId() {
            return id;
        }

        public String getName() {
            return name;
        }

        public String getUrl() {
            return url;
        }

        public long getUserId() {
            return userId;
        }

        public long getCreatedAt() {
            return createdAt;
        }

        public ReentrantLock getWorkerLock() {
            return workerLock;
        }

        public String getStatus() {
            return status;
        }

        void setStatus(String status) {
            this.status = status;
        }

        public long getDownloaded() {
            return downloaded;
        }

        void setDownloaded(long downloaded) {
            this.downloaded = downloaded;
        }

        public long getTotal() {
            return total;
        }

        void setTotal(long total) {
            this.total = total;
        }

        public long getSpeed() {
            return speed;
        }

        void setSpeed(long speed) {
            this.speed = speed;
        }

        public String getError() {
            return error;
        }

        void setError(String error) {
            this.error = error;
        }

        boolean isPauseRequested() {
            return pauseRequested;
        }

        void setPauseRequested(boolean pauseRequested) {
            this.pauseRequested = pauseRequested;
        }

        boolean isCancelRequested() {
            return cancelRequested;
        }

        void setCancelRequested(boolean cancelRequested) {
            this.cancelRequested = cancelRequested;
        }

        public long getStartedAt() {
            return startedAt;
        }

        void setStartedAt(long startedAt) {
            this.startedAt = startedAt;
        }

        public long getFinishedAt() {
            return finishedAt;
        }

        void setFinishedAt(long finishedAt) {
            this.finishedAt = finishedAt;
        }

        InputStream getActiveInput() {
            return activeInput;
        }

        void setActiveInput(InputStream activeInput) {
            this.activeInput = activeInput;
        }

        long getLastSampleTime() {
            return lastSampleTime;
        }

        void setLastSampleTime(long lastSampleTime) {
            this.lastSampleTime = lastSampleTime;
        }

        long getLastSampleBytes() {
            return lastSampleBytes;
        }

        void setLastSampleBytes(long lastSampleBytes) {
            this.lastSampleBytes = lastSampleBytes;
        }
    }

}
