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
import org.traccar.helper.LogAction;
import org.traccar.model.DeviceAlert;
import org.traccar.storage.StorageException;
import org.traccar.storage.query.Columns;
import org.traccar.storage.query.Condition;
import org.traccar.storage.query.Order;
import org.traccar.storage.query.Request;

import jakarta.inject.Inject;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.Collection;
import java.util.Date;
import java.util.LinkedList;
import java.util.List;

/*
 * اعلان‌های مجزای هر کاربر (اعلانات).
 *
 * GET  api/alerts?read=false  → اعلانات جدید (خوانده‌نشده)
 * GET  api/alerts?read=true   → تاریخچه اعلانات (خوانده‌شده)
 * GET  api/alerts             → همه اعلان‌های کاربر جاری
 * POST api/alerts/{id}/read   → علامت‌گذاری یک اعلان به‌عنوان خوانده‌شده
 * POST api/alerts/readall     → علامت‌گذاری همه اعلان‌های خوانده‌نشده
 * DELETE api/alerts/{id}      → حذف یک اعلان (دکمه حذف در تاریخچه اعلانات)
 *
 * هر کاربر فقط به اعلان‌های خودش دسترسی دارد؛ کاربران مدیر هم فقط
 * اعلان‌های خودشان را می‌بینند (اعلان برای هر کاربر به‌صورت مجزا صادر
 * می‌شود).
 */
@Path("alerts")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class AlertResource extends BaseResource {

    @Inject
    private LogAction actionLogger;

    @Context
    private HttpServletRequest request;

    @GET
    public Collection<DeviceAlert> get(@QueryParam("read") Boolean read) throws StorageException {
        List<Condition> conditions = new LinkedList<>();
        conditions.add(new Condition.Equals("userId", getUserId()));
        if (read != null) {
            conditions.add(new Condition.Equals("readStatus", read));
        }
        return storage.getObjects(DeviceAlert.class, new Request(
                new Columns.All(),
                Condition.merge(conditions),
                new Order("creationTime", true, 0)));
    }

    @Path("{id}/read")
    @POST
    public Response markRead(@PathParam("id") long id) throws StorageException {
        DeviceAlert alert = storage.getObject(DeviceAlert.class, new Request(
                new Columns.All(), new Condition.Equals("id", id)));
        if (alert == null || alert.getUserId() != getUserId()) {
            throw new WebApplicationException(Response.status(Response.Status.NOT_FOUND).build());
        }
        markAsRead(alert);
        actionLogger.edit(request, getUserId(), alert);
        return Response.ok(alert).build();
    }

    @Path("readall")
    @POST
    public Response markAllRead() throws StorageException {
        List<DeviceAlert> unread = storage.getObjects(DeviceAlert.class, new Request(
                new Columns.All(),
                new Condition.And(
                        new Condition.Equals("userId", getUserId()),
                        new Condition.Equals("readStatus", false))));
        for (DeviceAlert alert : unread) {
            markAsRead(alert);
        }
        if (!unread.isEmpty()) {
            actionLogger.edit(request, getUserId(), unread.getFirst());
        }
        return Response.noContent().build();
    }

    private void markAsRead(DeviceAlert alert) {
        if (alert.getReadStatus()) {
            return;
        }
        alert.setReadStatus(true);
        alert.setReadTime(new Date());
        try {
            storage.updateObject(alert, new Request(
                    new Columns.Include("readStatus", "readTime"),
                    new Condition.Equals("id", alert.getId())));
        } catch (StorageException e) {
            throw new WebApplicationException(e, Response.Status.INTERNAL_SERVER_ERROR);
        }
    }

    /*
     * حذف یک اعلان از تاریخچه اعلانات (requirement #6): هر کاربر فقط می‌تواند
     * اعلان خودش را حذف کند؛ اگر اعلان متعلق به کاربر دیگری باشد یا وجود
     * نداشته باشد، همان پاسخ ۴۰۴ برگردانده می‌شود تا وجود اعلان‌های دیگران
     * قابل تشخیص نباشد.
     */
    @Path("{id}")
    @DELETE
    public Response delete(@PathParam("id") long id) throws StorageException {
        DeviceAlert alert = storage.getObject(DeviceAlert.class, new Request(
                new Columns.All(), new Condition.Equals("id", id)));
        if (alert == null || alert.getUserId() != getUserId()) {
            throw new WebApplicationException(Response.Status.NOT_FOUND);
        }
        storage.removeObject(DeviceAlert.class, new Request(
                new Condition.Equals("id", id)));
        actionLogger.remove(request, getUserId(), DeviceAlert.class, id);
        return Response.noContent().build();
    }

}
