/*
 * Copyright 2026 - Traccar fork customization (backup list, download, manual
 * run and backup options API)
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
import org.traccar.config.Keys;
import org.traccar.storage.StorageException;

import jakarta.inject.Inject;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.StreamingOutput;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
// NOTE: jakarta.ws.rs.Path is imported above, so the java.nio.file.Path type
// must always be referenced with its fully qualified name to stay unambiguous.
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.concurrent.TimeUnit;

/**
 * Admin-only REST API for listing, downloading and manually starting Traccar
 * backups, plus the backup options endpoint that controls whether offline map
 * files are archived. Automatic and manual backups use the same shell script
 * and archive format. The directory defaults to /var/backups/traccar and can
 * be overridden with backup.path in traccar.xml. The executable can be
 * overridden with backup.script (default /usr/local/bin/traccar-backup.sh).
 *
 * The "include offline maps" toggle is stored in a small options file inside
 * the Traccar data folder (data/backup-options.conf) instead of the database:
 * the nightly automatic backup runs traccar-backup.sh directly from cron as
 * root, without going through this API, so the script must be able to read the
 * current setting from disk even when Traccar is not involved. The backup
 * script receives the exact file path as its third argument on manual runs and
 * falls back to DEPLOY/data/backup-options.conf for the cron path.
 */
@Path("backups")
@Produces(MediaType.APPLICATION_JSON)
public class BackupResource extends BaseResource {

    private static final Logger LOGGER = LoggerFactory.getLogger(BackupResource.class);

