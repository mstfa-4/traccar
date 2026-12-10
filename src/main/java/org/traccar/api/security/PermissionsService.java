/*
 * Copyright 2022 - 2026 Anton Tananaev (anton@traccar.org)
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
package org.traccar.api.security;

import com.google.inject.servlet.RequestScoped;
import org.traccar.model.BaseModel;
import org.traccar.model.Calendar;
import org.traccar.model.Command;
import org.traccar.model.Device;
import org.traccar.model.Driver;
import org.traccar.model.Geofence;
import org.traccar.model.Group;
import org.traccar.model.GroupedModel;
import org.traccar.model.LinkedDevice;
import org.traccar.model.Maintenance;
import org.traccar.model.ManagedUser;
import org.traccar.model.Notification;
import org.traccar.model.Schedulable;
import org.traccar.model.Server;
import org.traccar.model.User;
import org.traccar.model.UserRestrictions;
import org.traccar.storage.Storage;
import org.traccar.storage.StorageException;
import org.traccar.storage.query.Columns;
import org.traccar.storage.query.Condition;
import org.traccar.storage.query.Request;

import jakarta.inject.Inject;
import java.util.Objects;

@RequestScoped
public class PermissionsService {

    private final Storage storage;

    private Server server;
    private User user;

    @Inject
    public PermissionsService(Storage storage) {
        this.storage = storage;
    }

    public Server getServer() throws StorageException {
        if (server == null) {
            server = storage.getObject(
                    Server.class, new Request(new Columns.All()));
        }
        return server;
    }

    public User getUser(long userId) throws StorageException {
        if (user == null && userId > 0) {
            if (userId == ServiceAccountUser.ID) {
                user = new ServiceAccountUser();
            } else {
                user = storage.getObject(
                        User.class, new Request(new Columns.All(), new Condition.Equals("id", userId)));
            }
        }
        return user;
    }

    public boolean notAdmin(long userId) throws StorageException {
        return !getUser(userId).getAdministrator();
    }

    public void checkAdmin(long userId) throws StorageException, SecurityException {
        if (!getUser(userId).getAdministrator()) {
            throw new SecurityException("Administrator access required");
        }
    }

    public void checkManager(long userId) throws StorageException, SecurityException {
        if (!getUser(userId).getAdministrator() && getUser(userId).getUserLimit() == 0) {
            throw new SecurityException("Manager access required");
        }
    }

    public interface CheckRestrictionCallback {
        boolean denied(UserRestrictions userRestrictions);
    }

    public void checkRestriction(
            long userId, CheckRestrictionCallback callback) throws StorageException, SecurityException {
        if (!getUser(userId).getAdministrator()
                && (callback.denied(getServer()) || callback.denied(getUser(userId)))) {
            throw new SecurityException("Operation restricted");
        }
    }

    public void checkReportRestriction(long userId, String reportType)
            throws StorageException, SecurityException {
        User user = getUser(userId);
        if (!user.getAdministrator() && user.getDisableReports()) {
            throw new SecurityException("Operation restricted");
        }
        if (user.hasDisabledReport(reportType)) {
            throw new SecurityException("Report access restricted: " + reportType);
        }
    }

    public void checkEdit(
            long userId, Class<?> clazz, boolean addition, boolean skipReadonly)
            throws StorageException, SecurityException {
        String actionPermission = getUiActionPermission(clazz, addition, false);
        checkWrite(userId, clazz, addition, skipReadonly, actionPermission);
    }

    public void checkDelete(long userId, Class<?> clazz) throws StorageException, SecurityException {
        String actionPermission = getUiActionPermission(clazz, false, true);
        checkWrite(userId, clazz, false, false, actionPermission);
    }

    public void checkUiActionPermission(long userId, String actionPermission)
            throws StorageException, SecurityException {
        User user = getUser(userId);
        if (!user.getAdministrator() && !user.hasUiActionPermission(actionPermission)) {
            throw new SecurityException("UI action access is disabled: " + actionPermission);
        }
    }

    private String getUiActionPermission(Class<?> clazz, boolean addition, boolean deletion) {
        String operation = deletion ? "delete" : addition ? "create" : "edit";
        if (clazz.equals(Device.class)) {
            return "device." + operation;
        } else if (clazz.equals(Group.class)) {
            return "groups." + operation;
        } else if (clazz.equals(Driver.class)) {
            return "drivers." + operation;
        } else if (clazz.equals(Calendar.class)) {
            return "calendars." + operation;
        } else if (clazz.equals(Command.class)) {
            return "commands." + operation;
        } else if (clazz.equals(Notification.class)) {
            return "notifications." + operation;
        } else if (clazz.equals(Maintenance.class)) {
            return "maintenance." + operation;
        } else if (clazz.equals(Geofence.class)) {
            return "geofences." + operation;
        } else if (clazz.equals(User.class)) {
            if (deletion) {
                return "users.delete";
            } else if (addition) {
                return "users.create";
            }
            return "settings.userEdit";
        }
        return null;
    }

    private void checkWrite(
            long userId, Class<?> clazz, boolean addition, boolean skipReadonly, String actionPermission)
            throws StorageException, SecurityException {
        User user = getUser(userId);
        if (user.getAdministrator()) {
            return;
        }

        boolean actionAllowed = actionPermission != null && user.hasUiActionPermission(actionPermission);
        if (actionPermission != null && !actionAllowed) {
            throw new SecurityException("UI action access is disabled: " + actionPermission);
        }

        boolean denied = false;
        if (!skipReadonly && (getServer().getReadonly() || user.getReadonly() && !actionAllowed)) {
            denied = true;
        } else if (clazz.equals(Device.class)) {
            denied = getServer().getDeviceReadonly() || user.getDeviceReadonly() && !actionAllowed
                    || addition && user.getDeviceLimit() == 0;
            if (!denied && addition && user.getDeviceLimit() > 0) {
                int deviceCount = storage.getObjects(Device.class, new Request(
                        new Columns.Include("id"),
                        new Condition.Permission(User.class, userId, Device.class))).size();
                denied = deviceCount >= user.getDeviceLimit();
            }
        } else if (clazz.equals(Command.class)) {
            // limitCommands still prevents sending commands (see CommandResource.send).
            // An explicit commands.* permission may allow management of command templates.
            denied = getServer().getLimitCommands() || user.getLimitCommands() && !actionAllowed;
        }
        if (denied) {
            throw new SecurityException("Write access denied");
        }
    }

    public void checkEdit(
            long userId, BaseModel object, boolean addition, boolean skipReadonly)
            throws StorageException, SecurityException {
        if (!getUser(userId).getAdministrator()) {
            if (object instanceof User target && !addition && target.getId() == userId) {
                checkWrite(userId, object.getClass(), addition, skipReadonly, null);
            } else {
                String actionPermission = getUiActionPermission(object.getClass(), addition, false);
                checkWrite(userId, object.getClass(), addition, skipReadonly, actionPermission);
            }
            if (object instanceof GroupedModel after) {
                if (after.getGroupId() > 0) {
                    GroupedModel before = null;
                    if (!addition) {
                        before = storage.getObject(after.getClass(), new Request(
                                new Columns.Include("groupId"), new Condition.Equals("id", after.getId())));
                    }
                    if (before == null || before.getGroupId() != after.getGroupId()) {
                        checkPermission(Group.class, userId, after.getGroupId());
                    }
                }
            }
            if (object instanceof Schedulable after) {
                if (after.getCalendarId() > 0) {
                    Schedulable before = null;
                    if (!addition) {
                        before = storage.getObject(after.getClass(), new Request(
                                new Columns.Include("calendarId"), new Condition.Equals("id", object.getId())));
                    }
                    if (before == null || before.getCalendarId() != after.getCalendarId()) {
                        checkPermission(Calendar.class, userId, after.getCalendarId());
                    }
                }
            }
            if (object instanceof Notification after) {
                if (after.getCommandId() > 0) {
                    Notification before = null;
                    if (!addition) {
                        before = storage.getObject(after.getClass(), new Request(
                                new Columns.Include("commandId"), new Condition.Equals("id", object.getId())));
                    }
                    if (before == null || before.getCommandId() != after.getCommandId()) {
                        checkPermission(Command.class, userId, after.getCommandId());
                    }
                }
            }
        }
    }

    public void checkUser(long userId, long managedUserId) throws StorageException, SecurityException {
        if (userId != managedUserId && !getUser(userId).getAdministrator()) {
            if (!getUser(userId).getManager()
                    || storage.getPermissions(User.class, userId, ManagedUser.class, managedUserId).isEmpty()) {
                throw new SecurityException("User access denied");
            }
        }
    }

    public void checkUserUpdate(long userId, User before, User after) throws StorageException, SecurityException {
        if (before.getAdministrator() != after.getAdministrator()
                || before.getDeviceLimit() != after.getDeviceLimit()
                || before.getUserLimit() != after.getUserLimit()
                || before.getBlocked() != after.getBlocked()
                || !Objects.equals(before.getLogin(), after.getLogin())) {
            checkAdmin(userId);
        }
        User user = userId > 0 ? getUser(userId) : null;
        if (user != null && user.getExpirationTime() != null
                && !Objects.equals(before.getExpirationTime(), after.getExpirationTime())
                && (after.getExpirationTime() == null
                || user.getExpirationTime().compareTo(after.getExpirationTime()) < 0)) {
            checkAdmin(userId);
        }
        if (before.getReadonly() != after.getReadonly()
                || before.getDeviceReadonly() != after.getDeviceReadonly()
                || before.getDisabled() != after.getDisabled()
                || before.getLimitCommands() != after.getLimitCommands()
                || before.getDisableReports() != after.getDisableReports()
                || before.getFixedEmail() != after.getFixedEmail()) {
            if (userId == after.getId()) {
                checkAdmin(userId);
            } else if (after.getId() > 0) {
                checkUser(userId, after.getId());
            } else {
                checkManager(userId);
            }
        }
        /*
         * Changes to the per-user report permissions ("disabledReports" attribute) are
         * restricted the same way as the other user restrictions: users cannot modify
         * their own restrictions, managers can only manage their managed users and
         * administrators have full access. Anonymous self-registration is allowed to
         * restrict its own reports, which is harmless.
         */
        if (!before.getDisabledReports().equals(after.getDisabledReports())) {
            if (userId > 0 && userId == after.getId()) {
                checkAdmin(userId);
            } else if (after.getId() > 0) {
                checkUser(userId, after.getId());
            } else if (userId > 0) {
                checkManager(userId);
            }
        }
        if (before.getFixedEmail() && !before.getEmail().equals(after.getEmail())) {
            checkAdmin(userId);
        }
    }

    public <T extends BaseModel> void checkPermission(
            Class<T> clazz, long userId, long objectId) throws StorageException, SecurityException {
        Class<? extends BaseModel> queryClass = clazz.equals(LinkedDevice.class) ? Device.class : clazz;
        if (!getUser(userId).getAdministrator() && !(queryClass.equals(User.class) && userId == objectId)) {
            var object = storage.getObject(queryClass, new Request(
                    new Columns.Include("id"),
                    new Condition.And(
                            new Condition.Equals("id", objectId),
                            new Condition.Permission(
                                    User.class, userId,
                                    queryClass.equals(User.class) ? ManagedUser.class : queryClass))));
            if (object == null) {
                throw new SecurityException(queryClass.getSimpleName() + " access denied");
            }
        }
    }

}
