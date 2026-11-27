package com.example.travel.plan;

import com.example.travel.plan.TravelModels.Accommodation;
import com.example.travel.plan.TravelModels.Activity;
import com.example.travel.plan.TravelModels.DayPlan;
import com.example.travel.plan.TravelModels.TravelPlan;

import java.util.List;

/**
 * 行程费用汇总：门票餐饮（活动费用）+ 市内衔接交通 + 每晚住宿。
 *
 * <p>预算卡、导出 PDF/PNG、行程问答共用此口径，保证数字一致。
 * 前端 app.js 预算渲染使用同一口径。
 * <p>口径约定：
 * <ul>
 *     <li>transport：仅【活动之间衔接的市内交通】，不含大交通（机票高铁）</li>
 *     <li>food：类型匹配餐饮规则的活动</li>
 *     <li>tickets：非餐饮类活动默认归入门票/游玩</li>
 *     <li>lodging：酒店每晚单价累加，有住宿对象即计一晚 nights+1</li>
 * </ul>
 */
public final class PlanBudget {
    private PlanBudget() {}

    /**
     * 预算汇总
     * @param transport 活动间衔接市内交通
     * @param tickets 游玩门票/非餐活动费用
     * @param food 餐饮费用
     * @param lodging 住宿总费用
     * @param nights 住宿晚数
     */
    public record Summary(int transport, int tickets, int food, int lodging, int nights) {
        public int total() {
            return transport + tickets + food + lodging;
        }

        /**
         * 人均费用，四舍五入
         * @param travelers 出行人数
         * @return 人均预估
         */
        public int perPerson(int travelers) {
            if (travelers <= 0) {
                return total();
            }
            return (int) Math.round((double) total() / travelers);
        }

        @Override
        public String toString() {
            return "Summary{" +
                    "transport=" + transport +
                    ", tickets=" + tickets +
                    ", food=" + food +
                    ", lodging=" + lodging +
                    ", nights=" + nights +
                    ", total=" + total() +
                    '}';
        }
    }

    /**
     * 餐饮判定规则【唯一源】
     * 早餐/午餐/晚餐/餐饮/下午茶/夜宵/美食 都算餐饮
     * PDF导出、前端预算都复用这套规则，禁止手写相同正则
     */
    public static boolean isMeal(String type) {
        return type != null && type.matches(".*(餐|下午茶|夜宵|美食).*");
    }

    public static Summary of(TravelPlan plan) {
        if (plan == null || plan.days() == null) {
            return new Summary(0, 0, 0, 0, 0);
        }
        int transport = 0, tickets = 0, food = 0, lodging = 0, nights = 0;

        for (DayPlan day : plan.days()) {
            if (day == null) continue;
            List<Activity> activities = day.activities() == null ? List.of() : day.activities();
            for (Activity activity : activities) {
                if (activity == null) continue;

                // 活动之间衔接交通
                if (activity.transportFromPrevious() != null) {
                    Integer cost = activity.transportFromPrevious().estimatedCost();
                    transport += Math.max(0, nz(cost));
                }

                Integer actCost = activity.estimatedCost();
                int cost = Math.max(0, nz(actCost));
                if (isMeal(activity.type())) {
                    food += cost;
                } else {
                    tickets += cost;
                }
            }

            Accommodation acc = day.accommodation();
            if (acc != null) {
                nights++;
                lodging += Math.max(0, nz(acc.pricePerNight()));
            }
        }
        return new Summary(transport, tickets, food, lodging, nights);
    }

    /** null安全：Integer null → 0 */
    private static int nz(Integer v) {
        return v == null ? 0 : v;
    }
}
