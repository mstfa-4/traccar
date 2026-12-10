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
package org.traccar.api.resource;

import com.warrenstrange.googleauth.GoogleAuthenticator;
import org.traccar.api.BaseObjectResource;
import org.traccar.api.security.LoginProtectionService;
import org.traccar.config.Config;
import org.traccar.config.Keys;
import org.traccar.helper.LogAction;
import org.traccar.helper.SessionHelper;
import org.traccar.helper.model.UserUtil;
import org.traccar.model.Device;
import org.traccar.model.ManagedUser;
import org.traccar.model.Permission;
import org.traccar.model.User;
import org.traccar.storage.StorageException;
import org.traccar.storage.query.Columns;
import org.traccar.storage.query.Condition;
import org.traccar.storage.query.Order;
import org.traccar.storage.query.Request;

import jakarta.annotation.security.PermitAll;
import jakarta.inject.Inject;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;

@Path("users")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class UserResource extends BaseObjectResource<User> {

    @Inject
    private Config config;

    @Inject
    private LogAction actionLogger;

    @Inject
    private LoginProtectionService loginProtectionService;

    @Context
    private HttpServletRequest request;

    public UserResource() {
        super(User.class);
    }

    @GET
    public Stream<User> get(
            @QueryParam("userId") long userId, @QueryParam("deviceId") long deviceId,
            @QueryParam("excludeAttributes") boolean excludeAttributes,
            @QueryParam("limit") int limit, @QueryParam("offset") int offset,
            @QueryParam("keyword") String keyword) throws StorageException {
        var conditions = new LinkedList<Condition>();
        if (userId > 0) {
            permissionsService.checkUser(getUserId(), userId);
            conditions.add(new Condition.Permission(User.class, userId, ManagedUser.class).excludeGroups());
        } else if (permissionsService.notAdmin(getUserId())) {
            conditions.add(new Condition.Permission(User.class, getUserId(), ManagedUser.class).excludeGroups());
        }
        if (deviceId > 0) {
            permissionsService.checkManager(getUserId());
            permissionsService.checkPermission(Device.class, getUserId(), deviceId);
            conditions.add(new Condition.Permission(User.class, Device.class, deviceId).excludeGroups());
        }
        if (keyword != null && !keyword.isEmpty()) {
            conditions.add(new Condition.Contains(List.of("name", "email"), keyword));
        }
        Columns columns = excludeAttributes ? new Columns.Exclude("attributes") : new Columns.All();
        return storage.getObjectsStream(baseClass, new Request(
                columns, Condition.merge(conditions), new Order("name", false, limit, offset)));
    }

    @Override
    @PermitAll
    @POST
    public Response add(User entity) throws StorageException {
        if (getUserId() > 0) {
            permissionsService.checkUiActionPermission(getUserId(), "users.create");
        }
        if (entity.getAttributes() != null && entity.getAttributes().containsKey("uiPermissions")) {
            User actor = getUserId() > 0 ? permissionsService.getUser(getUserId()) : null;
            if (getUserId() != 1 || actor == null || !actor.getAdministrator()) {
                throw new SecurityException("Only the primary administrator can assign UI permissions");
            }
        }
        User currentUser = getUserId() > 0 ? permissionsService.getUser(getUserId()) : null;
        if (currentUser == null || !currentUser.getAdministrator()) {
            permissionsService.checkUserUpdate(getUserId(), new User(), entity);
            if (currentUser != null && currentUser.getUserLimit() != 0) {
                int userLimit = currentUser.getUserLimit();
                if (userLimit > 0) {
                    int userCount = storage.getObjects(baseClass, new Request(
                            new Columns.All(),
                            new Condition.Permission(User.class, getUserId(), ManagedUser.class).excludeGroups()))
                            .size();
                    if (userCount >= userLimit) {
                        throw new SecurityException("Manager user limit reached");
                    }
                }
            } else {
                if (UserUtil.isEmpty(storage)) {
                    entity.setAdministrator(true);
                } else if (!permissionsService.getServer().getRegistration()) {
                    throw new SecurityException("Registration disabled");
                }
                if (permissionsService.getServer().getBoolean(Keys.WEB_TOTP_FORCE.getKey())
                        && entity.getTotpKey() == null) {
                    throw new SecurityException("One-time password key is required");
                }
                UserUtil.setUserDefaults(entity, config);
            }
        }

        entity.setBlocked(false);

        entity.setId(storage.addObject(entity, new Request(new Columns.Exclude("id"))));
        storage.updateObject(entity, new Request(
                new Columns.Include("hashedPassword", "salt"),
                new Condition.Equals("id", entity.getId())));

        actionLogger.create(request, getUserId(), entity);

        if (currentUser != null && currentUser.getUserLimit() != 0) {
            storage.addPermission(new Permission(User.class, getUserId(), ManagedUser.class, entity.getId()));
            actionLogger.link(request, getUserId(), User.class, getUserId(), ManagedUser.class, entity.getId());
        }
        return Response.ok(entity).build();
    }


    /**
     * Per-page and per-action UI permissions may only be changed by the original
     * administrator account (ID 1). This check also applies when another admin
     * edits a user through the ordinary users endpoint.
     */
    @Path("{id}")
    @PUT
    @Override
    public Response update(User entity) throws Exception {
        User before = storage.getObject(User.class, new Request(
                new Columns.All(), new Condition.Equals("id", entity.getId())));
        if (before == null) {
            throw new SecurityException("User not found");
        }
        if (before.getId() == 1 && before.getAdministrator() && !entity.getAdministrator()) {
            throw new SecurityException("The primary administrator account cannot be demoted");
        }
        Map<String, Object> oldAttributes = before.getAttributes();
        Map<String, Object> newAttributes = entity.getAttributes();
        Object oldPermissions = oldAttributes != null ? oldAttributes.get("uiPermissions") : null;
        Object newPermissions = newAttributes != null ? newAttributes.get("uiPermissions") : null;
        if (!Objects.equals(oldPermissions, newPermissions)) {
            User actor = permissionsService.getUser(getUserId());
            if (getUserId() != 1 || actor == null || !actor.getAdministrator()) {
                throw new SecurityException("Only the primary administrator can change UI permissions");
            }
        }
        return super.update(entity);
    }

    /**
     * Unblocks a previously blocked account. Only administrators are allowed to unblock accounts.
     * The failure counters are cleared, so the user can immediately try to log in again.
     */
    @Path("unblock/{id}")
    @Consumes(MediaType.WILDCARD)
    @POST
    public Response unblock(@PathParam("id") long id) throws StorageException {
        permissionsService.checkAdmin(getUserId());
        User user = storage.getObject(User.class, new Request(
                new Columns.All(), new Condition.Equals("id", id)));
        if (user == null) {
            return Response.status(Response.Status.NOT_FOUND).build();
        }
        if (user.getBlocked()) {
            user.setBlocked(false);
            storage.updateObject(user, new Request(
                    new Columns.Include("blocked"),
                    new Condition.Equals("id", user.getId())));
            loginProtectionService.resetAccount(user.getEmail());
            actionLogger.edit(request, getUserId(), user);
        }
        return Response.ok(user).build();
    }

    @Path("{id}")
    @DELETE
    public Response remove(@PathParam("id") long id) throws Exception {
        Response response = super.remove(id);
        if (getUserId() == id) {
            request.getSession().removeAttribute(SessionHelper.USER_ID_KEY);
        }
        return response;
    }

    @Path("totp")
    @PermitAll
    @POST
    public String generateTotpKey() throws StorageException {
        if (!permissionsService.getServer().getBoolean(Keys.WEB_TOTP_ENABLE.getKey())) {
            throw new SecurityException("One-time password is disabled");
        }
        return new GoogleAuthenticator().createCredentials().getKey();
    }

}
