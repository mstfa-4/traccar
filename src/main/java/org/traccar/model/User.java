/*
 * Copyright 2013 - 2024 Anton Tananaev (anton@traccar.org)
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
package org.traccar.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import org.apache.commons.lang3.builder.EqualsBuilder;
import org.traccar.helper.Hashing;
import org.traccar.storage.QueryIgnore;
import org.traccar.storage.StorageName;

import java.util.Collection;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

@StorageName("tc_users")
public class User extends ExtendedModel implements UserRestrictions, Disableable {

    private String name;

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    private String login;

    public String getLogin() {
        return login;
    }

    public void setLogin(String login) {
        this.login = login != null ? login.toLowerCase(Locale.ROOT) : null;
    }

    private String email;

    public String getEmail() {
        return email;
    }

    public void setEmail(String email) {
        this.email = email.trim().toLowerCase(Locale.ROOT);
    }

    private String phone;

    public String getPhone() {
        return phone;
    }

    public void setPhone(String phone) {
        this.phone = phone != null ? phone.trim() : null;
    }

    private boolean readonly;

    @Override
    public boolean getReadonly() {
        return readonly;
    }

    public void setReadonly(boolean readonly) {
        this.readonly = readonly;
    }

    private boolean administrator;

    @QueryIgnore
    @JsonIgnore
    public boolean getManager() {
        return userLimit != 0;
    }

    public boolean getAdministrator() {
        return administrator;
    }

    public void setAdministrator(boolean administrator) {
        this.administrator = administrator;
    }

    private String map;

    public String getMap() {
        return map;
    }

    public void setMap(String map) {
        this.map = map;
    }

    private double latitude;

    public double getLatitude() {
        return latitude;
    }

    public void setLatitude(double latitude) {
        this.latitude = latitude;
    }

    private double longitude;

    public double getLongitude() {
        return longitude;
    }

    public void setLongitude(double longitude) {
        this.longitude = longitude;
    }

    private int zoom;

    public int getZoom() {
        return zoom;
    }

    public void setZoom(int zoom) {
        this.zoom = zoom;
    }

    private String coordinateFormat;

    public String getCoordinateFormat() {
        return coordinateFormat;
    }

    public void setCoordinateFormat(String coordinateFormat) {
        this.coordinateFormat = coordinateFormat;
    }

    private boolean disabled;

    @Override
    public boolean getDisabled() {
        return disabled;
    }

    @Override
    public void setDisabled(boolean disabled) {
        this.disabled = disabled;
    }

    private boolean blocked;

    public boolean getBlocked() {
        return blocked;
    }

    public void setBlocked(boolean blocked) {
        this.blocked = blocked;
    }

    private Date expirationTime;

    @Override
    public Date getExpirationTime() {
        return expirationTime;
    }

    @Override
    public void setExpirationTime(Date expirationTime) {
        this.expirationTime = expirationTime;
    }

    private int deviceLimit;

    public int getDeviceLimit() {
        return deviceLimit;
    }

    public void setDeviceLimit(int deviceLimit) {
        this.deviceLimit = deviceLimit;
    }

    private int userLimit;

    public int getUserLimit() {
        return userLimit;
    }

    public void setUserLimit(int userLimit) {
        this.userLimit = userLimit;
    }

    private boolean deviceReadonly;

    @Override
    public boolean getDeviceReadonly() {
        return deviceReadonly;
    }

    public void setDeviceReadonly(boolean deviceReadonly) {
        this.deviceReadonly = deviceReadonly;
    }

    private boolean limitCommands;

    @Override
    public boolean getLimitCommands() {
        return limitCommands;
    }

    public void setLimitCommands(boolean limitCommands) {
        this.limitCommands = limitCommands;
    }

    private boolean disableReports;

    @Override
    public boolean getDisableReports() {
        return disableReports;
    }

    public void setDisableReports(boolean disableReports) {
        this.disableReports = disableReports;
    }

    private boolean fixedEmail;

    @Override
    public boolean getFixedEmail() {
        return fixedEmail;
    }

    public void setFixedEmail(boolean fixedEmail) {
        this.fixedEmail = fixedEmail;
    }

    /**
     * Returns the list of report types that are individually disabled for this user.
     * The list is stored as a JSON array in the "disabledReports" user attribute.
     * An absent or empty list means all reports are permitted.
     */
    @JsonIgnore
    @QueryIgnore
    public List<String> getDisabledReports() {
        Object value = getAttributes().get("disabledReports");
        if (value instanceof Collection<?> collection) {
            return collection.stream().map(String::valueOf).distinct().sorted().toList();
        }
        return List.of();
    }

    @JsonIgnore
    @QueryIgnore
    public boolean hasUiPagePermission(String pageKey) {
        if (getId() == 1 && getAdministrator()) {
            return true;
        }
        Object uiPermissionsValue = getAttributes().get("uiPermissions");
        if (uiPermissionsValue instanceof Map<?, ?> uiPermissions) {
            Object pagesValue = uiPermissions.get("pages");
            if (pagesValue instanceof Map<?, ?> pages) {
                return Boolean.TRUE.equals(pages.get(pageKey));
            }
        }
        return false;
    }

    @JsonIgnore
    @QueryIgnore
    public boolean hasUiActionPermission(String actionKey) {
        if (getId() == 1 && getAdministrator()) {
            return true;
        }
        Object uiPermissionsValue = getAttributes().get("uiPermissions");
        if (uiPermissionsValue instanceof Map<?, ?> uiPermissions) {
            Object actionsValue = uiPermissions.get("actions");
            if (actionsValue instanceof Map<?, ?> actions) {
                return Boolean.TRUE.equals(actions.get(actionKey));
            }
        }
        return false;
    }

    @JsonIgnore
    @QueryIgnore
    public boolean hasDisabledReport(String reportType) {
        if (getId() == 1 && getAdministrator()) {
            return false;
        }
        if (getDisabledReports().contains(reportType)) {
            return true;
        }

        String permissionKey = switch (reportType) {
            case "combined" -> "reports.combined";
            case "performance" -> "reports.performance";
            case "antennaCoverage" -> "reports.antennaCoverage";
            case "events" -> "reports.events";
            case "geofences" -> "reports.geofences";
            case "trips" -> "reports.trips";
            case "stops" -> "reports.stops";
            case "summary" -> "reports.summary";
            case "chart" -> "reports.chart";
            case "replay" -> "replay";
            case "route", "positions" -> "reports.positions";
            case "logs" -> "reports.logs";
            case "scheduled" -> "reports.scheduled";
            case "statistics" -> "reports.statistics";
            case "audit" -> "reports.audit";
            default -> null;
        };

        Object uiPermissionsValue = getAttributes().get("uiPermissions");
        if (permissionKey != null && uiPermissionsValue instanceof Map<?, ?> uiPermissions) {
            Object pagesValue = uiPermissions.get("pages");
            if (pagesValue instanceof Map<?, ?> pages) {
                return !Boolean.TRUE.equals(pages.get("reports"))
                        || !Boolean.TRUE.equals(pages.get(permissionKey));
            }
        }
        return true;
    }

    private String poiLayer;

    public String getPoiLayer() {
        return poiLayer;
    }

    public void setPoiLayer(String poiLayer) {
        this.poiLayer = poiLayer;
    }

    private String totpKey;

    public String getTotpKey() {
        return totpKey;
    }

    public void setTotpKey(String totpKey) {
        this.totpKey = totpKey;
    }

    private boolean temporary;

    public boolean getTemporary() {
        return temporary;
    }

    public void setTemporary(boolean temporary) {
        this.temporary = temporary;
    }

    @QueryIgnore
    public String getPassword() {
        return null;
    }

    @QueryIgnore
    public void setPassword(String password) {
        if (password != null && !password.isEmpty()) {
            Hashing.HashingResult hashingResult = Hashing.createHash(password);
            hashedPassword = hashingResult.getHash();
            salt = hashingResult.getSalt();
        }
    }

    private String hashedPassword;

    @JsonIgnore
    @QueryIgnore
    public String getHashedPassword() {
        return hashedPassword;
    }

    @QueryIgnore
    public void setHashedPassword(String hashedPassword) {
        this.hashedPassword = hashedPassword;
    }

    private String salt;

    @JsonIgnore
    @QueryIgnore
    public String getSalt() {
        return salt;
    }

    @QueryIgnore
    public void setSalt(String salt) {
        this.salt = salt;
    }

    public boolean isPasswordValid(String password) {
        return Hashing.validatePassword(password, hashedPassword, salt);
    }

    public boolean compare(User other, String... exclusions) {
        if (!EqualsBuilder.reflectionEquals(this, other, "attributes", "hashedPassword", "salt")) {
            return false;
        }
        var thisAttributes = new HashMap<>(getAttributes());
        var otherAttributes = new HashMap<>(other.getAttributes());
        for (String exclusion : exclusions) {
            thisAttributes.remove(exclusion);
            otherAttributes.remove(exclusion);
        }
        return thisAttributes.equals(otherAttributes);
    }

}
