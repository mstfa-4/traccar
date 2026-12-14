Manual backup troubleshooting (POST /api/backups/run)
======================================================

Symptom
-------
Clicking "شروع بکاپ دستی" on /settings/backups fails with:

    jakarta.ws.rs.WebApplicationException: Backup script could not be started.
    Check sudoers and /tmp/traccar-manual-backup-<random>.log

What happens
------------
The API runs /usr/local/bin/traccar-backup.sh through `sudo -n`. The process
exits immediately with a non-zero code and no backup is running, so the API
reports a startup failure. On servers where the traccar service runs as root
the script is started directly and sudo is not involved at all.

How to diagnose
---------------
1. Check which user runs the service:

       systemctl show traccar -p User

   Empty output means root. Anything else (e.g. "traccar") means the sudo path
   is used.

2. Open the log file from the error message (for example
   /tmp/traccar-manual-backup-14495598459597921415.log). The first line states
   the exact reason:

   - "sudo: a password is required" or
     "user ... is not allowed to execute ..."  -> missing or wrong sudoers rule
   - "sudo: sorry, you must have a tty to run sudo" -> requiretty is enabled
   - "flock: command not found" -> util-linux is missing (unlikely)
   - "Permission denied" -> check /var/backups/traccar ownership

3. Check the backup script itself:

       ls -l /usr/local/bin/traccar-backup.sh /var/backups/traccar

   The script must exist, be executable and owned by root.

Fix for the common case (missing sudoers rule)
---------------------------------------------
1. As root, install the provided rule file:

       install -o root -g root -m 0440 setup/traccar-backup-sudoers /etc/sudoers.d/traccar-backup

2. If the service user is not "traccar" (step 1 of the diagnosis), edit the
   file and replace "traccar" with the real user.

3. Validate:

       visudo -c -f /etc/sudoers.d/traccar-backup

4. Retry the manual backup in the UI. No service restart is required.

The required rule is equivalent to:

    <service-user> ALL=(root) NOPASSWD: /usr/local/bin/traccar-backup.sh
    Defaults!<service-user> !requiretty

Note: with the updated BackupResource the error message returned by the API
now contains the exit code and the launcher output (e.g. "sudo: a password is
required"), which makes the root cause visible directly in the UI.
