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

import com.nimbusds.oauth2.sdk.ParseException;
import org.traccar.api.BaseResource;
import org.traccar.api.security.CodeRequiredException;
import org.traccar.api.security.LoginProtectionService;
import org.traccar.api.security.LoginResult;
import org.traccar.api.security.LoginService;
import org.traccar.api.signature.TokenManager;
import org.traccar.database.OpenIdProvider;
import org.traccar.helper.LogAction;
import org.traccar.helper.SessionHelper;
import org.traccar.helper.WebHelper;
import org.traccar.model.RevokedToken;
import org.traccar.model.User;
import org.traccar.storage.StorageException;
import org.traccar.storage.query.Columns;
import org.traccar.storage.query.Condition;
import org.traccar.storage.query.Request;

import jakarta.annotation.Nullable;
import jakarta.annotation.security.PermitAll;
import jakarta.inject.Inject;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.FormParam;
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
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.text.SimpleDateFormat;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.Date;
import java.util.Locale;

@Path("session")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_FORM_URLENCODED)
public class SessionResource extends BaseResource {

    @Inject
    private LoginService loginService;

    @Inject
    private LoginProtectionService loginProtectionService;

    @Inject
    @Nullable
    private OpenIdProvider openIdProvider;

    @Inject
    private TokenManager tokenManager;

    @Inject
    private LogAction actionLogger;

    @Context
    private HttpServletRequest request;

    @PermitAll
    @GET
    public User get(@QueryParam("token") String token) throws StorageException, IOException, GeneralSecurityException {

        if (token != null) {
            LoginResult loginResult;
            try {
                loginResult = loginService.login(token);
            } catch (SecurityException | GeneralSecurityException e) {
                throw new WebApplicationException(Response.status(Response.Status.UNAUTHORIZED).build());
            }
            if (loginResult != null) {
                User user = loginResult.getUser();
                SessionHelper.userLogin(actionLogger, request, user, loginResult.getExpiration());
                return user;
            }
        }

        HttpSession session = request.getSession(false);
        Long userId = session != null ? (Long) session.getAttribute(SessionHelper.USER_ID_KEY) : null;
        if (userId != null && SessionHelper.isSessionOriginValid(request)) {
            User user = permissionsService.getUser(userId);
            if (user != null) {
                return user;
            }
        }

        throw new WebApplicationException(Response.status(Response.Status.NOT_FOUND).build());
    }

    @Path("{id}")
    @GET
    public User get(@PathParam("id") long userId) throws StorageException {
        permissionsService.checkUser(getUserId(), userId);
        User user = storage.getObject(User.class, new Request(
                new Columns.All(), new Condition.Equals("id", userId)));
        if (user != null && user.getBlocked()) {
            throw new SecurityException("Account is blocked");
        }
        SessionHelper.userLogin(actionLogger, request, user, getUserPrincipal().getExpiration());
        return user;
    }

    @PermitAll
    @POST
    public Response add(
            @FormParam("email") String email,
            @FormParam("password") String password,
            @FormParam("code") Integer code) throws StorageException {

        String remoteAddress = WebHelper.retrieveRemoteAddress(request);

        if (!loginProtectionService.checkRateLimit(remoteAddress)) {
            return Response.status(Response.Status.TOO_MANY_REQUESTS).entity("errorTooManyAttempts").build();
        }

        if (loginProtectionService.isIpBlocked(remoteAddress)) {
            actionLogger.failedLogin(request);
            return Response.status(Response.Status.FORBIDDEN).entity("errorIpBlocked").build();
        }

        String normalizedEmail = email != null ? email.trim().toLowerCase(Locale.ROOT) : null;

        if (normalizedEmail != null && !normalizedEmail.isEmpty()) {
            User blockedUser = storage.getObject(User.class, new Request(
                    new Columns.All(),
                    new Condition.Or(
                            new Condition.Equals("email", normalizedEmail),
                            new Condition.Equals("login", normalizedEmail))));
            if (blockedUser != null && blockedUser.getBlocked()) {
                actionLogger.failedLogin(request);
                return Response.status(Response.Status.FORBIDDEN).entity("errorAccountBlocked").build();
            }
        }

        LoginResult loginResult;
        try {
            loginResult = loginService.login(email, password, code);
        } catch (CodeRequiredException e) {
            Response response = Response
                    .status(Response.Status.UNAUTHORIZED)
                    .header("WWW-Authenticate", "TOTP")
                    .build();
            throw new WebApplicationException(response);
        } catch (SecurityException e) {
            loginProtectionService.recordFailure(normalizedEmail, remoteAddress);
            throw e;
        }
        if (loginResult != null) {
            loginProtectionService.reset(normalizedEmail, remoteAddress);
            User user = loginResult.getUser();
            SessionHelper.userLogin(actionLogger, request, user, null);
            return Response.ok(user).build();
        } else {
            actionLogger.failedLogin(request);
            loginProtectionService.recordFailure(normalizedEmail, remoteAddress);
            if (loginProtectionService.isIpBlocked(remoteAddress)) {
                return Response.status(Response.Status.FORBIDDEN).entity("errorIpBlocked").build();
            }
            throw new WebApplicationException(Response.status(Response.Status.UNAUTHORIZED).build());
        }
    }

