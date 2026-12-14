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

   - "sudo: I'm sorry traccar. I'm afraid I can't do that." -> the user is not
     in sudoers at all: /etc/sudoers.d/traccar-backup is missing, or it is
     ignored because of wrong owner/mode (must be root:root and 0440).
     This message is the sudo-rs wording (default on Ubuntu 25.10+/26.04).
   - "sudo: a password is required" or
     "user ... is not allowed to execute ..."  -> missing or wrong sudoers rule
   - "unknown setting: 'requiretty'" on every sudo call -> an old-style
     "Defaults!traccar !requiretty" line is present in a sudoers file;
     sudo-rs does not know that setting. Remove the line (it is not needed:
     requiretty is off by default on sudo-rs and on modern classic sudo).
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

The required rule is equivalent to (a bare command path in sudoers allows the
command with any arguments - this is also the sudo-rs semantics):

    <service-user> ALL=(root) NOPASSWD: /usr/local/bin/traccar-backup.sh

Do NOT add a "Defaults!... !requiretty" line on Ubuntu 25.10+/26.04 (sudo-rs):
it is rejected as an unknown setting and it is unnecessary on every modern
system (classic sudo also defaults requiretty to off).

Note: with the updated BackupResource the error message returned by the API
now contains the exit code and the launcher output (e.g. "sudo: a password is
required"), which makes the root cause visible directly in the UI.
