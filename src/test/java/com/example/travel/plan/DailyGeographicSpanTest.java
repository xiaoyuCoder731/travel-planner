package com.example.travel.plan;

import com.example.travel.plan.TravelModels.Activity;
import com.example.travel.plan.TravelModels.DayPlan;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 单元测试：当日地理跨度检测——拦住"相邻每段都近、整体跨多区折返"的行程。 */
class DailyGeographicSpanTest {

    private static Activity act(String name, String lng, String lat) {
        return new Activity("09:00", "11:00", "poi-" + name, name, "",
                lng, lat, "景点游览", 0, "", "", null, null);
    }

    private static DayPlan day(Activity... acts) {
        return new DayPlan(1, LocalDate.now().toString(), "测试日", null,
                List.of(acts), 0, null);
    }

    @Test
    void sameCityClusterDoesNotViolate() {
        // 成都市区三个点：宽窄巷子 / 武侯祠 / 锦里，彼此 3-5 公里
        DayPlan d = day(
                act("宽窄巷子", "104.055", "30.669"),
                act("武侯祠", "104.048", "30.646"),
                act("锦里", "104.047", "30.643"));
        assertNull(OpenAiTravelService.dailyGeographicSpanViolation(d, 8000),
                "市区聚集的景点不应触发跨度超标");
    }

    @Test
    void crossDistrictRoundTripViolates() {
        // 复刻截图问题：邛崃天台山 → 都江堰 → 邛崃纪念馆 → 雅安蒙顶山
        DayPlan d = day(
                act("天台山红飘带酒店", "103.402", "30.312"),
                act("太平张醪糟都江堰总店", "103.621", "31.001"),
                act("红军长征邛崃纪念馆", "103.472", "30.427"),
                act("蒙顶山景区", "103.119", "30.079"));
        String violation = OpenAiTravelService.dailyGeographicSpanViolation(d, 8000);
        assertNotNull(violation, "跨邛崃/都江堰/雅安的行程必须触发跨度超标");
        assertTrue(violation.contains("公里"), "违规描述应给出最远两点的公里数");
        assertTrue(violation.contains("蒙顶山景区") || violation.contains("太平张醪糟"),
                "违规描述应点出最远的两站之一");
    }

    @Test
    void drivingThresholdAllowsWiderSpan() {
        // 成都市区 → 都江堰约 55 公里：公交(8km)超标，自驾(25km)同样超标；
        // 用更宽松的阈值验证阈值参数确实生效。
        DayPlan d = day(
                act("宽窄巷子", "104.055", "30.669"),
                act("都江堰景区", "103.621", "31.001"));
        assertNotNull(OpenAiTravelService.dailyGeographicSpanViolation(d, 8000));
        assertNull(OpenAiTravelService.dailyGeographicSpanViolation(d, 80_000),
                "放宽到 80 公里后不应再超标");
    }

    @Test
    void tooFewOrInvalidCoordinatesDoNotViolate() {
        assertNull(OpenAiTravelService.dailyGeographicSpanViolation(day(
                act("仅一个点", "104.055", "30.669")), 8000), "单点行程无从比较");
        assertNull(OpenAiTravelService.dailyGeographicSpanViolation(day(
                act("无坐标A", "", ""), act("无坐标B", null, null)), 8000),
                "坐标缺失时不应误报");
    }
}
