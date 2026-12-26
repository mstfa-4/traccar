/*
 * Copyright 2026 Anton Tananaev (anton@traccar.org)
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
import org.traccar.model.Device;
import org.traccar.model.DeviceNote;
import org.traccar.model.User;
import org.traccar.model.UserRestrictions;
import org.traccar.storage.StorageException;
import org.traccar.storage.query.Columns;
import org.traccar.storage.query.Condition;
import org.traccar.storage.query.Order;
import org.traccar.storage.query.Request;

import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Path("device-notes")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class DeviceNoteResource extends BaseResource {

    private static final int MAX_NOTE_LENGTH = 4000;

    @GET
    public List<DeviceNote> get(@QueryParam("deviceId") long deviceId) throws StorageException {
        if (deviceId <= 0) {
            throw new WebApplicationException(Response.Status.BAD_REQUEST);
        }
        permissionsService.checkPermission(Device.class, getUserId(), deviceId);
        return storage.getObjects(DeviceNote.class, new Request(
                new Columns.All(),
                new Condition.Equals("deviceId", deviceId),
                new Order("creationTime", true, 0)));
    }

    @POST
    public Response add(DeviceNote entity) throws StorageException {
        if (entity == null || entity.getDeviceId() <= 0
                || entity.getNoteText() == null || entity.getNoteText().isBlank()
                || entity.getNoteText().strip().length() > MAX_NOTE_LENGTH) {
            throw new WebApplicationException(Response.Status.BAD_REQUEST);
        }

        long userId = getUserId();
        permissionsService.checkRestriction(userId, UserRestrictions::getReadonly);
        permissionsService.checkPermission(Device.class, userId, entity.getDeviceId());

        User user = permissionsService.getUser(userId);
        entity.setId(0);
        entity.setUserId(userId);
        entity.setCreatorName(user != null && user.getName() != null && !user.getName().isBlank()
                ? user.getName() : user != null ? user.getLogin() : "");
        entity.setCreationTime(new Date());
        entity.setNoteText(entity.getNoteText().strip());

        entity.setId(storage.addObject(entity, new Request(new Columns.Exclude("id"))));
        return Response.ok(entity).build();
    }

    /*
     * Requirement #4: the dashboard shows a red notification badge with the
     * number of saved notes on each device row. This endpoint returns the
     * note count per device in a single request instead of one request per
     * device. Non-administrator users only receive counts for the devices
     * they have permission to read (same rule as the devices endpoint).
     */
    @GET
    @Path("counts")
    public Map<Long, Long> getCounts() throws StorageException {
        long userId = getUserId();

        Set<Long> visibleDevices = new HashSet<>();
        if (permissionsService.getUser(userId).getAdministrator()) {
            try (var stream = storage.getObjectsStream(Device.class,
                    new Request(new Columns.Include("id")))) {
                stream.forEach(device -> visibleDevices.add(device.getId()));
            }
        } else {
            try (var stream = storage.getObjectsStream(Device.class,
                    new Request(
                            new Columns.Include("id"),
                            new Condition.Permission(User.class, userId, Device.class)))) {
                stream.forEach(device -> visibleDevices.add(device.getId()));
            }
        }

        Map<Long, Long> counts = new HashMap<>();
        if (!visibleDevices.isEmpty()) {
            try (var stream = storage.getObjectsStream(DeviceNote.class,
                    new Request(new Columns.Include("id", "deviceId")))) {
                stream.forEach(note -> {
                    if (visibleDevices.contains(note.getDeviceId())) {
                        counts.merge(note.getDeviceId(), 1L, Long::sum);
                    }
                });
            }
        }
        return counts;
    }

}
