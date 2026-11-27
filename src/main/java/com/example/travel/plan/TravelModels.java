package com.example.travel.plan;

import jakarta.validation.constraints.*;
import java.time.LocalDate;
import java.util.List;

/**
 * 行程相关的所有 DTO（record）集中定义在此，便于跨模块引用。
 * 全部带 JSR-303 注解，Controller 通过 {@code @Valid} 触发校验。
 *
 * <p>契约约定：
 * <ul>
 * <li>集合字段：优先使用空集合 {@code []}，禁止 null 代表空；</li>
 * <li>金额字段：Integer，null = 未获取/未知；0 = 明确免费；</li>
 * <li>时间字符串格式：日期 yyyy-MM-dd；时刻 HH:mm</li>
 * </ul>
 */
public final class TravelModels {
    private TravelModels() {}

    /**
     * 新建行程的请求体。
     *
     * @param destination 目的地城市名，如 "成都"、"杭州"
     * @param startDate   出发日期（当天或未来）
     * @param days        旅行天数，1-10
     * @param travelers   同行人数，1-20
     * @param pace        节奏，固定可选：轻松 / 适中 / 充实
     * @param interests   旅行偏好（可多选）
     * @param arrivalTransport 到达交通方式
     * @param localTransport  市内交通偏好
     * @param requirements  补充需求（用户自由文本），会被 {@link com.example.travel.plan.OpenAiTravelService#parseRequirements} 翻译成硬规则
     * @param accommodationPref 住宿偏好：精品民宿 / 舒适型 / 经济型 / 高端型
     * @param budgetTier 预算档位：经济 / 舒适 / 品质
     */
    public record GenerateRequest(
            @NotBlank @Size(max = 60) String destination,
            @NotNull @FutureOrPresent LocalDate startDate,
            @Min(1) @Max(10) int days,
            @Min(1) @Max(20) int travelers,
            @NotBlank String pace,
            @Size(max = 10) List<String> interests,
            @NotBlank String arrivalTransport,
            @NotBlank String localTransport,
            @Size(max = 300) String requirements,
            @Size(max = 20) String accommodationPref,
            @Size(max = 10) String budgetTier
    ) {}

    /**
     * 站点间交通建议。费用来自高德路径规划：
     * {@code estimatedCost} 为预算采用的中间值；
     * {@code costMin}/{@code costMax} 是展示给用户的合理区间；
     * null = 未获取到价格；0 = 免费（步行等）。
     */
    public record TransportAdvice(
            String mode,
            String description,
            @Min(0) Integer distanceMeters,
            @Min(0) Integer durationMinutes,
            Integer estimatedCost,
            Integer costMin,
            Integer costMax
    ) {}

    /**
     * photoUrl 来自高德 POI 的实景图，可能为空；前端无图时降级为类型占位图。
     * startTime / endTime 格式：HH:mm
     */
    public record Activity(
            String startTime,
            String endTime,
            String poiId,
            String placeName,
            String address,
            String longitude,
            String latitude,
            String type,
            Integer estimatedCost,
            String reason,
            String tips,
            TransportAdvice transportFromPrevious,
            String photoUrl
    ) {}

    /** date 格式：yyyy-MM-dd */
    public record WeatherInfo(
            String date,
            String dayWeather,
            String nightWeather,
            String minTemperature,
            String maxTemperature,
            String wind,
            String advice
    ) {}

    /**
     * 每日行程。{@code accommodation} 为该日入住的酒店（按当天首个景点就近推荐），
     * 最后一天不安排住宿、为空；旧数据该字段可能为 null。
     * dailyCost：当日预估合计，null代表无统计。
     */
    public record DayPlan(
            @Min(1) int day,
            String date,
            String theme,
            WeatherInfo weather,
            List<Activity> activities,
            Integer dailyCost,
            Accommodation accommodation
    ) {}

    /**
     * 住宿推荐。来自高德住宿类 POI：
     * {@code rating} 为高德评分，
     * {@code pricePerNight} 为每晚参考房价（null=未获取，0=免费）；
     * {@code priceEstimated} 标记该房价是否为 AI 估算，
     * {@code note} 说明推荐理由与到当天首个景点的距离关系。
     */
    public record Accommodation(
            String poiId,
            String name,
            String address,
            String longitude,
            String latitude,
            String rating,
            Integer pricePerNight,
            boolean priceEstimated,
            String photoUrl,
            String note
    ) {}

    /**
     * accommodation 为 null 表示未推荐住宿（旧数据或未配置高德 Key）。
     * <strong>此字段仅用于兼容旧前端展示，不参与 PlanBudget 预算汇总；新版预算以 DayPlan.accommodation 为准。</strong>
     * <p>{@code estimatedTotalCost} 是模型给出的活动费用合计（不含住宿与市内交通），
     * 页面预算卡、导出与问答的费用统一由 {@link PlanBudget} 计算，避免多口径不一致。</p>
     */
    public record TravelPlan(
            String title,
            String summary,
            List<DayPlan> days,
            Integer estimatedTotalCost,
            List<String> notes,
            Accommodation accommodation
    ) {}

    /** 列表接口返回的摘要（不含完整行程）。 */
    public record PlanSummary(
            Long id,
            String title,
            String destination,
            String createdAt,
            boolean favourite
    ) {}

    /** 详情接口返回的完整结构：请求参数 + 行程 + 元信息。 */
    public record PlanDetail(
            Long id,
            GenerateRequest request,
            TravelPlan plan,
            String createdAt,
            boolean favourite
    ) {}

    /**
     * 根据反馈重新生成时的请求体。
     *
     * @param unsatisfiedDays 指定要替换的日期列表；为空时表示整体不满意（全量重新生成）。
     * @param unsatisfiedTypes 不满意的方面：景点 / 餐饮 / 交通 / 费用 / 时间
     * @param feedback         自由文本反馈
     * @param maxDistanceKm    用户指定的单日相邻活动最大直线距离（km），≥0
     * @param maxBudget        用户指定的单日费用上限（元），≥0
     * @param dayStartTime     每日行程最早开始时间，格式 HH:mm
     * @param dayEndTime       每日行程最晚结束时间，格式 HH:mm
     */
    public record RegenerateRequest(
            @Size(max = 10) List<Integer> unsatisfiedDays,
            @Size(max = 20) List<String> unsatisfiedTypes,
            @Size(max = 500) String feedback,
            @Min(0) Integer maxDistanceKm,
            @Min(0) Integer maxBudget,
            String dayStartTime,
            String dayEndTime
    ) {}
}
