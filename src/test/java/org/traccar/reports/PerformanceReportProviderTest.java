package org.traccar.reports;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.traccar.BaseTest;
import org.traccar.api.security.PermissionsService;
import org.traccar.config.Config;
import org.traccar.model.Device;
import org.traccar.model.Position;
import org.traccar.model.Server;
import org.traccar.reports.ai.LlmClient;
import org.traccar.reports.ai.PerformanceGapEstimator;
import org.traccar.reports.common.ReportUtils;
import org.traccar.reports.model.PerformanceReportItem;
import org.traccar.storage.Storage;
import org.traccar.storage.StorageException;

import java.text.DateFormat;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.TimeZone;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class PerformanceReportProviderTest extends BaseTest {

    private Storage storage;
    private Config config;
    private PermissionsService permissionsService;
    private ReportUtils reportUtils;
    private PerformanceReportProvider provider;

    private static final long HOUR = 3600 * 1000L;
    private static final long MINUTE = 60 * 1000L;

    @BeforeEach
    public void init() throws StorageException {
        storage = mock(Storage.class);
        config = mock(Config.class);
        permissionsService = mock(PermissionsService.class);
        reportUtils = mock(ReportUtils.class);
        // سرور بدون ویژگی خاص؛ همه آستانه‌ها به مقادیر پیش‌فرض کلیدها برمی‌گردند
        when(permissionsService.getServer()).thenReturn(new Server());
        provider = new PerformanceReportProvider(
                config, reportUtils, permissionsService, storage,
                new PerformanceGapEstimator(storage, new LlmClient.OllamaClient()));
    }

    private Date date(String time) throws ParseException {
        DateFormat dateFormat = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS");
        dateFormat.setTimeZone(TimeZone.getTimeZone("UTC"));
        return dateFormat.parse(time);
    }

    private Position position(String time, double speed, double totalDistance) throws ParseException {
        Position position = new Position();
        position.setId(1);
        position.setDeviceId(1);
        position.setTime(date(time));
        position.setFixTime(date(time));
        position.setValid(true);
        position.setSpeed(speed);
        position.set(Position.KEY_MOTION, speed > 0);
        position.set(Position.KEY_TOTAL_DISTANCE, totalDistance);
        return position;
    }

    private Device device() {
        Device device = new Device();
        device.setId(1);
        device.setName("test");
        device.setUniqueId("123456789012345678");
        return device;
    }

    /**
     * راه‌اندازی شبیه‌سازی ذخیره‌سازی: getObjectsStream درون بازه و getEdgePosition
     * برای موقعیت پیش از بازه (null به‌معنی نبود داده قبلی).
     */
    private void mockStorage(Position leading, Position... positions) throws StorageException {
        when(storage.getObjectsStream(eq(Position.class), any()))
                .thenReturn(Stream.of(positions));
        when(storage.getObject(eq(Position.class), any())).thenReturn(leading);
    }

    private PerformanceReportItem run(Date from, Date to) throws StorageException {
        return provider.getObjectsByDevices(List.of(device()), from, to).iterator().next();
    }

    @Test
    public void testMovingIdleStopNoDataClassification() throws Exception {
        /*
         * سناریو یک روز کامل (به وقت دیواری، همان فضای ذخیره‌سازی fixTime):
         *  ۰۰:۰۰–۰۱:۰۰ بدون داده (بدون فیک پیش از بازه؛ leading=null)
         *  ۰۱:۰۰–۰۳:۰۰ حرکت (گزارش هر ۳۰ دقیقه، سرعت ۳۰ گره)
         *  ۰۳:۰۰–۰۴:۰۰ درجا (گزارش می‌دهد ولی بی‌حرکت)
         *  ۰۴:۰۰–۰۵:۰۰ توقف (ignition=false)
         *  ۰۵:۰۰–۰۹:۰۰ بدون داده (شکاف ۴ ساعته، بزرگ‌تر از آستانه ۱ ساعت)
         *  ۰۹:۰۰–۱۰:۰۰ حرکت (گزارش هر ۳۰ دقیقه، سرعت ۴۰ گره)
         *  ۱۰:۰۰–۲۳:۵۹:۵۹.۹۹۹ بدون داده (بازه پایانی بلندتر از آستانه)
         */
        Position stopPosition = position("2026-12-17 04:00:00.000", 0, 72000);
        stopPosition.set(Position.KEY_IGNITION, false);

        mockStorage(
                null,
                position("2026-12-17 01:00:00.000", 30, 1000),
                position("2026-12-17 01:30:00.000", 30, 46000),
                position("2026-12-17 02:00:00.000", 30, 92000),
                position("2026-12-17 02:30:00.000", 30, 138000),
                position("2026-12-17 03:00:00.000", 0, 184000),
                stopPosition,
                position("2026-12-17 05:00:00.000", 0, 184000),
                position("2026-12-17 09:00:00.000", 40, 184000),
                position("2026-12-17 09:30:00.000", 40, 57000),
                position("2026-12-17 10:00:00.000", 0, 220000));

        Date from = date("2026-12-17 00:00:00.000");
        Date to = date("2026-12-17 23:59:59.999");

        PerformanceReportItem result = run(from, to);

        assertEquals(3 * HOUR, result.getMovingDuration());   // ۰۱–۰۳ و ۰۹–۱۰
        assertEquals(1 * HOUR, result.getIdleDuration());     // ۰۳–۰۴
        assertEquals(1 * HOUR, result.getStopDuration());     // ۰۴–۰۵
        // بدون داده: ۰۰–۰۱ + ۰۵–۰۹ + ۱۰–۲۳:۵۹:۵۹.۹۹۹
        assertEquals(1 * HOUR + 4 * HOUR + (14 * HOUR - 1), result.getNoDataDuration());
        assertEquals(4 * HOUR, result.getPowerOnDuration());  // حرکت + درجا

        // جمع هر چهار دسته باید دقیقاً برابر طول کل بازه باشد
        long total = result.getMovingDuration() + result.getIdleDuration()
                + result.getStopDuration() + result.getNoDataDuration();
        assertEquals(to.getTime() - from.getTime(), total);
    }

    @Test
    public void testIgnitionOffCountedAsStop() throws Exception {
        Position p1 = position("2026-12-17 04:00:00.000", 0, 1000);
        p1.set(Position.KEY_IGNITION, false);
        Position p2 = position("2026-12-17 05:00:00.000", 0, 1000);
        mockStorage(null, p1, p2);

        Date from = date("2026-12-17 04:00:00.000");
        Date to = date("2026-12-17 05:00:00.000");
        PerformanceReportItem result = run(from, to);
        assertEquals(HOUR, result.getStopDuration());
        assertEquals(0, result.getIdleDuration());
    }

    @Test
    public void testLeadingIntervalClassifiedFromPreRangeFix() throws Exception {
        /*
         * دستگاه کل شب گزارش می‌داده؛ آخرین موقعیت پیش از نیمه‌شب ۲۳:۵۹:۳۰ است و
         * اولین موقعیت امروز ۰۰:۰۰:۳۰ — فاصله ۶۰ ثانیه کمتر از آستانه است و
         * بازه ابتدایی باید با وضعیت همان موقعیت قبلی (درجا/حرکت) طبقه‌بندی شود،
         * نه «بدون داده».
         */
        Position leading = position("2026-12-16 23:59:30.000", 0, 500);
        mockStorage(
                leading,
                position("2026-12-17 00:00:30.000", 0, 500),
                position("2026-12-17 01:00:30.000", 0, 500));

        Date from = date("2026-12-17 00:00:00.000");
        Date to = date("2026-12-17 01:00:30.000");
        PerformanceReportItem result = run(from, to);

        assertEquals(0, result.getNoDataDuration());
        assertEquals(to.getTime() - from.getTime(), result.getIdleDuration());
    }

    @Test
    public void testTrailingIntervalNotNoDataWhenReporting() throws Exception {
        /*
         * «تا» همین حالا است و آخرین فیکس ۵ دقیقه پیش است — بازه پایانی باید با
         * وضعیت آخرین موقعیت طبقه‌بندی شود (درجا)، نه اینکه «بدون داده» شمرده شود.
         */
        mockStorage(
                null,
                position("2026-12-17 10:00:00.000", 0, 500));

        Date from = date("2026-12-17 10:00:00.000");
        Date to = date("2026-12-17 10:05:00.000");
        PerformanceReportItem result = run(from, to);
        assertEquals(0, result.getNoDataDuration());
        assertEquals(5 * MINUTE, result.getIdleDuration());
    }

    @Test
    public void testTrailingIntervalIsNoDataBeyondThreshold() throws Exception {
        mockStorage(
                null,
                position("2026-12-17 10:00:00.000", 0, 500));

        Date from = date("2026-12-17 10:00:00.000");
        Date to = date("2026-12-17 14:00:00.000");
        PerformanceReportItem result = run(from, to);
        assertEquals(4 * HOUR, result.getNoDataDuration());
        assertEquals(0, result.getIdleDuration());
    }

    @Test
    public void testMotionDetectedFromCurrentPositionSpeed() throws Exception {
        /*
         * دستگاه در میانه بازه شروع به حرکت می‌کند: سرعت موقعیت «فعلی» بالای
         * آستانه است ولی موقعیت قبلی صفر است — بازه باید «حرکت» شمرده شود.
         */
        mockStorage(
                null,
                position("2026-12-17 10:00:00.000", 0, 0),
                position("2026-12-17 10:10:00.000", 55, 9000));

        Date from = date("2026-12-17 10:00:00.000");
        Date to = date("2026-12-17 10:10:00.000");
        PerformanceReportItem result = run(from, to);
        assertEquals(10 * MINUTE, result.getMovingDuration());
        assertEquals(0, result.getIdleDuration());
    }

    @Test
    public void testDistanceFromOdometer() throws Exception {
        Position p1 = position("2026-12-17 01:00:00.000", 30, 1000);
        p1.set(Position.KEY_ODOMETER, 50000);
        Position p2 = position("2026-12-17 02:00:00.000", 30, 73000);
        p2.set(Position.KEY_ODOMETER, 51000);
        mockStorage(null, p1, p2);

        Date from = date("2026-12-17 01:00:00.000");
        Date to = date("2026-12-17 02:00:00.000");
        PerformanceReportItem result = run(from, to);
        assertEquals(1000, result.getDistance(), 10);
        assertEquals(HOUR, result.getMovingDuration());
    }
}
