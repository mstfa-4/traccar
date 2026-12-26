/*
 * Copyright 2026 - Traccar fork customization (server self-update / redeploy
 * through the web UI, restricted to the primary administrator)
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

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.traccar.api.BaseResource;
import org.traccar.config.Config;
import org.traccar.model.User;
import org.traccar.storage.StorageException;

import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Server self-update ("redeploy") API, identical in effect to running
 * "bash ~/traccar*deploy.sh" from a terminal, but triggered from the web UI.
 *
 * <p>Hard security model (mirrors the operator requirement):
 * <ul>
 *   <li>Only the primary administrator (user id 1, administrator=true) may
 *       call any endpoint here. Other administrators get 403.</li>
 *   <li>The Traccar service itself runs as the non-root user (usually
 *       "traccar"), while the deploy script needs root privileges
 *       (systemctl stop/start, cp into /opt/traccar, install of sudoers
 *       fragments). The root password is entered by the administrator in the
 *       UI, sent once in the request body, and fed to {@code sudo -S} through
 *       stdin. It is never written to disk, never logged and never echoed
 *       back. Because it is entered per run, a stolen browser session alone
 *       cannot redeploy the server.</li>
 *   <li>Wrong passwords are rate limited to slow down brute force attempts.</li>
 *   <li>The script runs inside a transient systemd unit (systemd-run), NOT as
 *       a child of the Traccar JVM: step 7 of the script stops the traccar
 *       service, and systemd would otherwise kill the whole cgroup (including
 *       the deploy itself). The transient unit survives, keeps writing its
 *       log file, and the freshly restarted service reports the final result
 *       from the persisted state file.</li>
 * </ul>
 *
 * <p>Progress: the deploy script prints numbered phase banners
 * ("==&gt; N) ..."). The status endpoint tails the log file, maps the current
 * phase to a percent value and returns a short log tail so the UI can render
 * a live progress bar plus a mini console.
 */
