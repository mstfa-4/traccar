/*
 * Copyright 2026 - Traccar fork customization (backup list, download and manual run API)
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
import org.traccar.storage.StorageException;

import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.StreamingOutput;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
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
 * backups. Automatic and manual backups use the same shell script and archive
 * format. The directory defaults to /var/backups/traccar and can be overridden
 * with backup.path in traccar.xml. The executable can be overridden with
 * backup.script (default /usr/local/bin/traccar-backup.sh).
 */
@Path("backups")
@Produces(MediaType.APPLICATION_JSON)
public class BackupResource extends BaseResource {

    private static final String DEFAULT_BACKUP_PATH = "/var/backups/traccar";
    private static final String DEFAULT_BACKUP_SCRIPT = "/usr/local/bin/traccar-backup.sh";
    private static final Pattern SAFE_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]*");

    @Inject
    private Config config;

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

    private boolean isProcessAlive(long pid) {
        return pid > 0 && ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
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
        permissionsService.checkAdmin(getUserId());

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
        permissionsService.checkAdmin(getUserId());
        return readProgress();
    }

    @POST
    @Path("run")
    public Response run() throws StorageException, IOException {
        permissionsService.checkAdmin(getUserId());

        File directory = getBackupDirectory();
        File script = getBackupScript().getCanonicalFile();
        if (!script.isFile() || !script.canExecute()) {
            throw new WebApplicationException(
                    "Backup script is missing or not executable: " + script,
                    Response.Status.INTERNAL_SERVER_ERROR);
        }

        Map<String, Object> current = readProgress();
        String currentStatus = String.valueOf(current.get("status"));
        long currentPid = parseLong(String.valueOf(current.get("pid")));
        if ("running".equals(currentStatus) && isProcessAlive(currentPid)) {
            return Response.status(Response.Status.ACCEPTED).entity(current).build();
        }

        boolean runningAsRoot = "root".equals(System.getProperty("user.name"));
        List<String> command = new ArrayList<>();
        if (!runningAsRoot) {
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
        // Pass configured paths as arguments because sudo may sanitize the
        // environment and drop BACKUP_DIR / BACKUP_PROGRESS_FILE.
        command.add(directory.getAbsolutePath());
        command.add(getProgressFile().getAbsolutePath());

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

    @GET
    @Path("{name}")
    @Produces(MediaType.APPLICATION_OCTET_STREAM)
    public Response download(@PathParam("name") String name) throws StorageException, IOException {
        permissionsService.checkAdmin(getUserId());

        if (name == null || !SAFE_NAME.matcher(name).matches() || !name.endsWith(".tar.gz")) {
            throw new WebApplicationException(Response.status(Response.Status.NOT_FOUND).build());
        }

        File directory = getBackupDirectory();
        File file = new File(directory, name).getCanonicalFile();
        if (!file.getPath().startsWith(directory.getPath() + File.separator) || !file.isFile()) {
            throw new WebApplicationException(Response.status(Response.Status.NOT_FOUND).build());
        }

        StreamingOutput stream = (output) -> Files.copy(file.toPath(), output);

        return Response.ok(stream)
                .header("Content-Disposition", "attachment; filename=\"" + file.getName() + "\"")
                .header("Content-Length", file.length())
                .build();
    }
}
