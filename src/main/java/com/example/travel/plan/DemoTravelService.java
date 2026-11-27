package com.example.travel.plan;

import com.example.travel.plan.TravelModels.*;
import com.example.travel.progress.ProgressHub;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import java.util.ArrayList;
import java.util.List;

/**
 * 演示模式的 AI 服务实现。完全离线，不调用任何外部 API，
 * 产出的行程结构与真实模式一致，但地点名称为占位文案。
 * 当 {@code app.ai.enabled=false}（默认）时被 Spring 装配。
 */
@Service
@ConditionalOnProperty(name="app.ai.enabled", havingValue="false", matchIfMissing=true)
public class DemoTravelService implements AiTravelService {
    private final ProgressHub progressHub;
    public DemoTravelService(ProgressHub progressHub) { this.progressHub = progressHub; }

    /** 按天数生成 N 天占位行程，费用按每人 300 元/天 × 同行人数估算。 */
    public TravelPlan generate(GenerateRequest r) {
        progressHub.stage(15, "演示模式：正在整理出行偏好");
        List<DayPlan> days = new ArrayList<>();
        String[] themes = {"城市初见", "人文深度", "自然与慢生活", "街巷寻味", "自由探索"};
        for (int i = 0; i < r.days(); i++) {
            progressHub.stage(20 + (int) (60.0 * (i + 1) / r.days()), "第 " + (i + 1) + " 天安排已生成");
            int daily = 300 * r.travelers();
            List<Activity> activities = List.of(
                    activity("09:00", "11:30", r.destination()+"代表性文化地标", "文化", daily/3, "先从城市历史与空间格局入手", "提前确认预约与开放时间"),
                    activity("12:00", "13:30", "当地风味街区", "美食", daily/4, "品尝当地饮食并留出休息时间", "优先选择明码标价的餐馆"),
                    activity("14:30", "17:00", r.destination()+"特色生活街区", "漫游", daily/4, "以较轻松的节奏观察本地生活", "根据天气调整室内外安排"),
                    activity("18:00", "20:00", "城市夜景与晚餐", "夜游", daily/6, "收束当天行程，避免频繁跨区", "结束后及时返回住宿地")
            );
            days.add(new DayPlan(i+1, r.startDate().plusDays(i).toString(), themes[i % themes.length], null, activities, daily, null));
        }
        return new TravelPlan(r.destination()+r.days()+"日"+r.pace()+"之旅", "围绕“"+String.join("、", r.interests()==null?List.of("城市体验"):r.interests())+"”安排的初版行程。当前为演示数据，接入模型后会生成更具体地点。", days, days.stream().mapToInt(DayPlan::dailyCost).sum(), List.of("出发前核验景点开放时间与票价", "天气变化时优先替换为室内活动", "预留一部分资金作为应急费用"), null);
    }
    private Activity activity(String start, String end, String name, String type, int cost, String reason, String tips) {
        return new Activity(start, end, "", name, "", "", "", type, cost, reason, tips, null, "");
    }
}