@Path("server/deploy")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class DeployResource extends BaseResource {

    private static final Logger LOGGER = LoggerFactory.getLogger(DeployResource.class);

    /* File name pattern of the deploy script, exactly as on the terminal:
     * "bash ~/traccar*deploy.sh". */
    private static final String SCRIPT_GLOB = "traccar*deploy.sh";

    private static final String DATA_DIR = "data";
    private static final String DEPLOY_DIR = "deploy";
    private static final String STATE_FILE_NAME = "deploy-state.txt";
    private static final String LOG_FILE_NAME = "deploy.log";
    private static final String UNIT_PREFIX = "traccar-deploy-ui-";

    /* The deploy script has 9 numbered phases; percent anchors per phase. */
    private static final int[] PHASE_PROGRESS = {5, 14, 18, 36, 58, 64, 76, 90, 97};

    private static final long STALE_RUNNING_MILLIS = Duration.ofMinutes(90).toMillis();
    private static final long UNIT_REGISTRATION_GRACE_MILLIS = Duration.ofSeconds(120).toMillis();

    private static final Pattern PHASE_PATTERN = Pattern.compile("^==>\\s*(\\d)\\)", Pattern.MULTILINE);
    private static final Pattern SUCCESS_PATTERN = Pattern.compile("به‌روزرسانی کامل شد");
    private static final Pattern FAILURE_PATTERN = Pattern.compile("!!\\s*خطا رخ داد");

    private static final long LAUNCH_WAIT_MILLIS = 8000;
    private static final long SYSTEMCTL_WAIT_MILLIS = 5000;

    /* Brute-force protection for wrong root passwords: per-user timestamps. */
    private static final int MAX_PASSWORD_FAILURES = 5;
    private static final long PASSWORD_FAILURE_WINDOW_MILLIS = Duration.ofMinutes(15).toMillis();
    private static final Map<Long, Deque<Long>> passwordFailures = new ConcurrentHashMap<>();

    @Inject
    private Config config;

    /* ------------------------------------------------------------------ */
    /* Primary administrator gate                                          */
    /* ------------------------------------------------------------------ */

    /**
     * Only the first-created administrator account (id 1) may use the server
     * self-update feature. Every other user — including other administrators
     * — receives 403.
     */
    private void checkPrimaryAdmin() throws StorageException {
        User user = permissionsService.getUser(getUserId());
        if (getUserId() != 1 || user == null || !user.getAdministrator()) {
            LOGGER.warn("Server deploy access denied for user {}", getUserId());
            throw new WebApplicationException(
                    "Server deploy is restricted to the primary administrator",
                    Response.Status.FORBIDDEN);
        }
    }

    /* ------------------------------------------------------------------ */
    /* File locations                                                      */
    /* ------------------------------------------------------------------ */

    private java.nio.file.Path getDeployDirectory() throws IOException {
        java.nio.file.Path directory = Paths.get(DATA_DIR, DEPLOY_DIR).toAbsolutePath().normalize();
        Files.createDirectories(directory);
        return directory;
    }

    private java.nio.file.Path getStateFile() throws IOException {
        return getDeployDirectory().resolve(STATE_FILE_NAME);
    }

    private java.nio.file.Path getLogFile() throws IOException {
        return getDeployDirectory().resolve(LOG_FILE_NAME);
    }

    /**
     * Locates the deploy script the same way the terminal command does
     * ("~/traccar*deploy.sh"): the service user's home first, then /root and
     * every /home/&lt;user&gt;. The most recently modified match wins.
     */
    private File findDeployScript() {
        List<File> candidates = new ArrayList<>();
        candidates.add(new File(System.getProperty("user.home")));
        candidates.add(new File("/root"));
        File[] homes = new File("/home").listFiles();
        if (homes != null) {
            candidates.addAll(Arrays.asList(homes));
        }
        File best = null;
        for (File home : candidates) {
            if (home == null || !home.isDirectory()) {
                continue;
            }
            try (DirectoryStream<java.nio.file.Path> stream = Files.newDirectoryStream(
                    home.toPath(), SCRIPT_GLOB)) {
                for (java.nio.file.Path entry : stream) {
                    File file = entry.toFile();
                    if (file.isFile() && file.canRead()
                            && (best == null || file.lastModified() > best.lastModified())) {
                        best = file;
                    }
                }
            } catch (IOException error) {
                LOGGER.debug("Unable to scan {} for the deploy script", home, error);
            }
        }
        return best;
    }

    /* ------------------------------------------------------------------ */
    /* Tool discovery (sudo, systemd-run, JDK, npm)                        */
    /* ------------------------------------------------------------------ */

    private File findExecutable(String... candidates) {
        for (String candidate : candidates) {
            File file = new File(candidate);
            if (file.isFile() && file.canExecute()) {
                return file;
            }
        }
        return null;
    }

    /**
     * Gradle needs a JDK (javac). The Traccar service ships a JRE only, so the
     * unit environment must point JAVA_HOME at a real JDK if one exists. The
     * caller's JAVA_HOME and the bundled java.home are preferred, then
     * /usr/lib/jvm entries (newest first).
     */
    private File findJdkHome() {
        String envHome = System.getenv("JAVA_HOME");
        if (envHome != null && new File(envHome, "bin/javac").canExecute()) {
            return new File(envHome);
        }
        String ownHome = System.getProperty("java.home");
        if (ownHome != null && new File(ownHome, "bin/javac").canExecute()) {
            return new File(ownHome);
        }
        File[] jvms = new File("/usr/lib/jvm").listFiles();
        if (jvms != null) {
            List<File> sorted = new ArrayList<>(Arrays.asList(jvms));
            sorted.sort(Comparator.comparing(File::getName, Comparator.reverseOrder()));
            for (File jvm : sorted) {
                if (new File(jvm, "bin/javac").canExecute()) {
                    return jvm;
                }
            }
        }
        return null;
    }

    /**
     * npm may live in /usr/bin, /usr/local/bin, ~/.local/bin or an nvm
     * directory that would never be on a systemd unit's PATH. Find it once and
     * expose it (plus its directory) so the transient unit gets a PATH that
     * makes "npm ci" work like an interactive shell.
     */
    private File findNpm(File home) {
        List<String> candidates = new ArrayList<>(List.of(
                "/usr/local/bin/npm", "/usr/bin/npm", "/usr/local/bin/npm",
                home != null ? new File(home, ".local/bin/npm").getPath() : "/dev/null"));
        if (home != null) {
            File nvm = new File(home, ".nvm/versions/node");
            File[] versions = nvm.listFiles();
            if (versions != null) {
                List<File> sorted = new ArrayList<>(Arrays.asList(versions));
                sorted.sort(Comparator.comparing(File::getName, Comparator.reverseOrder()));
                for (File version : sorted) {
                    candidates.add(new File(version, "bin/npm").getPath());
                }
            }
            candidates.add(new File(home, "bin/npm").getPath());
        }
        return findExecutable(candidates.toArray(new String[0]));
    }

    private String buildUnitPath(File npm) {
        StringBuilder parts = new StringBuilder();
        LinkedHashSet<String> entries = new LinkedHashSet<>();
        if (npm != null && npm.getParentFile() != null) {
            entries.add(npm.getParentFile().getAbsolutePath());
        }
        if (System.getenv("PATH") != null) {
            for (String part : System.getenv("PATH").split(":")) {
                if (!part.isBlank()) {
                    entries.add(part);
                }
            }
        }
        for (String part : new String[] {
                "/usr/local/sbin", "/usr/local/bin", "/usr/sbin", "/usr/bin", "/sbin", "/bin"}) {
            entries.add(part);
        }
        for (String entry : entries) {
            if (parts.length() > 0) {
                parts.append(':');
            }
            parts.append(entry);
        }
        return parts.toString();
    }

    /* ------------------------------------------------------------------ */
    /* State persistence                                                   */
    /* ------------------------------------------------------------------ */

    private Map<String, Object> readState() throws IOException {
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("status", "idle");
        state.put("progress", 0);
        state.put("message", "هنوز به‌روزرسانی‌ای از طریق رابط کاربری اجرا نشده است");
        state.put("unit", "");
        state.put("startedAt", null);
        state.put("finishedAt", null);
        state.put("exitCode", null);

        java.nio.file.Path file = getStateFile();
        if (!Files.isRegularFile(file)) {
            return state;
        }
        String line;
        try (var reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            line = reader.readLine();
        }
        if (line == null || line.isBlank()) {
            return state;
        }
        String[] parts = line.split("\\|", 8);
        if (parts.length < 4) {
            return state;
        }
        state.put("status", parts[1]);
        state.put("progress", (int) clampLong(parseLong(parts[2], 0), 0, 100));
        state.put("message", parts[3]);
        state.put("unit", parts.length > 4 ? parts[4] : "");
        state.put("startedAt", parts.length > 5 ? parseNullableLong(parts[5]) : null);
        state.put("finishedAt", parts.length > 6 ? parseNullableLong(parts[6]) : null);
        state.put("exitCode", parts.length > 7 ? parseNullableLong(parts[7]) : null);
        return state;
    }

    private void writeState(String status, int progress, String message,
            String unit, Long startedAt, Long finishedAt, Long exitCode) throws IOException {
        StringBuilder line = new StringBuilder();
        line.append(Instant.ofEpochMilli(System.currentTimeMillis())).append('|');
        line.append(status).append('|');
        line.append(clampLong(progress, 0, 100)).append('|');
        line.append(message == null ? "" : message.replace("|", "/")).append('|');
        line.append(unit == null ? "" : unit).append('|');
        line.append(startedAt == null ? "" : startedAt).append('|');
        line.append(finishedAt == null ? "" : finishedAt).append('|');
        line.append(exitCode == null ? "" : exitCode).append('\n');
        java.nio.file.Path file = getStateFile();
        Files.createDirectories(file.getParent());
        Files.writeString(file, line.toString(), StandardCharsets.UTF_8);
    }

    private long parseLong(String value, long fallback) {
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException error) {
            return fallback;
        }
    }

    private Long parseNullableLong(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException error) {
            return null;
        }
    }

    private long clampLong(long value, long min, long max) {
        return Math.max(min, Math.min(max, value));
    }

    /* ------------------------------------------------------------------ */
    /* Log tailing and phase parsing                                       */
    /* ------------------------------------------------------------------ */

    /**
     * Reads the last {@code maxBytes} of the deploy log without loading the
     * whole (potentially huge) file into memory.
     */
    private String readLogTail(long maxBytes) {
        java.nio.file.Path log = null;
        try {
            log = getLogFile();
        } catch (IOException error) {
            return "";
        }
        if (!Files.isRegularFile(log)) {
            return "";
        }
        try (FileChannel channel = FileChannel.open(log, StandardOpenOption.READ)) {
            long size = channel.size();
            long start = Math.max(0, size - maxBytes);
            channel.position(start);
            ByteBuffer buffer = ByteBuffer.allocate((int) (size - start));
            while (buffer.hasRemaining() && channel.read(buffer) >= 0) {
                // read until filled or EOF
            }
            String content = new String(buffer.array(), 0, buffer.position(), StandardCharsets.UTF_8);
            return start > 0 ? content.substring(content.indexOf('\n') + 1) : content;
        } catch (IOException error) {
            LOGGER.debug("Unable to read deploy log tail", error);
            return "";
        }
    }

    private int lastPhase(String log) {
        int phase = 0;
        Matcher matcher = PHASE_PATTERN.matcher(log);
        while (matcher.find()) {
            phase = Integer.parseInt(matcher.group(1));
        }
        return phase;
    }

    private int phaseToProgress(int phase) {
        if (phase <= 0) {
            return 2;
        }
        return PHASE_PROGRESS[Math.min(phase, PHASE_PROGRESS.length) - 1];
    }

    private String phaseLabel(int phase) {
        return switch (phase) {
            case 1 -> "دریافت آخرین نسخهٔ سرور از مخزن";
            case 2 -> "دریافت آخرین نسخهٔ رابط وب از مخزن";
            case 3 -> "بررسی فایل‌های بکاپ در مخزن";
            case 4 -> "بیلد رابط وب (npm)";
            case 5 -> "بیلد سرور (gradle)";
            case 6 -> "نصب اسکریپت بکاپ و مجوزهای sudo";
            case 7 -> "توقف سرویس و جایگزینی فایل‌ها (سرویس برای چند دقیقه قطع می‌شود)";
            case 8 -> "اجرای مجدد سرویس traccar";
            case 9 -> "بررسی نهایی سرویس";
            default -> "آماده‌سازی به‌روزرسانی";
        };
    }

    private String tailLines(String log, int lines) {
        String[] all = log.strip().split("\n");
        int from = Math.max(0, all.length - lines);
        StringBuilder result = new StringBuilder();
        for (int i = from; i < all.length; i++) {
            result.append(all[i]).append('\n');
        }
        return result.toString();
    }

    /* ------------------------------------------------------------------ */
    /* Unit queries                                                        */
    /* ------------------------------------------------------------------ */

    private Map<String, String> queryUnit(String unit) {
        Map<String, String> result = new LinkedHashMap<>();
        if (unit == null || unit.isBlank()) {
            return result;
        }
        File systemctl = findExecutable("/usr/bin/systemctl", "/bin/systemctl");
        if (systemctl == null) {
            return result;
        }
        Process process = null;
        try {
            process = new ProcessBuilder(
                    systemctl.getAbsolutePath(), "show", unit,
                    "--property=ActiveState", "--property=ExecMainStatus", "--no-pager")
                    .redirectErrorStream(true)
                    .start();
            String output;
            try (InputStream stream = process.getInputStream()) {
                output = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
            }
            if (!process.waitFor(SYSTEMCTL_WAIT_MILLIS, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                return result;
            }
            if (process.exitValue() != 0) {
                return result;
            }
            for (String line : output.split("\n")) {
                int separator = line.indexOf('=');
                if (separator > 0) {
                    result.put(line.substring(0, separator).strip(), line.substring(separator + 1).strip());
                }
            }
        } catch (IOException error) {
            LOGGER.debug("Unable to query systemd unit {}", unit, error);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        } finally {
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
            }
        }
        return result;
    }

    /* ------------------------------------------------------------------ */
    /* Manual-backup guard (deploy refuses to run during a backup)         */
    /* ------------------------------------------------------------------ */

    private boolean isBackupRunning() {
        String backupPath = config.getString("backup.path");
        java.nio.file.Path progressFile = Paths.get(
                backupPath == null || backupPath.isBlank()
                        ? "/var/backups/traccar" : backupPath,
                "backup-progress.txt");
        if (!Files.isRegularFile(progressFile)) {
            return false;
        }
        try {
            String value = Files.readString(progressFile, StandardCharsets.UTF_8).trim();
            String[] parts = value.split("\\|", 5);
            if (parts.length < 5 || !"running".equals(parts[1])) {
                return false;
            }
            long pid = parseLong(parts[4], 0);
            return pid > 0 && ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
        } catch (IOException error) {
            return false;
        }
    }

    /* ------------------------------------------------------------------ */
    /* Endpoints                                                           */
    /* ------------------------------------------------------------------ */

    @GET
    @Path("preflight")
    public Map<String, Object> preflight() throws StorageException, IOException {
        checkPrimaryAdmin();

        Map<String, Object> result = new LinkedHashMap<>();
        File script = findDeployScript();
        File sudo = findExecutable("/usr/bin/sudo", "/bin/sudo");
        File systemdRun = findExecutable("/usr/bin/systemd-run", "/bin/systemd-run");
        File javaHome = findJdkHome();
        File npm = findNpm(new File(System.getProperty("user.home")));

        result.put("scriptFound", script != null);
        result.put("scriptPath", script != null ? script.getAbsolutePath() : null);
        result.put("scriptModified", script != null ? script.lastModified() : null);
        result.put("sudoFound", sudo != null);
        result.put("systemdRunFound", systemdRun != null);
        result.put("canElevate", sudo != null && systemdRun != null);
        result.put("javaHomeFound", javaHome != null);
        result.put("javaHome", javaHome != null ? javaHome.getAbsolutePath() : null);
        result.put("npmFound", npm != null);
        result.put("npmPath", npm != null ? npm.getAbsolutePath() : null);

        Map<String, String> serviceProps = queryUnit("traccar");
        result.put("serviceUser", serviceProps.getOrDefault("User", "traccar"));
        result.put("serviceActive", serviceProps.getOrDefault("ActiveState", null));

        Map<String, Object> state = readState();
        boolean stateRunning = "running".equals(state.get("status"));
        Map<String, String> unitProps = stateRunning
                ? queryUnit(String.valueOf(state.get("unit"))) : Map.of();
        String activeState = unitProps.get("ActiveState");
        boolean unitAlive = stateRunning && ("active".equals(activeState) || "activating".equals(activeState));
        result.put("running", unitAlive);
        result.put("lastStatus", state.get("status"));
        result.put("lastProgress", state.get("progress"));
        result.put("lastMessage", state.get("message"));
        result.put("lastStartedAt", state.get("startedAt"));
        result.put("lastFinishedAt", state.get("finishedAt"));
        result.put("lastExitCode", state.get("exitCode"));
        result.put("backupRunning", isBackupRunning());
        return result;
    }

    @GET
    @Path("status")
    public Map<String, Object> status() throws StorageException, IOException {
        checkPrimaryAdmin();

        Map<String, Object> state = readState();
        String status = String.valueOf(state.get("status"));
        int progress = (int) clampLong(
                ((Number) state.getOrDefault("progress", 0)).longValue(), 0, 100);
        String message = String.valueOf(state.get("message"));
        String unit = String.valueOf(state.get("unit"));
        Long startedAt = (Long) state.get("startedAt");
        Long finishedAt = (Long) state.get("finishedAt");
        Long exitCode = (Long) state.get("exitCode");

        if ("running".equals(status)) {
            String log = readLogTail(256 * 1024);
            Map<String, String> unitProps = queryUnit(unit);
            String activeState = unitProps.get("ActiveState");
            boolean unitMissing = unitProps.isEmpty();
            boolean unitFinished = "inactive".equals(activeState) || "failed".equals(activeState);
            long elapsed = startedAt != null
                    ? System.currentTimeMillis() - startedAt : Long.MAX_VALUE;

            if (unitFinished) {
                long code = parseLong(unitProps.getOrDefault("ExecMainStatus", "1"), 1);
                status = code == 0 ? "success" : "failed";
                exitCode = code;
                progress = code == 0 ? 100 : progress;
                finishedAt = System.currentTimeMillis();
                if (code == 0 && SUCCESS_PATTERN.matcher(log).find()) {
                    message = "به‌روزرسانی کامل شد؛ سرویس traccar اجرا شده است";
                } else if (code != 0) {
                    message = FAILURE_PATTERN.matcher(log).find()
                            ? "به‌روزرسانی با خطا متوقف شد؛ گزارش پایین را بررسی کنید"
                            : "به‌روزرسانی با کد خروج " + code + " پایان یافت";
                }
                writeState(status, (int) progress, message, unit, startedAt, finishedAt, exitCode);
            } else if (unitMissing && elapsed > UNIT_REGISTRATION_GRACE_MILLIS) {
                /* Transient units disappear on server reboot; treat a missing
                 * unit after the grace window as an interrupted deploy. */
                status = "failed";
                progress = Math.max(progress, 0);
                message = "فرآیند به‌روزرسانی ناتمام رها شد (سرور ری‌استارت شده یا واحد systemd از بین رفته است)";
                finishedAt = System.currentTimeMillis();
                exitCode = -1L;
                writeState(status, (int) progress, message, unit, startedAt, finishedAt, exitCode);
            } else if (elapsed > STALE_RUNNING_MILLIS) {
                status = "failed";
                message = "به‌روزرسانی بیش از حد مجاز طول کشید؛ وضعیت سرور را دستی بررسی کنید";
                finishedAt = System.currentTimeMillis();
                exitCode = -1L;
                writeState(status, (int) progress, message, unit, startedAt, finishedAt, exitCode);
            } else {
                int phase = lastPhase(log);
                if (phase > 0) {
                    progress = phaseToProgress(phase);
                    message = phaseLabel(phase);
                } else if (elapsed < UNIT_REGISTRATION_GRACE_MILLIS) {
                    message = "در حال ایجاد واحد systemd برای به‌روزرسانی";
                }
                if (FAILURE_PATTERN.matcher(log).find()) {
                    /* Error trap fired but unit not yet reported finished. */
                    status = "failed";
                    message = "به‌روزرسانی با خطا متوقف شد؛ گزارش پایین را بررسی کنید";
                    finishedAt = System.currentTimeMillis();
                    exitCode = -1L;
                    writeState(status, (int) progress, message, unit, startedAt, finishedAt, exitCode);
                }
            }
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", status);
        result.put("progress", progress);
        result.put("message", message);
        result.put("unit", unit);
        result.put("startedAt", startedAt);
        result.put("finishedAt", finishedAt);
        result.put("exitCode", exitCode);
        result.put("log", tailLines(readLogTail(64 * 1024), 40));
        return result;
    }

    @POST
    @Path("start")
    public Map<String, Object> start(Map<String, Object> entity)
            throws StorageException, IOException, InterruptedException {
        checkPrimaryAdmin();

        Object passwordValue = entity != null ? entity.get("rootPassword") : null;
        if (!(passwordValue instanceof String rootPassword) || rootPassword.isEmpty()) {
            throw new WebApplicationException("rootPassword is required", Response.Status.BAD_REQUEST);
        }

        File script = findDeployScript();
        if (script == null) {
            throw new WebApplicationException(
                    "Deploy script not found (looked for " + SCRIPT_GLOB
                            + " in the service user's home, /root and /home/*)",
                    Response.Status.BAD_REQUEST);
        }

        File sudo = findExecutable("/usr/bin/sudo", "/bin/sudo");
        File systemdRun = findExecutable("/usr/bin/systemd-run", "/bin/systemd-run");
        if (sudo == null || systemdRun == null) {
            throw new WebApplicationException(
                    "sudo and systemd-run must be installed on the server for the UI deploy",
                    Response.Status.INTERNAL_SERVER_ERROR);
        }

        Map<String, Object> state = readState();
        if ("running".equals(state.get("status"))) {
            Map<String, String> unitProps = queryUnit(String.valueOf(state.get("unit")));
            String activeState = unitProps.get("ActiveState");
            if ("active".equals(activeState) || "activating".equals(activeState)
                    || unitProps.isEmpty() && System.currentTimeMillis()
                            - parseLong(String.valueOf(state.get("startedAt")), 0) < 60000) {
                throw new WebApplicationException(
                        "A server update is already running", Response.Status.CONFLICT);
            }
        }
        if (isBackupRunning()) {
            throw new WebApplicationException(
                    "A manual backup is currently running; wait for it to finish before deploying",
                    Response.Status.CONFLICT);
        }

        /* Brute-force throttle on wrong root passwords. */
        Deque<Long> failures = passwordFailures.get(getUserId());
        long now = System.currentTimeMillis();
        if (failures != null) {
            synchronized (failures) {
                while (!failures.isEmpty() && now - failures.peekFirst() > PASSWORD_FAILURE_WINDOW_MILLIS) {
                    failures.removeFirst();
                }
                if (failures.size() >= MAX_PASSWORD_FAILURES) {
                    throw new WebApplicationException(
                            "Too many failed deploy attempts; try again in a few minutes",
                            Response.Status.TOO_MANY_REQUESTS);
                }
            }
        }

        java.nio.file.Path deployDir = getDeployDirectory();
        java.nio.file.Path logFile = getLogFile();
        try {
            Files.deleteIfExists(logFile);
        } catch (IOException error) {
            LOGGER.warn("Unable to remove previous deploy log", error);
        }

        String unit = UNIT_PREFIX + Long.toString(System.currentTimeMillis(), 36);
        String scriptPath = script.getAbsolutePath();
        String scriptHome = script.getParentFile().getAbsolutePath();
        String logPath = logFile.toAbsolutePath().toString();

        File npm = findNpm(script.getParentFile());
        File javaHome = findJdkHome();
        String unitPath = buildUnitPath(npm);

        /*
         * The transient unit inherits almost no environment; inject HOME (the
         * script relies on "$HOME/traccar" and "$HOME/traccar-web") plus a
         * usable PATH and JAVA_HOME so npm and gradle behave like an
         * interactive root shell. The whole launcher runs through a single
         * sudo -S call: the password is consumed from stdin and never lands
         * in a command line, log file or environment variable.
         */
        StringBuilder inner = new StringBuilder();
        inner.append("exec ").append(systemdRun.getAbsolutePath())
                .append(" --unit=").append(quote(unit))
                .append(" --property=WorkingDirectory=").append(quote(scriptHome))
                .append(" --property=Environment=HOME=").append(quote(scriptHome))
                .append(" --property=Environment=PATH=").append(quote(unitPath));
        if (javaHome != null) {
            inner.append(" --property=Environment=JAVA_HOME=")
                    .append(quote(javaHome.getAbsolutePath()));
        }
        inner.append(" /bin/bash -c ")
                .append('\'')
                .append("exec bash ").append(quote(scriptPath))
                .append(" > ").append(quote(logPath)).append(" 2>&1")
                .append('\'');

        String launcher = "systemctl reset-failed '"
                + UNIT_PREFIX + "*' >/dev/null 2>&1 || true; " + inner;

        List<String> command = List.of(
                sudo.getAbsolutePath(), "-S", "-k", "-p", "", "--",
                "/bin/bash", "-c", launcher);

        LOGGER.info("Server deploy started by user {} (script {}, unit {})",
                getUserId(), scriptPath, unit);

        Process process = new ProcessBuilder(command).start();

        /* Feed the root password through stdin; ignore a broken pipe (sudo
         * with NOPASSWD rules never reads it). */
        try (OutputStream stdin = process.getOutputStream()) {
            stdin.write((rootPassword + "\n").getBytes(StandardCharsets.US_ASCII));
            stdin.flush();
        } catch (IOException error) {
            LOGGER.debug("sudo did not consume the password (NOPASSWD rule present)", error);
        }

        boolean finished;
        try {
            finished = process.waitFor(LAUNCH_WAIT_MILLIS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException error) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new WebApplicationException(
                    "Interrupted while starting the deploy",
                    Response.Status.INTERNAL_SERVER_ERROR);
        }
        if (!finished) {
            process.destroyForcibly();
            throw new WebApplicationException(
                    "Starting the deploy timed out", Response.Status.INTERNAL_SERVER_ERROR);
        }

        String launcherOutput;
        try (InputStream stream = process.getInputStream()) {
            launcherOutput = new String(stream.readAllBytes(), StandardCharsets.UTF_8).strip();
        }
        int exitCode = process.exitValue();

        if (exitCode != 0) {
            String output = (launcherOutput + "\n" + readStderrQuietly(process)).toLowerCase();
            boolean wrongPassword = output.contains("incorrect password")
                    || output.contains("authentication failure")
                    || output.contains("invalid password")
                    || output.contains("authentication failed");
            boolean notInSudoers = output.contains("not in the sudoers")
                    || output.contains("not allowed to execute");
            Thread.sleep(1000); // slow down credential guessing

            if (wrongPassword) {
                recordPasswordFailure(getUserId());
                LOGGER.warn("Server deploy rejected: wrong root password (user {})", getUserId());
                throw new WebApplicationException(
                        "رمز ریشه نادرست است؛ به‌روزرسانی اجرا نشد",
                        Response.Status.BAD_REQUEST);
            }
            if (notInSudoers) {
                throw new WebApplicationException(
                        "کاربر سرویس traccar مجاز به استفاده از sudo نیست؛ اجرای به‌روزرسانی ممکن نیست",
                        Response.Status.FORBIDDEN);
            }
            throw new WebApplicationException(
                    "Deploy could not be started (exit code " + exitCode + "): "
                            + excerpt(output, 400),
                    Response.Status.INTERNAL_SERVER_ERROR);
        }

        /* Give systemd a moment to register the transient unit so the UI does
         * not flash an unknown state right after the 202. */
        boolean unitRegistered = false;
        for (int attempt = 0; attempt < 5 && !unitRegistered; attempt++) {
            Thread.sleep(300);
            Map<String, String> unitProps = queryUnit(unit);
            unitRegistered = !unitProps.isEmpty();
        }

        writeState("running", 1, "به‌روزرسانی سرور آغاز شد", unit,
                System.currentTimeMillis(), null, null);
        passwordFailures.remove(getUserId()); // رمز درست وارد شده بود
        LOGGER.info("Server deploy unit {} registered (user {})", unit, getUserId());

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", "running");
        result.put("progress", 1);
        result.put("message", "به‌روزرسانی سرور آغاز شد");
        result.put("unit", unit);
        result.put("startedAt", System.currentTimeMillis());
        result.put("finishedAt", null);
        result.put("exitCode", null);
        result.put("log", "");
        return result;
    }

    private String quote(String value) {
        return '"' + value + '"';
    }

    private String readStderrQuietly(Process process) {
        try (InputStream stream = process.getErrorStream()) {
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8).strip();
        } catch (IOException error) {
            return "";
        }
    }

    private String excerpt(String value, int maxCharacters) {
        String stripped = value.strip();
        return stripped.length() > maxCharacters
                ? stripped.substring(0, maxCharacters) + "…" : stripped;
    }

    private void recordPasswordFailure(long userId) {
        Deque<Long> failures = passwordFailures.computeIfAbsent(userId, key -> new LinkedList<>());
        synchronized (failures) {
            failures.addLast(System.currentTimeMillis());
        }
    }
}
