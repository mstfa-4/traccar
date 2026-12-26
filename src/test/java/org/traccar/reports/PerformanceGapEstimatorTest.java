package org.traccar.reports;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.traccar.BaseTest;
import org.traccar.api.security.PermissionsService;
import org.traccar.config.Config;
import org.traccar.model.Device;
import org.traccar.model.Group;
import org.traccar.model.Position;
import org.traccar.model.Server;
import org.traccar.reports.ai.GapEstimate;
import org.traccar.reports.ai.LlmClient;
import org.traccar.reports.ai.NoDataGap;
import org.traccar.reports.ai.PerformanceAiSettings;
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
import java.util.Map;
import java.util.TimeZone;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class PerformanceGapEstimatorTest extends BaseTest {

    private static final long HOUR = 3600 * 1000L;

    private Storage storage;
    private Config config;
    private PermissionsService permissionsService;
    private ReportUtils reportUtils;
    private PerformanceReportProvider provider;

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
     * کلاینت زبانی ساختگی: پاسخ JSON از پیش تعیین‌شده یا خطای شبیه‌سازی‌شده.
     */
    private static class FakeLlmClient implements LlmClient {
        private final String answer;
        private final boolean fail;

        FakeLlmClient(String answer) {
            this.answer = answer;
            this.fail = false;
        }

        FakeLlmClient() {
            this.answer = null;
            this.fail = true;
        }

        @Override
        public String complete(PerformanceAiSettings settings, String systemPrompt, String userPrompt)
                throws LlmException {
            if (fail) {
                throw new LlmException("simulated failure");
            }
            return answer;
        }

        @Override
        public List<String> listModels(String baseUrl, int timeoutSeconds)
                throws LlmException {
            if (fail) {
                throw new LlmException("simulated failure");
            }
            return List.of();
        }
    }

    private PerformanceGapEstimator estimatorWith(LlmClient client) {
        return new PerformanceGapEstimator(storage, client);
    }

    @BeforeEach
    public void init() throws StorageException {
        storage = mock(Storage.class);
        config = mock(Config.class);
        permissionsService = mock(PermissionsService.class);
        reportUtils = mock(ReportUtils.class);
        when(permissionsService.getServer()).thenReturn(new Server());
        provider = new PerformanceReportProvider(
                config, reportUtils, permissionsService, storage,
                new PerformanceGapEstimator(storage, new LlmClient.OllamaClient()));
    }

    // ------------------------------------------------------------------
    // Estimator unit tests
    // ------------------------------------------------------------------

    @Test
    public void testSplitDurationSumsExactly() {
        long[] split = PerformanceGapEstimator.splitDuration(3 * HOUR, new double[] {0.4, 0.25, 0.35});
        assertEquals(3 * HOUR, split[0] + split[1] + split[2]);
        assertEquals(Math.round(3 * HOUR * 0.4), split[0]);
    }

    @Test
    public void testParseOpinionsWithFencedAnswer() {
        PerformanceGapEstimator estimator = estimatorWith(
                new FakeLlmClient("```json\n{\"gaps\":[{\"id\":0,\"moving\":50,\"idle\":10,\"stop\":40,"
                        + "\"confidence\":80}]}\n```"));
        Map<Integer, ?> opinions = estimator.parseOpinions("```json\n{\"gaps\":[{\"id\":0,\"moving\":50,"
                + "\"idle\":10,\"stop\":40,\"confidence\":80}]}\n```", 1);
        assertEquals(1, opinions.size());
    }

    @Test
    public void testStatisticalEstimateSumsToGapAndStopsWhenBothEdgesStop() throws Exception {
        // دستگاه هر روز ساعت ۱۰ تا ۱۳ در حالت توقف بوده است؛ گپ ۱۰ تا ۱۳ با
        // توقف در دو سر باید عمدتاً «توقف» تخمین بگذارد.
        when(storage.getObjectsStream(eq(Position.class), any())).thenReturn(Stream.of(
                position("2026-12-16 10:00:00.000", 0, 0),
                position("2026-12-16 13:00:00.000", 0, 0),
                position("2026-12-16 14:00:00.000", 0, 0)));

        var input = new PerformanceGapEstimator.DeviceGapInput(
                1, "test",
                List.of(new NoDataGap(date("2026-12-17 10:00:00.000").getTime(),
                        date("2026-12-17 13:00:00.000").getTime(),
                        NoDataGap.STATE_STOP, NoDataGap.STATE_STOP)),
                HOUR, 0.01, 50);
        Date reportFrom = date("2026-12-17 00:00:00.000");

        // استراتژی آماری: بدون مدل زبانی
        Server server = new Server();
        server.set("report.performance.ai.enable", true);
        server.set("report.performance.ai.strategy", "statistical");
        PerformanceAiSettings settings = PerformanceAiSettings.from(config, server);

        // تاریخچه‌ی شبیه‌سازی‌شده: موقعیت‌های ۱۶ دسامبر همگی ignition=false هستند؟
        // نه — در این تست پروفایل از همان استریم ساخته می‌شود (idle) و بوستِ
        // «توقف در دو سر» سهم توقف را بالا می‌برد.
        List<GapEstimate> estimates = estimatorWith(null)
                .estimate(List.of(input), reportFrom, settings).get(1L);
        assertEquals(1, estimates.size());
        GapEstimate estimate = estimates.get(0);
        assertEquals(3 * HOUR, estimate.getMovingDuration()
                + estimate.getIdleDuration() + estimate.getStopDuration());
        assertEquals(GapEstimate.SOURCE_STATISTICAL, estimate.getSource());
        assertTrue(estimate.getStopDuration() > 0, "stop should be boosted when both edges are stop");
    }

    @Test
    public void testLlmFailureFallsBackToStatistics() throws Exception {
        when(storage.getObjectsStream(eq(Position.class), any())).thenReturn(Stream.of(
                position("2026-12-16 09:00:00.000", 0, 0),
                position("2026-12-16 12:00:00.000", 0, 0)));

        var input = new PerformanceGapEstimator.DeviceGapInput(
                1, "test",
                List.of(new NoDataGap(date("2026-12-17 09:00:00.000").getTime(),
                        date("2026-12-17 12:00:00.000").getTime(),
                        NoDataGap.STATE_IDLE, NoDataGap.STATE_IDLE)),
                HOUR, 0.01, 50);
        Date reportFrom = date("2026-12-17 00:00:00.000");

        Server server = new Server();
        server.set("report.performance.ai.enable", true);
        PerformanceAiSettings settings = PerformanceAiSettings.from(config, server);

        List<GapEstimate> estimates = estimatorWith(new FakeLlmClient())
                .estimate(List.of(input), reportFrom, settings).get(1L);
        assertEquals(1, estimates.size());
        // بدون پاسخ مدل، همان پیش‌نویس آماری با کمی کاهش اطمینان برمی‌گردد
        assertEquals(GapEstimate.SOURCE_STATISTICAL, estimates.get(0).getSource());
        assertEquals(3 * HOUR, estimates.get(0).getMovingDuration()
                + estimates.get(0).getIdleDuration() + estimates.get(0).getStopDuration());
    }

    @Test
    public void testHybridMergeBlendsStatisticalAndLlm() throws Exception {
        when(storage.getObjectsStream(eq(Position.class), any())).thenReturn(Stream.of(
                position("2026-12-16 09:00:00.000", 0, 0),
                position("2026-12-16 12:00:00.000", 0, 0)));

        var input = new PerformanceGapEstimator.DeviceGapInput(
                1, "test",
                List.of(new NoDataGap(date("2026-12-17 09:00:00.000").getTime(),
                        date("2026-12-17 12:00:00.000").getTime(),
                        NoDataGap.STATE_IDLE, NoDataGap.STATE_IDLE)),
                HOUR, 0.01, 50);
        Date reportFrom = date("2026-12-17 00:00:00.000");

        Server server = new Server();
        server.set("report.performance.ai.enable", true);
        server.set("report.performance.ai.strategy", "hybrid");
        PerformanceAiSettings settings = PerformanceAiSettings.from(config, server);

        // مدل می‌گوید: ۱۰۰٪ حرکت با اطمینان ۹۰٪؛ آمار می‌گوید تقریباً همه درجا.
        // نتیجه هیبرید باید بین این دو باشد.
        LlmClient fakeClient = new FakeLlmClient(
                "{\"gaps\":[{\"id\":0,\"moving\":100,\"idle\":0,\"stop\":0,\"confidence\":90}]}");
        List<GapEstimate> estimates = estimatorWith(fakeClient)
                .estimate(List.of(input), reportFrom, settings).get(1L);
        GapEstimate estimate = estimates.get(0);
        assertEquals(GapEstimate.SOURCE_HYBRID, estimate.getSource());
        long totalMs = estimate.getMovingDuration() + estimate.getIdleDuration()
                + estimate.getStopDuration();
        assertEquals(3 * HOUR, totalMs, "estimate must sum to the exact gap duration");
        double llmMovingShare = estimate.getMovingDuration() / (double) totalMs;
        assertTrue(llmMovingShare > 0.3 && llmMovingShare < 1.0,
                "hybrid blend must sit between the statistical and the model answer");
        assertTrue(estimate.getConfidence() > 0 && estimate.getConfidence() < 1);
    }

    // ------------------------------------------------------------------
    // Provider-level test of the analytical mode
    // ------------------------------------------------------------------

    @Test
    public void testProviderAnalyticalModeCoversNoData() throws Exception {
        /*
         * سناریو: ۰۵:۰۰–۰۹:۰۰ گپ بدون داده (بزرگ‌تر از آستانه) + بازه پایانی
         * بلند. حالت تحلیلی باید کل زمان بدون داده را بین حرکت/درجا/توقف
         * پخش کند، جمع چهار ستون همچنان برابر طول بازه بماند و ستون‌های
         * تخمین پر شوند.
         */
        Position stopPosition = position("2026-12-17 04:00:00.000", 0, 72000);
        stopPosition.set(Position.KEY_IGNITION, false);

        when(storage.getObjects(eq(Device.class), any())).thenReturn(List.of(device()));
        when(storage.getObjects(eq(Group.class), any())).thenReturn(List.of());
        // استریم باید در هر فراخوانی تازه ساخته شود (حالت واقعی + تحلیلی +
        // پنجره‌ی تاریخچه هر بار استریم جداگانه می‌خواهند)
        when(storage.getObjectsStream(eq(Position.class), any())).thenAnswer(invocation -> Stream.of(
                position("2026-12-17 01:00:00.000", 30, 1000),
                position("2026-12-17 03:00:00.000", 30, 92000),
                stopPosition,
                position("2026-12-17 05:00:00.000", 0, 184000),
                position("2026-12-17 09:00:00.000", 40, 184000),
                position("2026-12-17 10:00:00.000", 0, 220000)));
        when(storage.getObject(eq(Position.class), any())).thenReturn(null);

        Server server = new Server();
        server.set("report.performance.ai.enable", true);
        server.set("report.performance.ai.strategy", "statistical");
        server.set("report.performance.ai.historyDays", 1);
        when(permissionsService.getServer()).thenReturn(server);

        PerformanceReportProvider analyticProvider = new PerformanceReportProvider(
                config, reportUtils, permissionsService, storage,
                new PerformanceGapEstimator(storage, new LlmClient.OllamaClient()));

        Date from = date("2026-12-17 00:00:00.000");
        Date to = date("2026-12-17 12:00:00.000");

        PerformanceReportItem real = analyticProvider
                .getObjects(1, List.of(1L), List.of(), from, to, false).iterator().next();
        PerformanceReportItem analytical = analyticProvider
                .getObjects(1, List.of(1L), List.of(), from, to, true).iterator().next();

        assertFalse(real.getEstimated());
        assertTrue(real.getNoDataDuration() > 0);

        assertTrue(analytical.getEstimated());
        assertEquals(0, analytical.getNoDataDuration());
        assertEquals(real.getNoDataDuration(), analytical.getEstimatedNoDataDuration());
        assertTrue(analytical.getEstimatedNoDataDuration() > 0);
        assertTrue(analytical.getEstimateConfidence() > 0 && analytical.getEstimateConfidence() <= 1);

        long total = analytical.getMovingDuration() + analytical.getIdleDuration()
                + analytical.getStopDuration() + analytical.getNoDataDuration();
        assertEquals(to.getTime() - from.getTime(), total,
                "four categories must still add up to the whole range");
    }

}