    @DELETE
    public Response remove() {
        actionLogger.logout(request, getUserId());
        request.getSession().removeAttribute(SessionHelper.USER_ID_KEY);
        return Response.noContent().build();
    }

    @Path("token")
    @POST
    public String requestToken(
            @QueryParam("expiration") String expirationParam)
            throws StorageException, GeneralSecurityException, IOException {
        /*
         * تاریخ انقضا از سه راه پذیرفته می‌شود تا هیچ کلاینتی (وب، اپ موبایل،
         * اسکریپت) با خطای ۴۰۰ مواجه نشود:
         * ۱) پارامتر کوئری «expiration»؛
         * ۲) بدنهٔ فرم (application/x-www-form-urlencoded) با همان کلید؛
         * ۳) درخواست بدون بدنه و بدون Content-Type (فراخوانی اتصال سوکت در
         *    کلاینت وب) که قبلاً باعث IllegalStateException در Jersey و در
         *    نتیجه پاسخ ۴۰۰ می‌شد.
         */
        Date expiration = parseExpiration(expirationParam);
        if (expiration == null) {
            expiration = parseExpiration(readFormExpiration());
        }
        Date currentExpiration = getUserPrincipal().getExpiration();
        if (currentExpiration != null && (expiration == null || currentExpiration.before(expiration))) {
            expiration = currentExpiration;
        }
        String token = tokenManager.generateToken(getUserId(), expiration);
        TokenManager.TokenData data = tokenManager.decodeToken(token);
        actionLogger.token(request, getUserId(), data.getId());
        return token;
    }

    private String readFormExpiration() throws IOException {
        String contentType = request.getHeader("Content-Type");
        if (contentType == null
                || !contentType.toLowerCase(Locale.ROOT).contains(MediaType.APPLICATION_FORM_URLENCODED)) {
            return null;
        }
        byte[] body = request.getInputStream().readAllBytes();
        if (body.length == 0) {
            return null;
        }
        for (String pair : new String(body, StandardCharsets.UTF_8).split("&")) {
            String[] keyValue = pair.split("=", 2);
            if (keyValue.length == 2
                    && "expiration".equals(URLDecoder.decode(keyValue[0], StandardCharsets.UTF_8))) {
                return URLDecoder.decode(keyValue[1], StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    private static Date parseExpiration(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Date.from(OffsetDateTime.parse(value.trim()).toInstant());
        } catch (DateTimeParseException e) {
            // try next format
        }
        try {
            return Date.from(Instant.parse(value.trim()));
        } catch (DateTimeParseException e) {
            // try next format
        }
        try {
            return new SimpleDateFormat(
                    "EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US).parse(value.trim());
        } catch (java.text.ParseException e) {
            return null;
        }
    }

    @Path("token/revoke")
    @POST
    public Response revokeToken(
            @FormParam("token") String token) throws StorageException, GeneralSecurityException, IOException {
        TokenManager.TokenData data = tokenManager.decodeToken(token);
        RevokedToken revokedToken = new RevokedToken();
        revokedToken.setId(data.getId());
        storage.addObject(revokedToken, new Request(new Columns.Include("id")));
        return Response.noContent().build();
    }

    @PermitAll
    @Path("openid/auth")
    @GET
    public Response openIdAuth() {
        if (openIdProvider == null) {
            throw new UnsupportedOperationException("OpenID not enabled");
        }
        return Response.seeOther(openIdProvider.createAuthUri()).build();
    }

    @PermitAll
    @Path("openid/callback")
    @GET
    public Response requestToken() throws IOException, StorageException, ParseException, GeneralSecurityException {
        if (openIdProvider == null) {
            throw new UnsupportedOperationException("OpenID not enabled");
        }
        return Response.seeOther(openIdProvider.handleCallback(request.getQueryString(), request)).build();
    }

}