    private static final String DEFAULT_BACKUP_PATH = "/var/backups/traccar";
    private static final String DEFAULT_BACKUP_SCRIPT = "/usr/local/bin/traccar-backup.sh";
    private static final String OPTIONS_FILE_NAME = "backup-options.conf";
    private static final Pattern SAFE_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]*");
    /* Single HTTP Range ("bytes=start-end", "bytes=start-", "bytes=-suffix").
     * Multi-range requests are never matched and are served as a full 200. */
    private static final Pattern RANGE_PATTERN = Pattern.compile("bytes=\\d*-\\d*");
    private static final long DELETE_TIMEOUT_MILLIS = 30000;

    @Inject
    private Config config;

    /*
     * Requirement #3: the backups page and every operation on it (list,
     * download, delete, manual run, options) belong exclusively to the
     * first-created administrator account (user id 1). Other administrators
     * (user id != 1) receive 403 even though they pass checkAdmin.
     */
    private void checkPrimaryAdmin() throws StorageException {
        permissionsService.checkAdmin(getUserId());
        if (getUserId() != 1) {
            LOGGER.warn("Backups access denied for non-primary administrator user {}", getUserId());
            throw new WebApplicationException(
                    "Backup management is restricted to the primary administrator",
                    Response.Status.FORBIDDEN);
        }
    }

    private File getBackupDirectory() throws IOException {
        String path = config.getString("backup.path");
        if (path == null || path.isBlank()) {
            path = DEFAULT_BACKUP_PATH;
        }
        File directory = new File(path);
        Files.createDirectories(directory.toPath());
        return directory.getCanonicalFile();
    }

    private File getBackupScript() {
        String path = config.getString("backup.script");
        if (path == null || path.isBlank()) {
            path = DEFAULT_BACKUP_SCRIPT;
        }
        return new File(path);
    }

    private File getProgressFile() throws IOException {
        return new File(getBackupDirectory(), "backup-progress.txt");
    }

    /*
     * Validates and returns the backup script, or fails with a clear error.
     * Shared by the manual-run and the delete endpoints.
     */
    private File requireBackupScript() throws IOException {
        File script = getBackupScript().getCanonicalFile();
        if (!script.isFile() || !script.canExecute()) {
            throw new WebApplicationException(
                    "Backup script is missing or not executable: " + script,
                    Response.Status.INTERNAL_SERVER_ERROR);
        }
        return script;
    }

    /*
     * Builds the command prefix for invoking the backup script: through
     * "sudo -n" when the service runs as a non-root user (the sudoers rule
     * allows exactly this script as root without a password), directly
     * otherwise. Used by BOTH the run and the delete endpoints.
     */
    private List<String> scriptInvocation(File script, String... arguments) {
        List<String> command = new ArrayList<>();
        if (!"root".equals(System.getProperty("user.name"))) {
            File sudo = new File("/usr/bin/sudo");
            if (!sudo.isFile()) {
                sudo = new File("/bin/sudo");
            }
            if (!sudo.isFile()) {
                throw new WebApplicationException(
                        "The sudo command is not installed on the server, but the Traccar "
                                + "service runs as the non-root user '" + System.getProperty("user.name")
                                + "'. Install sudo and add the backup sudoers rule (see "
                                + "setup/traccar-backup-sudoers in the server repository).",
                        Response.Status.INTERNAL_SERVER_ERROR);
            }
            command.add(sudo.getAbsolutePath());
            command.add("-n");
        }
        command.add(script.getAbsolutePath());
        command.addAll(Arrays.asList(arguments));
        return command;
    }

    /*
     * Options file lives in the Traccar data folder (same folder that holds the
     * offline maps), which the service user always owns, so the toggle can be
     * saved even when the root-owned backup directory is not writable by the
     * service. Resolved relative to the working directory exactly like the
     * default offlineMaps.path ("./data/offline-maps") is.
     */
    private java.nio.file.Path getOptionsFile() {
        return Paths.get("data", OPTIONS_FILE_NAME).toAbsolutePath().normalize();
    }

    private java.nio.file.Path getOfflineMapsPath() {
        return Paths.get(config.getString(Keys.OFFLINE_MAPS_PATH)).toAbsolutePath().normalize();
    }

    /*
     * Missing file or missing key means OFF: the toggle defaults to excluded
     * offline maps, so a fresh installation never inflates its backups with
     * large map archives unless the administrator turns the switch on.
     */
    private boolean readIncludeOfflineMapsFlag() {
        java.nio.file.Path file = getOptionsFile();
        try {
            if (!Files.isRegularFile(file)) {
                return false;
            }
            for (String rawLine : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                String line = rawLine.strip();
                if (line.isEmpty() || line.startsWith("#")) {
                    continue;
                }
                int separator = line.indexOf('=');
                if (separator <= 0) {
                    continue;
                }
                String key = line.substring(0, separator).strip();
                String value = line.substring(separator + 1).strip();
                if ("INCLUDE_OFFLINE_MAPS".equals(key)) {
                    return "1".equals(value) || "true".equalsIgnoreCase(value);
                }
            }
        } catch (IOException error) {
            LOGGER.warn("Unable to read backup options file {}", file, error);
        }
        return false;
    }

    /*
     * Atomic rewrite (temp file + move) so a concurrently running backup script
     * never reads a half-written options file. Mode 0644 keeps the file readable
     * by root regardless of the umask of the service user.
     */
    private void writeOptionsFile(boolean includeOfflineMaps) throws IOException {
        java.nio.file.Path file = getOptionsFile();
        Files.createDirectories(file.getParent());
        java.nio.file.Path temp = Files.createTempFile(file.getParent(), OPTIONS_FILE_NAME, ".tmp");
        String content = "# Managed by Traccar (settings/backups). Read by traccar-backup.sh for\n"
                + "# BOTH the manual backup (web UI) and the automatic nightly backup.\n"
                + "# INCLUDE_OFFLINE_MAPS=1 -> offline map files are archived.\n"
                + "# INCLUDE_OFFLINE_MAPS=0 (or missing file) -> offline map files are excluded.\n"
                + "INCLUDE_OFFLINE_MAPS=" + (includeOfflineMaps ? "1" : "0") + "\n"
                + "OFFLINE_MAPS_DIR=" + getOfflineMapsPath() + "\n";
        Files.writeString(temp, content, StandardCharsets.UTF_8);
        try {
            Files.setPosixFilePermissions(temp, PosixFilePermissions.fromString("rw-r--r--"));
        } catch (UnsupportedOperationException error) {
            LOGGER.debug("POSIX permissions are not supported for {}", temp);
        }
        try {
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException error) {
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private long getOfflineMapsSize(java.nio.file.Path directory) {
        if (directory == null || !Files.isDirectory(directory)) {
            return 0;
        }
        try (var stream = Files.walk(directory)) {
            return stream.filter(Files::isRegularFile).mapToLong(path -> {
                try {
                    return Files.size(path);
                } catch (IOException error) {
                    return 0;
                }
            }).sum();
        } catch (IOException error) {
            LOGGER.warn("Unable to measure offline maps folder {}", directory, error);
            return 0;
        }
    }

    private Map<String, Object> optionsMap(boolean includeOfflineMaps) {
        java.nio.file.Path mapsPath = getOfflineMapsPath();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("includeOfflineMaps", includeOfflineMaps);
        result.put("offlineMapsPath", Files.isDirectory(mapsPath) ? mapsPath.toString() : null);
        result.put("offlineMapsSize", getOfflineMapsSize(mapsPath));
        return result;
    }

    private boolean isProcessAlive(long pid) {
        return pid > 0 && ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
    }

    /*
     * Bounded copy from a byte offset — used for HTTP Range requests so that a
     * huge archive behind a reverse proxy or CDN can be fetched and resumed in
     * chunks instead of one fragile multi-gigabyte response.
     */
    private void copyByteRange(java.nio.file.Path file, long start, long length,
            OutputStream output) throws IOException {
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
            channel.position(start);
            ByteBuffer buffer = ByteBuffer.allocate(64 * 1024);
            long remaining = length;
            while (remaining > 0) {
                buffer.clear();
                if (buffer.remaining() > remaining) {
                    buffer.limit((int) remaining);
                }
                int read = channel.read(buffer);
                if (read < 0) {
                    break;
                }
                output.write(buffer.array(), 0, read);
                remaining -= read;
            }
        }
    }

    private Long tryParseLong(String value) {
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException error) {
            return null;
        }
    }

    /**
     * Best-effort excerpt of the launcher output. "sudo -n" writes the real
     * failure reason (e.g. "a password is required") here, which is far more
     * helpful for the administrator than the generic message alone.
     */
    private String readLogExcerpt(File log, int maxCharacters) {
        try {
            String value = Files.readString(log.toPath(), StandardCharsets.UTF_8);
            value = value.strip();
            if (value.length() > maxCharacters) {
                value = value.substring(0, maxCharacters) + "…";
            }
            return value;
        } catch (IOException error) {
            return "(unable to read " + log + ")";
        }
    }

    private Map<String, Object> readProgress() throws IOException {
        File file = getProgressFile();
        Map<String, Object> result = new LinkedHashMap<>();
        if (!file.isFile()) {
            result.put("status", "idle");
            result.put("progress", 0);
            result.put("message", "No backup has been started yet");
            result.put("timestamp", null);
            result.put("pid", 0L);
            return result;
        }

        String value = Files.readString(file.toPath()).trim();
        String[] parts = value.split("\\|", 5);
        if (parts.length < 5) {
            result.put("status", "unknown");
            result.put("progress", 0);
            result.put("message", "Backup progress information is invalid");
            result.put("timestamp", null);
            result.put("pid", 0L);
            return result;
        }

        long pid = parseLong(parts[4]);
        int progress = (int) Math.max(0, Math.min(100, parseLong(parts[2])));
        String status = parts[1];
        String message = parts[3];
        if ("running".equals(status) && pid > 0 && !isProcessAlive(pid)) {
            status = "failed";
            message = "Backup process ended unexpectedly; inspect backup.log";
        }

        result.put("status", status);
        result.put("progress", progress);
        result.put("message", message);
        result.put("timestamp", parts[0]);
        result.put("pid", pid);
        return result;
    }

    private long parseLong(String value) {
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException error) {
            return 0;
        }
    }

    @GET
    public List<Map<String, Object>> get() throws StorageException, IOException {
        checkPrimaryAdmin();

        List<Map<String, Object>> result = new ArrayList<>();
        File[] files = getBackupDirectory().listFiles((dir, name) -> name.endsWith(".tar.gz"));
        if (files != null) {
            Arrays.sort(files, Comparator.comparingLong(File::lastModified).reversed());
            for (File file : files) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("name", file.getName());
                item.put("size", file.length());
                item.put("date", new Date(file.lastModified()));
                result.add(item);
            }
        }
        return result;
    }

    @GET
    @Path("progress")
    public Map<String, Object> progress() throws StorageException, IOException {
        checkPrimaryAdmin();
        return readProgress();
    }

    @GET
    @Path("options")
    public Map<String, Object> getOptions() throws StorageException {
        checkPrimaryAdmin();
        return optionsMap(readIncludeOfflineMapsFlag());
    }

    @PUT
    @Path("options")
    @Consumes(MediaType.APPLICATION_JSON)
    public Map<String, Object> updateOptions(Map<String, Object> settings)
            throws StorageException, IOException {
        checkPrimaryAdmin();

        Object value = settings != null ? settings.get("includeOfflineMaps") : null;
        if (!(value instanceof Boolean includeOfflineMaps)) {
            throw new BadRequestException("includeOfflineMaps (boolean) is required");
        }

        writeOptionsFile(includeOfflineMaps);
        LOGGER.info("Backup offline maps inclusion set to {} by user {}", includeOfflineMaps, getUserId());
        return optionsMap(includeOfflineMaps);
    }

    @POST
    @Path("run")
    public Response run() throws StorageException, IOException {
        checkPrimaryAdmin();

        File directory = getBackupDirectory();
        File script = requireBackupScript();

        Map<String, Object> current = readProgress();
        String currentStatus = String.valueOf(current.get("status"));
        long currentPid = parseLong(String.valueOf(current.get("pid")));
        if ("running".equals(currentStatus) && isProcessAlive(currentPid)) {
            return Response.status(Response.Status.ACCEPTED).entity(current).build();
        }

        // Refresh the options file with the persisted toggle and the current
        // offline maps path before launching the script. A failure here is not
        // fatal: the script falls back to its own defaults and traccar.xml.
        try {
            writeOptionsFile(readIncludeOfflineMapsFlag());
        } catch (IOException error) {
            LOGGER.warn("Unable to refresh backup options file before manual backup", error);
        }

        java.nio.file.Path optionsFile = getOptionsFile();
        // Pass configured paths as arguments because sudo may sanitize the
        // environment and drop BACKUP_DIR / BACKUP_PROGRESS_FILE.
        List<String> command = scriptInvocation(script,
                directory.getAbsolutePath(),
                getProgressFile().getAbsolutePath(),
                optionsFile.toString());

        // The API user may not have write access to the root-owned backup
        // directory. Keep launcher diagnostics in the system temp directory;
        // the backup script itself writes its detailed log under BACKUP_DIR.
        File launchLog = File.createTempFile(
                "traccar-manual-backup-", ".log", new File(System.getProperty("java.io.tmpdir")));
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.redirectErrorStream(true);
        builder.redirectOutput(launchLog);
        builder.environment().put("BACKUP_DIR", directory.getAbsolutePath());
        builder.environment().put("BACKUP_PROGRESS_FILE", getProgressFile().getAbsolutePath());
        builder.environment().put("BACKUP_OPTIONS_FILE", optionsFile.toString());
        Process process = builder.start();

        // Detect a missing sudoers permission or another immediate launcher
        // failure instead of leaving the UI showing a stale previous status.
        try {
            if (process.waitFor(1500, TimeUnit.MILLISECONDS) && process.exitValue() != 0) {
                Map<String, Object> active = readProgress();
                long activePid = parseLong(String.valueOf(active.get("pid")));
                if (!"running".equals(active.get("status")) || !isProcessAlive(activePid)) {
                    String reason = readLogExcerpt(launchLog, 2000);
                    String sudoersHint = String.format(
                            "Backup script could not be started (exit code %d). "
                                    + "Launcher output: %s. Check %s. If the Traccar service runs as "
                                    + "a non-root user, add the file from setup/traccar-backup-sudoers "
                                    + "to /etc/sudoers.d (e.g. '%s ALL=(root) NOPASSWD: %s' plus "
                                    + "'Defaults!%s !requiretty').",
                            process.exitValue(),
                            reason.isBlank() ? "(no output)" : reason,
                            launchLog,
                            System.getProperty("user.name"),
                            script.getAbsolutePath(),
                            System.getProperty("user.name"));
                    throw new WebApplicationException(sudoersHint, Response.Status.INTERNAL_SERVER_ERROR);
                }
                return Response.status(Response.Status.ACCEPTED).entity(active).build();
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new WebApplicationException("Interrupted while starting backup",
                    Response.Status.INTERNAL_SERVER_ERROR);
        }

        // The launcher survived the initial window; the script writes its own
        // progress file, so the temporary diagnostic log can be removed.
        launchLog.delete();

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", "starting");
        result.put("progress", 0);
        result.put("message", "Manual backup started");
        result.put("timestamp", new Date());
        result.put("pid", process.pid());
        return Response.status(Response.Status.ACCEPTED).entity(result).build();
    }

    /*
     * All the checks that can fail are done BEFORE the first byte of the
     * entity is committed: once the 200/206 headers are on the wire, an error
     * can only abort the connection, which the browser reports as the useless
     * "ERR_INVALID_RESPONSE" behind a reverse proxy or CDN. Readability of the
     * archive is therefore checked explicitly, and HTTP Range support lets a
     * huge archive be fetched (and resumed) in chunks instead of one fragile
     * multi-gigabyte response.
     */
    @GET
    @Path("{name}")
    @Produces(MediaType.APPLICATION_OCTET_STREAM)
    public Response download(@PathParam("name") String name,
            @HeaderParam("Range") String range) throws StorageException, IOException {
        checkPrimaryAdmin();

        if (name == null || !SAFE_NAME.matcher(name).matches() || !name.endsWith(".tar.gz")) {
            throw new WebApplicationException(Response.status(Response.Status.NOT_FOUND).build());
        }

        File directory = getBackupDirectory();
        File file = new File(directory, name).getCanonicalFile();
        if (!file.getPath().startsWith(directory.getPath() + File.separator) || !file.isFile()) {
            throw new WebApplicationException(Response.status(Response.Status.NOT_FOUND).build());
        }

        java.nio.file.Path filePath = file.toPath();
        if (!Files.isReadable(filePath)) {
            LOGGER.warn("Backup download denied: {} is not readable by the service user", file);
            throw new WebApplicationException(
                    "Backup file is not readable by the Traccar service user. Run "
                            + "'chmod 0755 " + directory + " && chmod 0644 " + file + "' (or update "
                            + "traccar-backup.sh to v4, which sets these permissions automatically).",
                    Response.Status.FORBIDDEN);
        }

        long fileSize = Files.size(filePath);

        long start = 0;
        long end = fileSize - 1;
        boolean partial = false;
        String normalizedRange = range != null ? range.strip() : "";
        if (RANGE_PATTERN.matcher(normalizedRange).matches()
                && !normalizedRange.equals("bytes=")) {
            String[] bounds = normalizedRange.substring("bytes=".length()).split("-", -1);
            String startToken = bounds[0].strip();
            String endToken = bounds[1].strip();
            Long startValue = startToken.isEmpty() ? 0L : tryParseLong(startToken);
            Long endValue = endToken.isEmpty() ? null : tryParseLong(endToken);
            if (startValue != null) {
                if (startToken.isEmpty()) {
                    // suffix form "bytes=-N": the final N bytes of the file
                    long suffix = endValue != null ? endValue : 0;
                    if (suffix > 0) {
                        start = Math.max(0, fileSize - suffix);
                        end = fileSize - 1;
                        partial = true;
                    }
                } else {
                    long lastByte = endValue != null ? Math.min(endValue, fileSize - 1) : fileSize - 1;
                    if (startValue <= lastByte && startValue < fileSize) {
                        start = startValue;
                        end = lastByte;
                        partial = true;
                    } else {
                        throw new WebApplicationException(Response
                                .status(Response.Status.REQUESTED_RANGE_NOT_SATISFIABLE)
                                .header("Content-Range", "bytes */" + fileSize)
                                .build());
                    }
                }
            }
            // Anything malformed (unparsable numbers, "bytes=-") is ignored:
            // the full archive is served with 200, as RFC 9110 allows.
        }

        long contentLength = end - start + 1;

        // A StreamingOutput lambda can only capture final or effectively
        // final local variables, and the Range parsing above mutates "start"
        // and "partial"; snapshot the resolved values here once.
        final java.nio.file.Path archiveFile = filePath;
        final boolean rangePartial = partial;
        final long rangeStart = start;
        final long rangeLength = contentLength;

        Response.ResponseBuilder response = Response
                .ok((StreamingOutput) output -> {
                    if (rangePartial) {
                        copyByteRange(archiveFile, rangeStart, rangeLength, output);
                    } else {
                        Files.copy(archiveFile, output);
                    }
                })
                .header("Content-Disposition", "attachment; filename=\"" + file.getName() + "\"")
                .header("Content-Length", contentLength)
                .header("Accept-Ranges", "bytes")
                /*
                 * Large multi-gigabyte archives used to break when deployed
                 * behind a reverse proxy/CDN that buffers the whole entity
                 * before flushing. These headers disable proxy buffering and
                 * stop the browser from sniffing the binary content.
                 */
                .header("X-Accel-Buffering", "no")
                .header("X-Content-Type-Options", "nosniff");
        if (partial) {
            response = response
                    .status(Response.Status.PARTIAL_CONTENT)
                    .header("Content-Range", "bytes " + start + "-" + end + "/" + fileSize);
        }
        LOGGER.info("Backup download: {} ({} bytes, range {}) for user {}",
                name, contentLength, partial ? normalizedRange : "full", getUserId());
        return response.build();
    }

    /*
     * Deletes one archive through the same sudoers-restricted backup script
     * the run endpoint uses: as root (or via sudo) with the "--delete" mode,
     * so the service user never needs write access to the root-owned backup
     * directory and NO sudo/root password ever travels through the API. The
     * script re-validates the name and refuses to touch anything outside the
     * backup directory.
     */
    @DELETE
    @Path("{name}")
    public Map<String, Object> delete(@PathParam("name") String name)
            throws StorageException, IOException {
        checkPrimaryAdmin();

        if (name == null || !SAFE_NAME.matcher(name).matches() || !name.endsWith(".tar.gz")) {
            throw new BadRequestException("Invalid backup file name");
        }

        Map<String, Object> current = readProgress();
        if ("running".equals(current.get("status"))
                && isProcessAlive(parseLong(String.valueOf(current.get("pid"))))) {
            throw new WebApplicationException(
                    "A backup is currently running; deleting archives is disabled until it finishes",
                    Response.Status.CONFLICT);
        }

        File directory = getBackupDirectory();
        File file = new File(directory, name).getCanonicalFile();
        if (!file.getPath().startsWith(directory.getPath() + File.separator) || !file.isFile()) {
            throw new WebApplicationException(Response.status(Response.Status.NOT_FOUND).build());
        }

        File script = requireBackupScript();
        List<String> command = scriptInvocation(script,
                "--delete", directory.getAbsolutePath(), name);

        ProcessBuilder builder = new ProcessBuilder(command);
        builder.redirectErrorStream(true);
        Process process = builder.start();
        boolean finished;
        try {
            finished = process.waitFor(DELETE_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            throw new WebApplicationException("Interrupted while deleting backup",
                    Response.Status.INTERNAL_SERVER_ERROR);
        }
        if (!finished) {
            process.destroyForcibly();
            throw new WebApplicationException(
                    "Backup deletion timed out after " + DELETE_TIMEOUT_MILLIS / 1000 + " seconds",
                    Response.Status.INTERNAL_SERVER_ERROR);
        }
        // The delete mode prints a few short lines only, so reading the pipe
        // after waitFor cannot deadlock (the output fits the pipe buffer).
        String output;
        try (var stream = process.getInputStream()) {
            output = new String(stream.readAllBytes(), StandardCharsets.UTF_8).strip();
        }
        int exitCode = process.exitValue();
        if (exitCode != 0) {
            // A pre-v4 script treats "--delete" as a backup directory and
            // fails loudly here — surface the script output so the admin
            // knows to deploy the updated script.
            LOGGER.warn("Backup deletion of {} failed with exit {}: {}", name, exitCode, output);
            throw new WebApplicationException(
                    "Backup deletion failed (exit code " + exitCode + ")"
                            + (output.isBlank() ? ". Check the server log." : ": " + output),
                    Response.Status.INTERNAL_SERVER_ERROR);
        }

        LOGGER.info("Backup archive {} deleted by user {}", name, getUserId());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("name", name);
        return result;
    }
}
