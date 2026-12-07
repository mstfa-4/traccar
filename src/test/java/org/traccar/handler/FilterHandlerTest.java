package org.traccar.handler;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.traccar.BaseTest;
import org.traccar.config.Config;
import org.traccar.config.Keys;
import org.traccar.model.Device;
import org.traccar.model.Position;
import org.traccar.session.cache.CacheManager;

import java.util.Date;
import java.util.HashMap;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class FilterHandlerTest extends BaseTest {

    private FilterHandler passingHandler;
    private FilterHandler filteringHandler;

    @BeforeEach
    public void passingHandler() {
        var device = mock(Device.class);
        when(device.getAttributes()).thenReturn(new HashMap<>());
        var config = mock(Config.class);
        var cacheManager = mock(CacheManager.class);
        when(cacheManager.getConfig()).thenReturn(config);
        when(cacheManager.getObject(any(), anyLong())).thenReturn(device);
        passingHandler = new FilterHandler(cacheManager, null);
    }

    @BeforeEach
    public void filteringHandler() {
        var device = mock(Device.class);
        when(device.getAttributes()).thenReturn(new HashMap<>());
        var config = mock(Config.class);
        when(config.getString(Keys.FILTER_INVALID.getKey())).thenReturn("true");
        when(config.getString(Keys.FILTER_ZERO.getKey())).thenReturn("true");
        when(config.getString(Keys.FILTER_DUPLICATE.getKey())).thenReturn("true");
        when(config.getString(Keys.FILTER_APPROXIMATE.getKey())).thenReturn("true");
        when(config.getString(Keys.FILTER_STATIC.getKey())).thenReturn("true");
        when(config.getString(Keys.FILTER_DISTANCE.getKey())).thenReturn("10");
        when(config.getString(Keys.FILTER_MAX_SPEED.getKey())).thenReturn("500");
        when(config.getString(Keys.FILTER_SKIP_LIMIT.getKey())).thenReturn("10");
        when(config.getString(Keys.FILTER_SKIP_ATTRIBUTES.getKey())).thenReturn("alarm,result");
        var cacheManager = mock(CacheManager.class);
        when(cacheManager.getConfig()).thenReturn(config);
        when(cacheManager.getObject(any(), anyLong())).thenReturn(device);
        filteringHandler = new FilterHandler(cacheManager, null);
    }

    private Position createPosition(Date time, boolean valid, double speed) {
        Position position = new Position();
        position.setDeviceId(0);
        position.setTime(time);
        position.setValid(valid);
        position.setLatitude(10);
        position.setLongitude(10);
        position.setAltitude(10);
        position.setSpeed(speed);
        position.setCourse(10);
        return position;
    }

    @Test
    public void testFilter() {

        Position position = createPosition(new Date(), true, 10);

        assertFalse(filteringHandler.filter(position));
        assertFalse(passingHandler.filter(position));

        position = createPosition(new Date(Long.MAX_VALUE), true, 10);

        assertTrue(filteringHandler.filter(position));
        assertTrue(passingHandler.filter(position));

        position = createPosition(new Date(), false, 10);

        assertTrue(filteringHandler.filter(position));
        assertFalse(passingHandler.filter(position));

    }

    @Test
    public void testSkipAttributes() {

        Position position = createPosition(new Date(), true, 0);
        position.addAlarm(Position.ALARM_GENERAL);

        assertFalse(filteringHandler.filter(position));

    }

    @Test
    public void testDuplicateFilteringEnabledByDefault() {
        var device = mock(Device.class);
        when(device.getAttributes()).thenReturn(new HashMap<>());
        var config = mock(Config.class);
        var cacheManager = mock(CacheManager.class);
        when(cacheManager.getConfig()).thenReturn(config);
        when(cacheManager.getObject(any(), anyLong())).thenReturn(device);

        FilterHandler handler = new FilterHandler(cacheManager, null);
        Date fixTime = new Date(1_700_000_000_000L);
        Position previous = createPosition(fixTime, true, 12);
        when(cacheManager.getPosition(0)).thenReturn(previous);

        Position repeated = createPosition(fixTime, true, 12);
        assertTrue(handler.filter(repeated));
    }

    @Test
    public void testStationaryDeviceWithNewFixTimeIsRetained() {
        var device = mock(Device.class);
        when(device.getAttributes()).thenReturn(new HashMap<>());
        var config = mock(Config.class);
        when(config.getString(Keys.FILTER_STATIC.getKey())).thenReturn("true");
        when(config.getString(Keys.FILTER_DISTANCE.getKey())).thenReturn("10");
        when(config.getString(Keys.FILTER_MIN_PERIOD.getKey())).thenReturn("120");
        var cacheManager = mock(CacheManager.class);
        when(cacheManager.getConfig()).thenReturn(config);
        when(cacheManager.getObject(any(), anyLong())).thenReturn(device);

        Date previousFixTime = new Date(1_700_000_000_000L);
        Position previous = createPosition(previousFixTime, true, 0);
        previous.setServerTime(new Date(1_700_000_000_000L));
        when(cacheManager.getPosition(0)).thenReturn(previous);

        Position nextFix = createPosition(new Date(previousFixTime.getTime() + 30_000L), true, 0);
        nextFix.setServerTime(new Date(1_700_000_030_000L));

        FilterHandler handler = new FilterHandler(cacheManager, null);
        assertFalse(handler.filter(nextFix));
    }

    @Test
    public void testUnchangedRepeatedFixIsSuppressedWithinInterval() {
        var device = mock(Device.class);
        when(device.getAttributes()).thenReturn(new HashMap<>());
        var config = mock(Config.class);
        when(config.getString(Keys.FILTER_STATIC.getKey())).thenReturn("true");
        var cacheManager = mock(CacheManager.class);
        when(cacheManager.getConfig()).thenReturn(config);
        when(cacheManager.getObject(any(), anyLong())).thenReturn(device);

        Date fixTime = new Date(1_700_000_000_000L);
        Position previous = createPosition(fixTime, true, 0);
        previous.setServerTime(new Date(1_700_000_000_000L));
        when(cacheManager.getPosition(0)).thenReturn(previous);

        Position repeated = createPosition(fixTime, true, 0);
        repeated.setServerTime(new Date(1_700_000_030_000L));

        FilterHandler handler = new FilterHandler(cacheManager, null);
        assertTrue(handler.filter(repeated));
    }

    @Test
    public void testUnchangedRepeatedFixIsStoredAfterDuplicateInterval() {
        var device = mock(Device.class);
        when(device.getAttributes()).thenReturn(new HashMap<>());
        var config = mock(Config.class);
        when(config.getString(Keys.FILTER_STATIC.getKey())).thenReturn("true");
        var cacheManager = mock(CacheManager.class);
        when(cacheManager.getConfig()).thenReturn(config);
        when(cacheManager.getObject(any(), anyLong())).thenReturn(device);

        Date fixTime = new Date(1_700_000_000_000L);
        Position previous = createPosition(fixTime, true, 0);
        previous.setServerTime(new Date(1_700_000_000_000L));
        when(cacheManager.getPosition(0)).thenReturn(previous);

        Position repeated = createPosition(fixTime, true, 0);
        repeated.setServerTime(new Date(1_700_000_060_000L));

        FilterHandler handler = new FilterHandler(cacheManager, null);
        assertFalse(handler.filter(repeated));
    }

    @Test
    public void testDuplicateWithChangedCoordinatesIsRetained() {
        var device = mock(Device.class);
        when(device.getAttributes()).thenReturn(new HashMap<>());
        var config = mock(Config.class);
        var cacheManager = mock(CacheManager.class);
        when(cacheManager.getConfig()).thenReturn(config);
        when(cacheManager.getObject(any(), anyLong())).thenReturn(device);

        FilterHandler handler = new FilterHandler(cacheManager, null);
        Date fixTime = new Date(1_700_000_000_000L);
        Position previous = createPosition(fixTime, true, 12);
        when(cacheManager.getPosition(0)).thenReturn(previous);

        Position changed = createPosition(fixTime, true, 12);
        changed.setLatitude(10.1);
        assertFalse(handler.filter(changed));
    }

    @Test
    public void testDuplicateWithChangedAttributeIsRetained() {
        var device = mock(Device.class);
        when(device.getAttributes()).thenReturn(new HashMap<>());
        var config = mock(Config.class);
        var cacheManager = mock(CacheManager.class);
        when(cacheManager.getConfig()).thenReturn(config);
        when(cacheManager.getObject(any(), anyLong())).thenReturn(device);

        FilterHandler handler = new FilterHandler(cacheManager, null);
        Date fixTime = new Date(1_700_000_000_000L);
        Position previous = createPosition(fixTime, true, 12);
        previous.addAttribute("batteryLevel", 70);
        when(cacheManager.getPosition(0)).thenReturn(previous);

        Position repeated = createPosition(fixTime, true, 12);
        repeated.addAttribute("batteryLevel", 69);
        assertFalse(handler.filter(repeated));
    }

    @Test
    public void testDuplicateWithNewAttributeIsRetained() {
        var device = mock(Device.class);
        when(device.getAttributes()).thenReturn(new HashMap<>());
        var config = mock(Config.class);
        var cacheManager = mock(CacheManager.class);
        when(cacheManager.getConfig()).thenReturn(config);
        when(cacheManager.getObject(any(), anyLong())).thenReturn(device);

        FilterHandler handler = new FilterHandler(cacheManager, null);
        Date fixTime = new Date(1_700_000_000_000L);
        Position previous = createPosition(fixTime, true, 12);
        when(cacheManager.getPosition(0)).thenReturn(previous);

        Position repeated = createPosition(fixTime, true, 12);
        repeated.addAttribute("batteryLevel", 87);
        assertFalse(handler.filter(repeated));
    }

}
