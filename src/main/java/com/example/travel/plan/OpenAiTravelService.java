package com.example.travel.plan;

import com.example.travel.map.AmapService;
import com.example.travel.map.AmapService.Poi;
import com.example.travel.weather.QWeatherService;
import com.example.travel.weather.QWeatherService.Forecast;
import com.example.travel.plan.TravelModels.*;
import com.example.travel.progress.ProgressHub;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import java.time.Duration;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeoutException;

/**
 * 真实 AI 模式的旅行规划核心服务。
 *
 * <p>逐日调用配置的大模型接口（base-url + api-key + model，均可在 application.yml 中覆盖），
 * 结合高德 POI 候选池与和风天气预报，拼接出一份符合用户偏好与物理空间约束的行程。
 * 当 {@code app.ai.enabled=true} 时被 Spring 装配，与 {@link DemoTravelService} 互斥。</p>
 *
 * <h3>处理流程</h3>
 * <ol>
 *   <li>并发拉取美食关键词、天气预报（CompletableFuture）；</li>
 *   <li>用高德 API 搜索景点/餐饮候选 POI 池；</li>
 *   <li>按 regenerate 反馈情况选择全量、部分或逐日生成路径；</li>
 *   <li>解析 AI 返回 JSON，校验完整性，失败时用 demo 兜底。</li>
 * </ol>
 */
@Service
@ConditionalOnProperty(name="app.ai.enabled", havingValue="true")
public class OpenAiTravelService implements AiTravelService {
    private static final Logger log = LoggerFactory.getLogger(OpenAiTravelService.class);
    private final WebClient client;
    private final ObjectMapper mapper;
    private final String model;
    private final AmapService amap;
    private final QWeatherService weather;
    private final int timeoutSeconds;
    private final ProgressHub progressHub;
    /** 按目的地缓存高德美食标签的关键词集合，避免每次生成都重搜。 */
    private final Map<String, List<String>> foodKeywordCache = new ConcurrentHashMap<>();
    public OpenAiTravelService(WebClient.Builder builder, ObjectMapper mapper,
        @Value("${app.ai.base-url}") String baseUrl, @Value("${app.ai.api-key}") String apiKey,
        @Value("${app.ai.model}") String model, @Value("${app.ai.timeout-seconds:120}") int timeoutSeconds,
        AmapService amap, QWeatherService weather, ProgressHub progressHub) {
        this.client = builder.baseUrl(baseUrl).defaultHeader("Authorization", "Bearer " + apiKey).build();
        this.mapper = mapper; this.model = model; this.timeoutSeconds = timeoutSeconds; this.amap = amap; this.weather = weather;
        this.progressHub = progressHub;
    }
    public TravelPlan generate(GenerateRequest request) {
        return regenerate(request, null, null);
    }

    @Override
    public TravelPlan regenerate(GenerateRequest request, TravelPlan existing, RegenerateRequest feedback) {
        try {
            progressHub.stage(8, "正在匹配真实地点与天气");
            CompletableFuture<List<String>> foodFuture = CompletableFuture.supplyAsync(
                    () -> discoverFoodKeywords(request.destination()));
            CompletableFuture<List<Forecast>> weatherFuture = CompletableFuture.supplyAsync(() -> {
                try { return weather.forecasts(request.destination()); }
                catch (Exception e) { log.warn("天气获取失败，跳过：{}", e.getMessage()); return List.of(); }
            });
            List<String> foodKeywords = foodFuture.join();
            List<Poi> candidates = supplementWantedPlaces(request,
                    amap.candidates(request.destination(), foodKeywords, request.interests()));
            List<Forecast> forecasts = weatherFuture.join();
            progressHub.stage(20, "地点与天气数据已就绪，开始逐日规划");
            log.info("[Regenerate] dest={} days={} unsatisfiedDays={} feedback='{}' existingDays={} candidates={}",
                    request.destination(), request.days(),
                    feedback == null ? null : feedback.unsatisfiedDays(),
                    feedback == null ? "" : feedback.feedback(),
                    existing == null ? 0 : existing.days().size(), candidates.size());
            TravelPlan plan;
            if (feedback != null && existing != null && feedback.unsatisfiedDays() != null && !feedback.unsatisfiedDays().isEmpty()) {
                plan = generatePartialRegenerate(request, existing, feedback, candidates, forecasts, foodKeywords);
            } else if (feedback != null && existing != null) {
                plan = generateFullRegenerate(request, existing, feedback, candidates, forecasts, foodKeywords);
            } else {
                plan = generateDayByDay(request, candidates, forecasts, foodKeywords, null);
            }
            Set<String> excludeIds = null;
            Integer customDistanceLimitKm = feedback != null ? feedback.maxDistanceKm() : null;
            if (existing != null) {
                excludeIds = new HashSet<>();
                for (DayPlan d : existing.days())
                    for (Activity a : d.activities())
                        if (a.poiId() != null && !a.poiId().isBlank()) excludeIds.add(a.poiId());
            }
            logPlanStep("partial/full regenerate 后", plan);
            progressHub.stage(78, "正在核对逐日结构");
            plan = normalizePlanStructure(plan, candidates, request);
            logPlanStep("normalizePlanStructure 后", plan);
            progressHub.stage(84, "正在核算费用与交通路线");
            plan = enrichPlan(plan, request, candidates, forecasts, excludeIds, customDistanceLimitKm);
            logPlanStep("enrichPlan 最终", plan);
            progressHub.stage(94, "攻略数据已就绪");
            return plan;
        } catch (WebClientResponseException e) {
            throw new IllegalStateException(apiError(e), e);
        } catch (Exception e) {
            if (isTimeout(e)) {
                throw new IllegalStateException("大模型响应超时，请稍后重试，或减少旅行天数后再次生成", e);
            }
            throw new IllegalStateException("AI 生成失败：" + e.getMessage(), e);
        }
    }
    private TravelPlan parsePlan(String content) {
        try {
            return mapper.readValue(cleanJson(content), TravelPlan.class);
        } catch (JsonProcessingException ignored) {
            return null;
        }
    }
    private void logPlanStep(String label, TravelPlan plan) {
        if (plan == null || plan.days() == null) return;
        for (DayPlan d : plan.days()) {
            List<String> names = new ArrayList<>();
            for (Activity a : d.activities()) names.add(a.type() + ":" + a.placeName());
            log.info("[RegenerateTrace] {} D{} activities={}", label, d.day(), names);
        }
    }
    private boolean hasExpectedDays(TravelPlan plan, int expectedDays) {
        return plan != null && plan.days() != null && plan.days().size() == expectedDays
                && plan.days().stream().allMatch(day -> hasCompleteDailyStructure(day.activities()));
    }
    /**
     * 一天的结构校验：轻松/适中 5 项（早餐、景点、午餐、景点、晚餐），
     * 充实 6 项（早餐、景点、午餐、景点、景点、晚餐）。要求首尾是餐、不连续吃饭、三餐各异。
     */
    private boolean hasCompleteDailyStructure(List<Activity> activities) {
        if (activities == null) return false;
        int size = activities.size();
        if (size != 5 && size != 6) return false;
        for (int i = 0; i < size; i++) {
            boolean meal = isMeal(activities.get(i));
            boolean edge = i == 0 || i == size - 1;
            if (edge && !meal) return false;
            if (i > 0 && meal && isMeal(activities.get(i - 1))) return false;
            if (!edge && meal && i != 2) return false;
        }
        long distinctMeals = activities.stream().filter(this::isMeal).map(Activity::poiId).distinct().count();
        return distinctMeals == 3;
    }

    /** 每天的环节数：充实 6 项（3 个景点），轻松/适中 5 项（2 个景点）。 */
    private int dailySlots(String pace) {
        return "充实".equals(pace) ? 6 : 5;
    }

    /** 从偏好 JSON 里读出节奏（生成每日行程时用于决定环节数）。 */
    private String readPace(String preferencesJson) {
        try {
            return mapper.readTree(preferencesJson).path("pace").asText("适中");
        } catch (Exception e) {
            return "适中";
        }
    }

    /** 按节奏给出每日环节的结构要求，写进提示词，保证三种节奏产出明显不同的攻略。 */
    private String dailySlotRule(String pace) {
        String p = pace == null ? "适中" : pace.trim();
        if ("轻松".equals(p)) {
            return "activities数组长度必须恰好为5，并按顺序安排：08:00早餐、09:30景点、12:00午餐、14:30景点、18:00晚餐。"
                    + "轻松节奏：每天只安排2个景点，两个景点必须在同一片区（步行或15分钟车程内），每个景点停留不少于2小时，宁可少看也不要赶路，不安排夜游；"
                    + "午餐和晚餐都选景点步行可达的门店。";
        }
        if ("充实".equals(p)) {
            return "activities数组长度必须恰好为6，并按顺序安排：08:00早餐、09:30景点、12:00午餐、14:00景点、16:00景点、18:00晚餐。"
                    + "充实节奏：每天安排3个景点，三个景点必须连成一条不折返的顺路线（上午、下午、傍晚依次推进），晚餐选在最后一个景点附近，"
                    + "并在tips里提示一句可选的夜游去处。";
        }
        return "activities数组长度必须恰好为5，并按顺序安排：08:00早餐、09:30景点、12:00午餐、14:00景点、18:00晚餐。"
                + "适中节奏：每天2个景点、3餐，步行与公交结合，景点之间距离控制在同区或相邻区。";
    }

    /** 把住宿偏好、预算档位翻译成可执行的行程规则（和节奏一起写进提示词）。 */
    private String preferenceRule(String accommodationPref, String budgetTier) {
        String stay = switch (accommodationPref == null ? "" : accommodationPref) {
            case "精品民宿" -> "住宿偏好=精品民宿：优先安排老城、古镇、景区周边的步行街区、在地小店与人文体验，景点集中在住处3公里内，避免搬行李。";
            case "经济型" -> "住宿偏好=经济型：以免费或低价目的地为主，景点集中少跨区，减少交通支出。";
            case "高端型" -> "住宿偏好=高端型：可安排高品质景区、观景位、口碑餐厅与轻奢体验，景点之间允许打车。";
            default -> "住宿偏好=舒适型：兼顾体验与性价比，优先住处3公里内的成熟景点与本地口碑餐馆。";
        };
        String budget = switch (budgetTier == null ? "" : budgetTier) {
            case "经济" -> "预算档位=经济：三餐人均15-50元（面馆、豆花饭、小吃、夜市），景点优先免费或40元以内，市内以步行+公交为主，不安排打车和高消费体验。";
            case "品质" -> "预算档位=品质：三餐人均120-300元（当地口碑餐厅的招牌菜），景点选有讲解或体验价值的付费景区，允许打车与特色体验。";
            default -> "预算档位=舒适：三餐人均50-120元，景点门票以40-120元为主，交通以公交为主、必要路段可打车。";
        };
        return stay + "\n" + budget;
    }

    /** 把旅行偏好翻译成可执行的行程规则，和住宿/预算规则一起写进提示词。 */
    private String interestRule(List<String> interests) {
        List<String> rules = new ArrayList<>();
        if (interests == null || interests.isEmpty()) {
            return "兴趣=无特别偏好：综合安排最有代表性的本地去处。";
        }
        for (String interest : interests) {
            switch (interest == null ? "" : interest) {
                case "历史人文" -> rules.add("历史人文：优先安排博物馆、纪念馆、古镇、名人故居等文化类候选地点，reason里点出历史背景与文化看点。");
                case "自然风光" -> rules.add("自然风光：优先公园、湖泊、江畔、山野、湿地等自然类候选地点，多安排户外漫游与观景时间。");
                case "当地美食" -> rules.add("当地美食：三餐优先选本地特色菜、老字号和美食街区门店（matchedKeyword与美食相关的优先），景点可安排在美食街区附近。");
                case "亲子体验" -> rules.add("亲子体验：优先游乐园、动物园、科技馆、海洋馆等亲子友好的候选地点，tips里提示儿童注意事项。");
                case "摄影漫步" -> rules.add("摄影漫步：优先观景台、特色街区、创意园区等适合拍照漫步的候选地点，tips里给一条拍摄建议。");
                default -> rules.add("兴趣=" + interest + "：优先与该兴趣匹配的候选地点。");
            }
        }
        return String.join("；", rules);
    }

    /** 补充需求解析结果：翻译出的硬规则 + 后端可校验的数值约束（0 表示无）+ 用户点名想去的地点。 */
    private record RequirementSpec(List<String> rules, int dailyBudgetCap, int maxLegMeters, List<String> wantedPlaces) {}

    /** 把"补充需求"里的常见诉求翻译成硬规则：少走路/亲子/安静/预算上限/晚出发/出片/美食/点名地点。 */
    private RequirementSpec parseRequirements(String requirements, GenerateRequest request) {
        String text = requirements == null ? "" : requirements.trim();
        if (text.isEmpty()) return new RequirementSpec(List.of(), 0, 0, List.of());
        List<String> rules = new ArrayList<>();
        int budgetCap = 0;
        int maxLeg = 0;
        if (text.matches(".*(少走路|不想走|走太多|走路太多|带父母|父母|爸妈|爸爸|妈妈|带老人|老人|父亲|母亲|腿脚|孕妇|行动不便|不想累|体力).*")) {
            rules.add("全程少走路：相邻两个活动之间的直线距离尽量不超过1.5公里，同一天的两个景点必须安排在同一片区，"
                    + "午餐晚餐选在上一个地点步行可达的门店，同价位候选里优先选离上一站最近的。");
            maxLeg = 2000;
        }
        if (text.matches(".*(带小孩|孩子|儿童|宝宝|亲子|娃|小朋友).*")) {
            rules.add("亲子出行：优先乐园、动物园、科技馆、公园等亲子友好的候选地点，节奏放缓，tips里提示休息与安全。");
        }
        if (text.matches(".*(安静|休闲|放松|人少|清静|不想挤|避开人潮|慢节奏).*")) {
            rules.add("安静休闲：优先公园、江畔、湖滨、园林、展馆类安静候选地点，避开拥挤的商业街和排队热门景点。");
        }
        java.util.regex.Matcher budget = java.util.regex.Pattern
                .compile("(?:预算|花费|费用)[^0-9]{0,8}([0-9]{2,6})|([0-9]{2,6})\\s*元\\s*(?:以内|之内|以下|左右)")
                .matcher(text);
        if (budget.find()) {
            try {
                budgetCap = Integer.parseInt(budget.group(1) != null ? budget.group(1) : budget.group(2));
                if (text.contains("人均") || text.contains("每人") || text.contains("一位")) {
                    budgetCap = Math.min(budgetCap * request.travelers(), 100000);
                }
                rules.add("预算上限：单日三餐加门票的合计费用（按" + request.travelers() + "人合计，不含市内交通）严格不超过 "
                        + budgetCap + " 元，选店和景点时先看价格再选。");
            } catch (NumberFormatException ignored) { }
        }
        if (text.matches(".*(睡懒觉|不想起早|不想早起|晚点出发|晚出发|晚起).*")) {
            rules.add("作息放宽：早餐可安排到09:30左右开始，全天环节依次后移，不必赶早，活动结构与顺序不变。");
        }
        if (text.matches(".*(拍照|出片|网红|打卡|出照片).*")) {
            rules.add("出片优先：多安排观景台、特色街区、特色建筑等适合拍照的候选地点，reason里点明拍照看点。");
        }
        if (text.matches(".*(美食|吃货|特色菜|想吃|好吃|吃的).*")) {
            rules.add("美食优先：三餐优先当地特色菜、老字号和口碑名店，景点选在餐厅集中的片区。");
        }
        // 用户点名具体地点（"想去XXX"），提取出来供后端补搜高德候选
        java.util.regex.Matcher place = java.util.regex.Pattern
                .compile("(?:想去看看|想去逛逛|想去玩玩|想去玩|想看看|想去看|想去|想逛逛|想逛|顺便去|顺路去|要去看)"
                        + "([\\u4e00-\\u9fa5A-Za-z0-9]{2,8})")
                .matcher(text);
        List<String> places = new ArrayList<>();
        while (place.find()) {
            String name = place.group(1).trim();
            if (name.length() < 2 || name.matches(".*(地方|景点|景区|更多|一些|一下|点儿|城市|城区|周边|古镇|美食|小吃|时间|安静|休闲|放松|父母|爸妈|老人|孩子|小孩|宝宝|拍照|网红|打卡).*")) continue;
            if (places.stream().noneMatch(p -> p.contains(name) || name.contains(p))) places.add(name);
            if (places.size() >= 3) break;
        }
        for (String p : places) {
            rules.add("用户点名想去「" + p + "」：候选地点里已补入该地点的真实POI，请务必安排进行程（可替换一个次要景点）。");
        }
        return new RequirementSpec(List.copyOf(rules), budgetCap, maxLeg, List.copyOf(places));
    }

    /** 把补充需求里点名的地点通过高德补搜进候选池，让 AI 真正能选到用户想去的地方。 */
    private List<Poi> supplementWantedPlaces(GenerateRequest request, List<Poi> candidates) {
        RequirementSpec spec = parseRequirements(request.requirements(), request);
        if (spec.wantedPlaces().isEmpty() || !amap.enabled()) return candidates;
        Set<String> ids = new HashSet<>();
        candidates.forEach(poi -> ids.add(poi.id()));
        List<Poi> merged = new ArrayList<>(candidates);
        for (String place : spec.wantedPlaces()) {
            try {
                List<Poi> found = new ArrayList<>(amap.searchKeyword(request.destination(), "110000", "景点", place, 5));
                found.addAll(amap.searchKeyword(request.destination(), "050000", "餐饮", place, 3));
                int added = 0;
                for (Poi poi : found) {
                    if (ids.add(poi.id())) { merged.add(poi); added++; }
                }
                log.info("[Requirements] 补充需求点名「{}」：补入 {} 个高德候选", place, added);
            } catch (Exception e) {
                log.warn("[Requirements] 点名地点「{}」补搜失败：{}", place, e.getMessage());
            }
        }
        return List.copyOf(merged);
    }

    /** 两处每日生成共用的偏好 JSON：结构化偏好 + 翻译后的规则 + 补充需求的数值约束。 */
    private String preferencesJson(GenerateRequest request) throws JsonProcessingException {
        RequirementSpec spec = parseRequirements(request.requirements(), request);
        Map<String, Object> preferences = new LinkedHashMap<>();
        preferences.put("destination", request.destination());
        preferences.put("travelers", request.travelers());
        preferences.put("pace", request.pace());
        preferences.put("interests", request.interests() == null ? List.of() : request.interests());
        preferences.put("accommodationPref", request.accommodationPref() == null ? "舒适型" : request.accommodationPref());
        preferences.put("budgetTier", request.budgetTier() == null ? "舒适" : request.budgetTier());
        preferences.put("preferenceRules", preferenceRule(request.accommodationPref(), request.budgetTier()));
        preferences.put("interestRules", interestRule(request.interests()));
        preferences.put("requirementRules", spec.rules().isEmpty() ? "无特别补充要求" : String.join("；", spec.rules()));
        preferences.put("requirementBudgetCap", spec.dailyBudgetCap());
        preferences.put("requirementMaxLegMeters", spec.maxLegMeters());
        preferences.put("arrivalTransport", request.arrivalTransport());
        preferences.put("localTransport", request.localTransport());
        preferences.put("requirements", request.requirements() == null ? "" : request.requirements());
        return mapper.writeValueAsString(preferences);
    }

    private int intPref(String preferencesJson, String key) {
        try { return mapper.readTree(preferencesJson).path(key).asInt(0); } catch (Exception e) { return 0; }
    }

    /** 校验单日结果是否满足补充需求的数值约束，返回违规描述（null = 达标）。 */
    private String requirementViolation(DayPlan day, int budgetCap, int maxLegMeters) {
        if (budgetCap > 0 && day.dailyCost() > budgetCap)
            return "单日三餐+门票合计 " + day.dailyCost() + " 元，超过补充需求的上限 " + budgetCap + " 元";
        if (maxLegMeters > 0) {
            List<Activity> acts = day.activities();
            for (int i = 1; i < acts.size(); i++) {
                double[] a = coords(acts.get(i - 1).longitude(), acts.get(i - 1).latitude());
                double[] b = coords(acts.get(i).longitude(), acts.get(i).latitude());
                if (a == null || b == null) continue;
                int meters = (int) (distanceKm(a[1], a[0], b[1], b[0]) * 1000);
                if (meters > maxLegMeters)
                    return acts.get(i - 1).placeName() + " → " + acts.get(i).placeName() + " 直线距离 " + meters
                            + " 米，超过补充需求的上限 " + maxLegMeters + " 米";
            }
        }
        return null;
    }

    /**
     * 补充需求的数值约束（每日预算上限、相邻距离上限）不达标时，带具体原因让模型重选一次；
     * 重试后仍不达标则接受该结果并记日志，绝不阻塞整份攻略生成。
     */
    private DayPlan satisfyRequirements(String dailySystem, String userMsg, Map<String, Object> dailyBody,
                                        String lastContent, DayPlan day, List<Poi> candidates,
                                        String preferences, int dayNumber, int slots) {
        int budgetCap = intPref(preferences, "requirementBudgetCap");
        int maxLeg = intPref(preferences, "requirementMaxLegMeters");
        if (budgetCap <= 0 && maxLeg <= 0) return day;
        String violation = requirementViolation(day, budgetCap, maxLeg);
        if (violation == null) return day;
        log.warn("[Requirements] 第 {} 天未达标：{}", dayNumber, violation);
        try {
            String fix = "上面的结果不满足用户的补充要求：" + violation
                    + "。请重新从高德候选中选择更近或更便宜的地点"
                    + (budgetCap > 0 ? "（单日三餐+门票合计不超过" + budgetCap + "元）" : "")
                    + (maxLeg > 0 ? "（相邻活动直线距离不超过" + maxLeg + "米）" : "")
                    + "，仍保持早餐、景点、午餐" + (slots == 6 ? "、景点、景点" : "") + "、晚餐的结构，只返回修正后的完整JSON。";
            dailyBody.put("messages", List.of(
                    Map.of("role", "system", "content", dailySystem),
                    Map.of("role", "user", "content", userMsg),
                    Map.of("role", "assistant", "content", lastContent),
                    Map.of("role", "user", "content", fix)));
            DayPlan fixed = parseDay(requestCompletion(dailyBody));
            fixed = completeDailyStructure(fixed, candidates, dayNumber, day.date(), slots);
            if (fixed != null && hasCompleteDailyStructure(fixed.activities())) {
                String still = requirementViolation(fixed, budgetCap, maxLeg);
                if (still == null) {
                    log.info("[Requirements] 第 {} 天重试后达标", dayNumber);
                    return fixed;
                }
                log.warn("[Requirements] 第 {} 天重试后仍未达标（{}），接受该结果", dayNumber, still);
            }
        } catch (Exception e) {
            log.warn("[Requirements] 第 {} 天达标重试失败：{}", dayNumber, e.getMessage());
        }
        return day;
    }
    /**
     * 当日地理跨度检测：统计当天所有活动两两之间的最大直线距离（当日"直径"）。
     * 超过 {@code maxSpanMeters} 时返回可读的违规描述（含最远两点与公里数），达标返回 null。
     * <p>比"相邻活动距离"更严格：即便每一段都不超标，只要整体跨了多个片区（如
     * 邛崃→都江堰→邛崃→雅安折返），最远两点也会远超阈值，从而被这里拦下。</p>
     */
    static String dailyGeographicSpanViolation(DayPlan day, int maxSpanMeters) {
        if (day == null || day.activities() == null || day.activities().size() < 2) return null;
        List<Activity> acts = day.activities();
        double[][] points = new double[acts.size()][];
        for (int i = 0; i < acts.size(); i++) {
            Activity a = acts.get(i);
            points[i] = coords(a.longitude(), a.latitude());
        }
        double maxKm = 0;
        String farA = null, farB = null;
        for (int i = 0; i < points.length; i++) {
            if (points[i] == null) continue;
            for (int j = i + 1; j < points.length; j++) {
                if (points[j] == null) continue;
                double km = distanceKm(points[i][1], points[i][0], points[j][1], points[j][0]);
                if (km > maxKm) { maxKm = km; farA = acts.get(i).placeName(); farB = acts.get(j).placeName(); }
            }
        }
        if (farA == null || maxKm * 1000 <= maxSpanMeters) return null;
        return "当天最远两点「" + farA + "」与「" + farB + "」直线约 "
                + String.format(Locale.ROOT, "%.1f", maxKm) + " 公里，超过上限 "
                + String.format(Locale.ROOT, "%.1f", maxSpanMeters / 1000.0) + " 公里";
    }

    /** 当日地理跨度上限：与相邻距离约束同口径（公交 8km / 自驾 25km / 其他 12km）。 */
    private int dailySpanLimitMeters(String preferences) {
        String local = "", arrival = "";
        try {
            JsonNode p = mapper.readTree(preferences);
            local = p.path("localTransport").asText("");
            arrival = p.path("arrivalTransport").asText("");
        } catch (Exception ignored) { }
        if ("PUBLIC".equals(arrival) || "PUBLIC".equals(local)) return 8_000;
        if ("DRIVE".equals(local)) return 25_000;
        return 12_000;
    }

    /**
     * 当日地理跨度超标时，带具体违规原因让 AI 重排当天一次；重排后仍超标则接受并记录日志，绝不阻塞。
     * 与 {@link #satisfyRequirements} 同一套重试模式，避免跨区往返（如邛崃→都江堰→邛崃→雅安）。
     */
    private DayPlan enforceDailySpread(String dailySystem, String userMsg, Map<String, Object> dailyBody,
                                       String lastContent, DayPlan day, List<Poi> candidates,
                                       String preferences, int dayNumber, int slots) {
        int spanLimit = dailySpanLimitMeters(preferences);
        String violation = dailyGeographicSpanViolation(day, spanLimit);
        if (violation == null) return day;
        log.warn("[Spread] 第 {} 天地理跨度超标：{}", dayNumber, violation);
        try {
            String fix = "上面的结果同一天地点过于分散：" + violation
                    + "。请重新从高德候选地点里选择，把当天所有活动（含三餐）集中在同一片区或紧邻片区，"
                    + "任意两个地点的直线距离不超过 "
                    + String.format(Locale.ROOT, "%.1f", spanLimit / 1000.0)
                    + " 公里，严禁跨区往返（例如邛崃→都江堰→邛崃→雅安）。"
                    + "仍保持早餐、景点、午餐" + (slots == 6 ? "、景点、景点" : "") + "、晚餐的结构，只返回修正后的完整JSON。";
            dailyBody.put("messages", List.of(
                    Map.of("role", "system", "content", dailySystem),
                    Map.of("role", "user", "content", userMsg),
                    Map.of("role", "assistant", "content", lastContent),
                    Map.of("role", "user", "content", fix)));
            DayPlan fixed = parseDay(requestCompletion(dailyBody));
            fixed = completeDailyStructure(fixed, candidates, dayNumber, day.date(), slots);
            if (fixed != null && hasCompleteDailyStructure(fixed.activities())) {
                String still = dailyGeographicSpanViolation(fixed, spanLimit);
                if (still == null) {
                    log.info("[Spread] 第 {} 天重排后地理跨度达标", dayNumber);
                    return fixed;
                }
                log.warn("[Spread] 第 {} 天重排后仍超标（{}），接受该结果", dayNumber, still);
            }
        } catch (Exception e) {
            log.warn("[Spread] 第 {} 天跨度重排失败：{}", dayNumber, e.getMessage());
        }
        return day;
    }

    private boolean isMeal(Activity activity) {
        String type = activity.type() == null ? "" : activity.type();
        return type.matches(".*(早餐|午餐|晚餐|餐饮|美食).*" );
    }
    private TravelPlan generateDayByDay(GenerateRequest request, List<Poi> candidates,
                                       List<Forecast> forecasts, List<String> foodKeywords,
                                       RegenerateRequest feedback) throws JsonProcessingException {
        String dailySystem = """
                你是严谨的中文旅行规划师。只返回一个完整JSON对象，不要Markdown。
                所有活动只能从给出的高德候选地点选择，地点字段必须原样复制，餐饮活动只能选category为餐饮的地点。estimatedCost为所有同行人员合计费用：餐饮参考候选地点的averageCost（人均价）乘以同行人数，景点门票优先用averageCost，知名景区可按公开常规门票价估算，无依据时填0。
                """
                + dailySlotRule(request.pace()) + """
                早餐必须优先选择matchedKeyword为早餐，或名称明确是豆花、包子、面、粉、粥、馄饨、抄手、饼等适合早晨的门店，严禁早餐安排火锅、烧烤、冷吃、酒楼和宴席类正餐。三餐必须选择三家不同的category为餐饮的高德候选门店，所有景点必须选择category为景点的候选地点且互不重复。必须严格执行用户偏好里的 preferenceRules（住宿偏好、预算档位）、interestRules（旅行偏好）和 requirementRules（用户补充需求），补充要求与默认时间模板冲突时以补充要求为准；候选里 matchedKeyword 与兴趣相关的地点优先安排。reason和tips各不超过35个汉字，transportFromPrevious必须为null。
                返回结构必须是：
                {"day":1,"date":"YYYY-MM-DD","theme":"主题","weather":null,"activities":[{"startTime":"09:00","endTime":"11:00","poiId":"ID","placeName":"名称","address":"地址","longitude":"经度","latitude":"纬度","type":"活动类型","estimatedCost":0,"reason":"理由","tips":"提示","transportFromPrevious":null}],"dailyCost":0}
                """;
        String candidateJson = mapper.writeValueAsString(candidates);
        String weatherJson = mapper.writeValueAsString(forecasts);
        String preferences = preferencesJson(request);
        String feedbackContext = buildFeedbackContext(feedback);
        List<CompletableFuture<DayPlan>> futures = new ArrayList<>();
        for (int dayIndex = 0; dayIndex < request.days(); dayIndex++) {
            int dayNumber = dayIndex + 1;
            String date = request.startDate().plusDays(dayIndex).toString();
            futures.add(CompletableFuture.supplyAsync(() -> generateSingleDay(dailySystem, preferences,
                    candidateJson, weatherJson, foodKeywords, candidates, dayNumber, date, feedbackContext, 0.2)));
        }
        List<DayPlan> days = new ArrayList<>();
        try {
            for (int i = 0; i < futures.size(); i++) {
                days.add(futures.get(i).join());
                progressHub.stage(20 + (int) (55.0 * (i + 1) / futures.size()),
                        "第 " + (i + 1) + " 天行程已生成（共 " + futures.size() + " 天）");
            }
        } catch (CompletionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException runtime) throw runtime;
            throw e;
        }
        int totalCost = days.stream().mapToInt(DayPlan::dailyCost).sum();
        List<String> notes = new ArrayList<>();
        if (feedback != null) notes.add("根据用户反馈重新生成。");
        if (request.requirements() != null && !request.requirements().isBlank())
            notes.add("已按补充需求规划：" + request.requirements());
        return new TravelPlan(request.destination() + request.days() + "日旅行攻略",
                feedback != null && feedback.feedback() != null && !feedback.feedback().isBlank()
                        ? "根据反馈重新调整的逐日攻略。" : "根据出行偏好、高德地点和天气信息生成的逐日攻略。",
                days, totalCost, notes, null);
    }

    private String buildFeedbackContext(RegenerateRequest feedback) {
        if (feedback == null) return "";
        StringBuilder sb = new StringBuilder();
        if (feedback.unsatisfiedTypes() != null && !feedback.unsatisfiedTypes().isEmpty()) {
            sb.append("\n用户不满意的方面：").append(String.join("、", feedback.unsatisfiedTypes())).append("。");
            Map<String, String> typeHints = Map.of(
                    "景点", "请选择高德候选中不同的景点，优先挑选评分高、与用户兴趣匹配的地点。",
                    "餐饮", "请在上一版景点附近（步行或公交可达的区域内）更换高德候选中不同的餐饮门店，注意口味多样性。",
                    "交通", "请让同一天的地点地理集中，相邻活动之间的直线距离不要超过用户指定阈值。",
                    "费用", "请严格控制单日费用总和，优先选择免费/低价景点和实惠餐饮。",
                    "时间", "请按用户指定的每日时间窗口安排活动。"
            );
            for (String type : feedback.unsatisfiedTypes()) {
                String hint = typeHints.get(type);
                if (hint != null) sb.append(" ").append(hint);
            }
        }
        if (feedback.maxDistanceKm() != null) {
            sb.append("\n用户指定：同一天相邻活动的最大直线距离不超过 ").append(feedback.maxDistanceKm()).append(" 公里。");
        }
        if (feedback.maxBudget() != null) {
            sb.append("\n用户指定：单日所有活动费用合计不超过 ").append(feedback.maxBudget()).append(" 元。");
        }
        if (feedback.dayStartTime() != null || feedback.dayEndTime() != null) {
            sb.append("\n用户指定：每日行程时间范围为 ")
                    .append(feedback.dayStartTime() != null ? feedback.dayStartTime() : "不早于 08:00")
                    .append(" 到 ")
                    .append(feedback.dayEndTime() != null ? feedback.dayEndTime() : "不晚于 20:00")
                    .append("。请在这个时间范围内合理安排早中晚三餐和两个景点。");
        }
        if (feedback.feedback() != null && !feedback.feedback().isBlank()) {
            sb.append("\n用户具体反馈：").append(feedback.feedback());
        }
        if (sb.length() == 0) return "";
        return "\n\n【重新生成要求】上一版攻略用户不满意，请参考以下意见优化当天安排：" + sb;
    }

    private TravelPlan generateFullRegenerate(GenerateRequest request, TravelPlan existing,
                                              RegenerateRequest feedback, List<Poi> candidates, List<Forecast> forecasts,
                                              List<String> foodKeywords) throws JsonProcessingException {
        List<Poi> filteredCandidates = candidates;
        if (existing != null) {
            Set<String> existingUsedPoiIds = new LinkedHashSet<>();
            Set<String> existingUsedNames = new LinkedHashSet<>();
            for (DayPlan d : existing.days())
                for (Activity a : d.activities()) {
                    if (a.poiId() != null && !a.poiId().isBlank()) existingUsedPoiIds.add(a.poiId());
                    if (a.placeName() != null && !a.placeName().isBlank()) existingUsedNames.add(a.placeName());
                }
            filteredCandidates = candidates.stream()
                    .filter(c -> !existingUsedPoiIds.contains(c.id()))
                    .filter(c -> existingUsedNames.stream().noneMatch(n -> c.name().contains(n) || n.contains(c.name())))
                    .toList();
            log.info("[FullRegen] 原候选={} 过滤后={} forbiddenNames={}",
                    candidates.size(), filteredCandidates.size(), existingUsedNames);
        }
        TravelPlan base = generateDayByDay(request, filteredCandidates, forecasts, foodKeywords, feedback);
        return base;
    }

    private TravelPlan generatePartialRegenerate(GenerateRequest request, TravelPlan existing,
                                                 RegenerateRequest feedback, List<Poi> candidates,
                                                 List<Forecast> forecasts, List<String> foodKeywords) throws JsonProcessingException {
        Set<Integer> unsatisfied = new HashSet<>(feedback.unsatisfiedDays());
        String feedbackContext = buildFeedbackContext(feedback);
        Map<Integer, Set<Integer>> perDayReplaceIndices = parseActivityIndicesPerDay(feedback, existing, unsatisfied);
        Map<String, Poi> candidatesById = new HashMap<>();
        candidates.forEach(p -> candidatesById.put(p.id(), p));
        String[] slotCategories = {"餐饮", "景点", "餐饮", "景点", "餐饮"};

        List<CompletableFuture<DayPlan>> futures = new ArrayList<>();
        Map<Integer, DayPlan> originalDays = new HashMap<>();
        for (int dayIndex = 0; dayIndex < request.days(); dayIndex++) {
            int dayNumber = dayIndex + 1;
            String date = request.startDate().plusDays(dayIndex).toString();
            if (existing != null && dayIndex < existing.days().size()) {
                originalDays.put(dayNumber, existing.days().get(dayIndex));
            }
            if (!unsatisfied.contains(dayNumber) && existing != null && dayIndex < existing.days().size()) {
                DayPlan keep = existing.days().get(dayIndex);
                futures.add(CompletableFuture.completedFuture(
                        new DayPlan(dayNumber, date, keep.theme(), null, keep.activities(), keep.dailyCost(), keep.accommodation())));
            } else {
                int finalIdx = dayIndex;
                Set<Integer> replaceIndices = perDayReplaceIndices.getOrDefault(dayNumber, Set.of(0, 1, 2, 3, 4));

                Set<String> forbiddenIds = new LinkedHashSet<>();
                Set<String> forbiddenNames = new LinkedHashSet<>();

                if (replaceIndices.size() >= 5) {
                    if (existing != null) {
                        for (DayPlan d : existing.days())
                            for (Activity a : d.activities()) {
                                if (a.poiId() != null && !a.poiId().isBlank()) forbiddenIds.add(a.poiId());
                                if (a.placeName() != null && !a.placeName().isBlank()) forbiddenNames.add(a.placeName());
                            }
                    }
                } else {
                    DayPlan originalDay = existing != null && finalIdx < existing.days().size()
                            ? existing.days().get(finalIdx) : null;
                    if (originalDay != null) {
                        for (int i : replaceIndices) {
                            if (i >= 0 && i < originalDay.activities().size()) {
                                Activity a = originalDay.activities().get(i);
                                if (a.poiId() != null && !a.poiId().isBlank()) forbiddenIds.add(a.poiId());
                                if (a.placeName() != null && !a.placeName().isBlank()) forbiddenNames.add(a.placeName());
                            }
                        }
                    }
                    Set<String> replaceCategories = new HashSet<>();
                    for (int i : replaceIndices) {
                        if (i >= 0 && i < slotCategories.length) replaceCategories.add(slotCategories[i]);
                    }
                    if (existing != null) {
                        for (int otherDayIdx = 0; otherDayIdx < existing.days().size(); otherDayIdx++) {
                            if (otherDayIdx == finalIdx) continue;
                            DayPlan otherDay = existing.days().get(otherDayIdx);
                            for (Activity a : otherDay.activities()) {
                                Poi poi = candidatesById.get(a.poiId());
                                if (poi != null && replaceCategories.contains(poi.category())) {
                                    if (a.poiId() != null && !a.poiId().isBlank()) forbiddenIds.add(a.poiId());
                                    if (a.placeName() != null && !a.placeName().isBlank()) forbiddenNames.add(a.placeName());
                                }
                            }
                        }
                    }
                }

                List<Poi> filteredCandidates = candidates.stream()
                        .filter(c -> !forbiddenIds.contains(c.id()))
                        .filter(c -> forbiddenNames.stream().noneMatch(n -> c.name().contains(n) || n.contains(c.name())))
                        .toList();
                log.info("[PartialRegen] Day{} 原候选={} 过滤后={} forbiddenNames={} replaceSlots={}",
                        dayNumber, candidates.size(), filteredCandidates.size(), forbiddenNames, replaceIndices);
                String forbiddenNote = "";
                if (!forbiddenNames.isEmpty()) {
                    forbiddenNote = "\n\n【重要约束】上一版中以下" + (replaceIndices.size() >= 5 ? "所有" : "需替换的")
                            + "地点已使用，你必须从候选列表中另外选择不同的"
                            + (replaceIndices.size() >= 5 ? "餐饮和景点" : "对应类别的地点")
                            + "，绝对不能重复：" + String.join("、", forbiddenNames) + "。";
                }
                String existingActivitiesHint = "";
                DayPlan original = existing != null && finalIdx < existing.days().size()
                        ? existing.days().get(finalIdx) : null;
                if (original != null && replaceIndices.size() < 5) {
                    existingActivitiesHint = buildExistingActivitiesHint(original, replaceIndices);
                }
                String distanceHint = "\n\n【距离约束】你安排的每个活动必须距离前一个和后一个已存在的活动较近（步行或公交可达，同一片区域），避免跨区往返。早餐店尤其要距离当天第一个景点很近（8点半之前吃完早餐步行即可到达），午餐要在上午景点附近，晚餐在下午景点附近。";
                String finalFeedback = feedbackContext + forbiddenNote + existingActivitiesHint + distanceHint;
                futures.add(CompletableFuture.supplyAsync(() -> {
                    try {
                        String dailySystem = """
                                你是严谨的中文旅行规划师。只返回一个完整JSON对象，不要Markdown。
                                所有活动只能从给出的高德候选地点选择，地点字段必须原样复制，餐饮活动只能选category为餐饮的地点。estimatedCost为所有同行人员合计费用：餐饮参考候选地点的averageCost（人均价）乘以同行人数，景点门票优先用averageCost，知名景区可按公开常规门票价估算，无依据时填0。
                                """
                                + dailySlotRule(request.pace()) + """
                                早餐必须优先选择matchedKeyword为早餐，或名称明确是豆花、包子、面、粉、粥、馄饨、抄手、饼等适合早晨的门店，严禁早餐安排火锅、烧烤、冷吃、酒楼和宴席类正餐。三餐必须选择三家不同的category为餐饮的高德候选门店，所有景点必须选择category为景点的候选地点且互不重复。必须严格执行用户偏好里的 preferenceRules（住宿偏好、预算档位）、interestRules（旅行偏好）和 requirementRules（用户补充需求），补充要求与默认时间模板冲突时以补充要求为准；候选里 matchedKeyword 与兴趣相关的地点优先安排。reason和tips各不超过35个汉字，transportFromPrevious必须为null。
                                返回结构必须是：
                                {"day":1,"date":"YYYY-MM-DD","theme":"主题","weather":null,"activities":[{"startTime":"09:00","endTime":"11:00","poiId":"ID","placeName":"名称","address":"地址","longitude":"经度","latitude":"纬度","type":"活动类型","estimatedCost":0,"reason":"理由","tips":"提示","transportFromPrevious":null}],"dailyCost":0}
                                """;
                        String preferences = preferencesJson(request);
                        return generateSingleDay(dailySystem, preferences,
                                mapper.writeValueAsString(filteredCandidates), mapper.writeValueAsString(forecasts),
                                foodKeywords, filteredCandidates, dayNumber, date, finalFeedback, 0.6);
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }));
            }
        }
        List<DayPlan> days = new ArrayList<>();
        try {
            for (int i = 0; i < futures.size(); i++) {
                days.add(futures.get(i).join());
                progressHub.stage(20 + (int) (55.0 * (i + 1) / futures.size()),
                        "第 " + (i + 1) + " 天行程已生成（共 " + futures.size() + " 天）");
            }
        } catch (CompletionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException runtime) throw runtime;
            throw e;
        }
        List<DayPlan> merged = new ArrayList<>();
        for (int i = 0; i < days.size(); i++) {
            int dayNum = i + 1;
            Set<Integer> replaceIndices = perDayReplaceIndices.getOrDefault(dayNum, Set.of(0, 1, 2, 3, 4));
            DayPlan regen = days.get(i);
            DayPlan orig = originalDays.get(dayNum);
            if (orig != null && replaceIndices.size() < 5) {
                DayPlan m = mergeDayActivities(orig, regen, replaceIndices);
                merged.add(m);
            } else {
                merged.add(regen);
            }
        }
        int totalCost = merged.stream().mapToInt(DayPlan::dailyCost).sum();
        List<String> notes = new ArrayList<>();
        notes.add(buildPartialRegenNote(unsatisfied, perDayReplaceIndices, originalDays));
        return new TravelPlan(request.destination() + request.days() + "日旅行攻略",
                "根据反馈重新调整部分日期的逐日攻略。", merged, totalCost, notes, null);
    }

    private Map<Integer, Set<Integer>> parseActivityIndicesPerDay(RegenerateRequest feedback, TravelPlan existing, Set<Integer> unsatisfiedDays) {
        Map<Integer, Set<Integer>> result = new HashMap<>();
        Set<Integer> allSlots = Set.of(0, 1, 2, 3, 4);
        Set<Integer> mealSlots = Set.of(0, 2, 4);
        Set<Integer> spotSlots = Set.of(1, 3);

        boolean fullRegenType = false;
        Set<Integer> daySlots = new HashSet<>();
        if (feedback.unsatisfiedTypes() != null) {
            for (String t : feedback.unsatisfiedTypes()) {
                switch (t) {
                    case "景点" -> daySlots.addAll(spotSlots);
                    case "餐饮" -> daySlots.addAll(mealSlots);
                    case "交通", "费用", "时间" -> fullRegenType = true;
                }
            }
        }
        if (fullRegenType) daySlots.addAll(allSlots);

        if (daySlots.isEmpty()) daySlots = allSlots;

        for (int day : unsatisfiedDays) result.put(day, new HashSet<>(daySlots));
        return result;
    }

    private String buildExistingActivitiesHint(DayPlan original, Set<Integer> replaceIndices) {
        StringBuilder sb = new StringBuilder();
        sb.append("\n\n【参考上一版中需要保留的活动，请让你的新活动与它们地理上相邻】");
        for (int i = 0; i < original.activities().size(); i++) {
            if (!replaceIndices.contains(i)) {
                Activity keep = original.activities().get(i);
                sb.append("\n活动").append(i).append("（保留）：")
                        .append(keep.type()).append(" - ").append(keep.placeName())
                        .append(" 坐标(").append(keep.longitude()).append(",").append(keep.latitude()).append(")");
            }
        }
        return sb.toString();
    }

    private DayPlan mergeDayActivities(DayPlan original, DayPlan regenerated, Set<Integer> replaceIndices) {
        List<Activity> merged = new ArrayList<>();
        List<Activity> orig = original.activities();
        List<Activity> reg = regenerated.activities();
        for (int i = 0; i < Math.max(orig.size(), reg.size()); i++) {
            if (replaceIndices.contains(i)) {
                merged.add(i < reg.size() ? reg.get(i) : orig.get(i));
            } else {
                merged.add(i < orig.size() ? orig.get(i) : reg.get(i));
            }
        }
        int dailyCost = merged.stream().mapToInt(Activity::estimatedCost).sum();
        return new DayPlan(regenerated.day(), regenerated.date(),
                regenerated.theme() != null ? regenerated.theme() : original.theme(),
                regenerated.weather(), merged, dailyCost, original.accommodation());
    }

    private String buildPartialRegenNote(Set<Integer> unsatisfied, Map<Integer, Set<Integer>> perDayReplaceIndices, Map<Integer, DayPlan> originalDays) {
        StringBuilder sb = new StringBuilder("根据用户反馈");
        List<String> details = new ArrayList<>();
        for (Map.Entry<Integer, Set<Integer>> e : perDayReplaceIndices.entrySet()) {
            int day = e.getKey();
            Set<Integer> slots = e.getValue();
            String slotDesc = describeSlots(slots, originalDays.get(day));
            if (slots.size() < 5) {
                details.add("第" + day + "天仅替换" + slotDesc);
            } else {
                details.add("第" + day + "天全部重新生成");
            }
        }
        sb.append("，").append(String.join("；", details));
        sb.append("。");
        return sb.toString();
    }

    private String describeSlots(Set<Integer> slots, DayPlan day) {
        String[] names = {"早餐", "景点", "午餐", "景点", "景点", "晚餐"};
        List<String> parts = new ArrayList<>();
        for (int i : slots) {
            if (i >= 0 && i < names.length) parts.add(names[i]);
        }
        if (parts.isEmpty()) return "活动";
        return String.join("和", parts);
    }
    private DayPlan generateSingleDay(String dailySystem, String preferences, String candidateJson,
                                      String weatherJson, List<String> foodKeywords, List<Poi> candidates,
                                      int dayNumber, String date, String feedbackContext, double temperature) {
        try {
            int slots = dailySlots(readPace(preferences));
            String userMsg = "旅行偏好：" + preferences
                    + "\n这是第" + dayNumber + "天，日期必须为" + date
                    + "\n当地美食关键词：" + mapper.writeValueAsString(foodKeywords)
                    + "\n高德候选地点：" + candidateJson + "\n天气预报：" + weatherJson
                    + (feedbackContext != null ? feedbackContext : "");
            Map<String, Object> dailyBody = new LinkedHashMap<>();
            dailyBody.put("model", model);
            dailyBody.put("temperature", temperature);
            dailyBody.put("max_tokens", 1600);
            dailyBody.put("enable_thinking", false);
            dailyBody.put("response_format", Map.of("type", "json_object"));
            dailyBody.put("messages", List.of(
                    Map.of("role", "system", "content", dailySystem),
                    Map.of("role", "user", "content", userMsg)
            ));
            String content = requestCompletion(dailyBody);
            DayPlan day = parseDay(content);
            day = completeDailyStructure(day, candidates, dayNumber, date, slots);
            if (day == null || !hasCompleteDailyStructure(day.activities())) {
                dailyBody.put("messages", List.of(
                        Map.of("role", "system", "content", dailySystem),
                        Map.of("role", "user", "content", userMsg),
                        Map.of("role", "assistant", "content", content),
                        Map.of("role", "user", "content", "上面的结果不符合要求。请只修正并重新返回完整JSON。activities必须恰好" + slots + "项，顺序必须是早餐、景点、午餐"
                                + (slots == 6 ? "、景点" : "") + "、景点、晚餐；三餐使用三个不同的餐饮poiId，景点使用景点poiId，不能连续吃饭。")
                ));
                content = requestCompletion(dailyBody);
                day = parseDay(content);
                day = completeDailyStructure(day, candidates, dayNumber, date, slots);
            }
            if (day == null || !hasCompleteDailyStructure(day.activities())) {
                throw new IllegalStateException("第 " + dayNumber + " 天未按早中晚三餐和两个景点完整生成，请稍后再次生成");
            }
            day = satisfyRequirements(dailySystem, userMsg, dailyBody, content, day, candidates, preferences, dayNumber, slots);
            // 兜底：即使每段都不超标，整体跨了多个片区也要重排一次（如邛崃→都江堰→邛崃→雅安的折返）
            day = enforceDailySpread(dailySystem, userMsg, dailyBody,
                    mapper.writeValueAsString(day), day, candidates, preferences, dayNumber, slots);
            return new DayPlan(dayNumber, date, day.theme(), null, sanitizeActivities(day.activities()), day.dailyCost(), null);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("第 " + dayNumber + " 天请求数据构建失败", e);
        }
    }

    /** AI 文案里禁止出现的内部字段名（候选 JSON 里的实现细节）。 */
    private static final java.util.regex.Pattern INTERNAL_FIELD_PATTERN =
            java.util.regex.Pattern.compile("[，,]?\\s*(?:matchedKeyword|preferenceRules|requirementRules|poiId|category)[^，。；;,]*");

    /** 清洗 AI 输出文案中泄漏的内部字段（整个逗号片段删除，无论后面接什么写法），并修复清理后的标点。 */
    private static String cleanCopy(String text) {
        if (text == null || text.isBlank()) return text;
        String cleaned = INTERNAL_FIELD_PATTERN.matcher(text).replaceAll("");
        cleaned = cleaned.replace("。，", "。").replace("。，", "。").replaceAll("[，,]{2,}", "，");
        cleaned = cleaned.replaceAll("^[，,、。\\s]+", "").trim();
        return cleaned;
    }

    private List<Activity> sanitizeActivities(List<Activity> activities) {
        if (activities == null) return null;
        return activities.stream().map(a -> new Activity(a.startTime(), a.endTime(), a.poiId(), a.placeName(),
                a.address(), a.longitude(), a.latitude(), a.type(), a.estimatedCost(),
                cleanCopy(a.reason()), cleanCopy(a.tips()), a.transportFromPrevious(), a.photoUrl())).toList();
    }
    private DayPlan completeDailyStructure(DayPlan day, List<Poi> candidates, int dayNumber, String date, int slots) {
        if (candidates.isEmpty()) return day;
        List<Activity> source = day == null || day.activities() == null ? List.of() : day.activities();
        // 模型多给了一个景点时保留（充实节奏）；否则按节奏决定 5 项（2 景点）还是 6 项（3 景点）
        int preferred = source.size() == 6 ? 6 : (slots == 6 ? 6 : 5);
        DayPlan built = buildDailyStructure(day, source, candidates, dayNumber, date, preferred);
        // 候选里凑不出第三个景点时退回 5 项，避免整份计划失败
        if (built == null && preferred == 6) built = buildDailyStructure(day, source, candidates, dayNumber, date, 5);
        return built == null ? day : built;
    }

    private DayPlan buildDailyStructure(DayPlan day, List<Activity> source, List<Poi> candidates,
                                       int dayNumber, String date, int total) {
        Map<String, Poi> byId = new HashMap<>();
        candidates.forEach(poi -> byId.put(poi.id(), poi));
        Set<String> used = new HashSet<>();
        String[] categories = total == 6
                ? new String[]{"餐饮", "景点", "餐饮", "景点", "景点", "餐饮"}
                : new String[]{"餐饮", "景点", "餐饮", "景点", "餐饮"};
        String[] types = total == 6
                ? new String[]{"早餐", "景点游览", "午餐", "景点游览", "景点游览", "晚餐"}
                : new String[]{"早餐", "景点游览", "午餐", "景点游览", "晚餐"};
        String[] starts = total == 6
                ? new String[]{"08:00", "09:30", "12:00", "14:00", "16:00", "18:00"}
                : new String[]{"08:00", "09:30", "12:00", "14:00", "18:00"};
        String[] ends = total == 6
                ? new String[]{"09:00", "11:30", "13:00", "15:40", "17:40", "19:30"}
                : new String[]{"09:00", "11:30", "13:00", "17:00", "19:30"};
        List<Activity> completed = new ArrayList<>();
        for (int index = 0; index < categories.length; index++) {
            String category = categories[index];
            Activity original = source.stream()
                    .filter(activity -> !used.contains(activity.poiId()))
                    .filter(activity -> {
                        Poi poi = byId.get(activity.poiId());
                        return poi != null && category.equals(poi.category());
                    }).findFirst().orElse(null);
            Poi poi = original == null ? null : byId.get(original.poiId());
            if (index == 0 && poi != null && !isBreakfastPoi(poi)) poi = null;
            if (poi == null) {
                final int slot = index;
                poi = candidates.stream().filter(candidate -> category.equals(candidate.category()))
                        .filter(candidate -> slot != 0 || isBreakfastPoi(candidate))
                        .filter(candidate -> !used.contains(candidate.id())).findFirst().orElse(null);
            }
            if (poi == null) return null;
            used.add(poi.id());
            int cost = original == null ? Math.max(0, poi.averageCost()) : original.estimatedCost();
            String reason = original == null
                    ? ("餐饮".equals(category) ? "高德候选中的当地代表性餐饮门店。" : "高德候选中的城市代表性景点。")
                    : original.reason();
            String tips = original == null ? "出发前请核验营业或开放时间。" : original.tips();
            completed.add(new Activity(starts[index], ends[index], poi.id(), poi.name(), poi.address(),
                    poi.longitude(), poi.latitude(), types[index], cost, reason, tips, null, poi.photoUrl()));
        }
        String theme = day == null || day.theme() == null || day.theme().isBlank() ? "城市漫游与当地风味" : day.theme();
        int dailyCost = completed.stream().mapToInt(Activity::estimatedCost).sum();
        return new DayPlan(dayNumber, date, theme, null, completed, dailyCost, null);
    }
    private TravelPlan normalizePlanStructure(TravelPlan plan, List<Poi> candidates, GenerateRequest request) {
        List<DayPlan> normalized = new ArrayList<>();
        for (int index = 0; index < plan.days().size(); index++) {
            normalized.add(completeDailyStructure(plan.days().get(index), candidates, index + 1,
                    request.startDate().plusDays(index).toString(), dailySlots(request.pace())));
        }
        return new TravelPlan(plan.title(), plan.summary(), normalized, plan.estimatedTotalCost(), plan.notes(), plan.accommodation());
    }
    private boolean isBreakfastPoi(Poi poi) {
        String text = (poi.name() + " " + poi.matchedKeyword()).toLowerCase(Locale.ROOT);
        boolean unsuitable = text.matches(".*(火锅|烧烤|烤肉|冷吃|酒楼|大饭店|宴|夜宵|串串|干锅).*" );
        boolean suitable = text.matches(".*(早餐|早饭|豆花|包子|馒头|面馆|面店|米线|米粉|河粉|粥|馄饨|抄手|油茶|饼|小吃).*" );
        return suitable && !unsuitable;
    }
    private DayPlan parseDay(String content) {
        try {
            return mapper.readValue(cleanJson(content), DayPlan.class);
        } catch (JsonProcessingException ignored) {
            return null;
        }
    }
    /** 单次补全调用；429 限频时自动退避重试两次，避免一次瞬时限流导致整个生成失败。 */
    private String requestCompletion(Map<String, Object> body) {
        WebClientResponseException lastRateLimit = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            if (lastRateLimit != null) {
                try {
                    Thread.sleep(attempt == 1 ? 3000L : 8000L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("AI 请求被中断", ie);
                }
            }
            try {
                JsonNode response = client.post().uri("/chat/completions").contentType(MediaType.APPLICATION_JSON)
                        .bodyValue(body).retrieve().bodyToMono(JsonNode.class).block(Duration.ofSeconds(timeoutSeconds));
                String content = response == null ? "" : response.at("/choices/0/message/content").asText();
                if (content.isBlank()) throw new IllegalStateException("模型未返回攻略内容");
                return content;
            } catch (WebClientResponseException e) {
                if (e.getStatusCode().value() == 429) { lastRateLimit = e; continue; }
                throw e;
            }
        }
        throw lastRateLimit;
    }
    private List<String> discoverFoodKeywords(String city) {
        List<String> cached = foodKeywordCache.get(city);
        if (cached != null) return cached;
        try {
            Map<String, Object> request = new LinkedHashMap<>();
            request.put("model", model);
            request.put("temperature", 0.2);
            request.put("max_tokens", 256);
            request.put("enable_thinking", false);
            request.put("response_format", Map.of("type", "json_object"));
            request.put("messages", List.of(
                    Map.of("role", "system", "content", "你是中国地方饮食研究助手。根据城市提取最具代表性、适合用于地图搜索的具体菜品或美食类别，不输出店名，不编造冷门名称。只返回JSON：{\"keywords\":[\"关键词\"]}，数量4到6个。"),
                    Map.of("role", "user", "content", "目的地：" + city)
            ));
            JsonNode response = client.post().uri("/chat/completions").contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(request).retrieve().bodyToMono(JsonNode.class).block(Duration.ofSeconds(40));
            String content = cleanJson(response.at("/choices/0/message/content").asText());
            List<String> keywords = new ArrayList<>();
            for (JsonNode keyword : mapper.readTree(content).path("keywords")) {
                String value = keyword.asText().trim();
                if (!value.isBlank() && value.length() <= 12 && !keywords.contains(value)) keywords.add(value);
            }
            List<String> value = keywords.stream().limit(6).toList();
            foodKeywordCache.put(city, value);
            return value;
        } catch (Exception ignored) {
            return List.of("当地特色菜", "老字号美食", "地方小吃");
        }
    }
    private String systemPrompt(boolean hasAmapCandidates, String pace) {
        String poiRule = hasAmapCandidates
                ? "所有活动必须从用户消息给出的高德候选地点中选择，poiId、placeName、address、longitude、latitude 必须原样复制，不得虚构店名或坐标。餐饮活动只能选择 category 为餐饮的候选地点。"
                : "当前未配置高德地图 Key，poiId、address、longitude、latitude 使用空字符串，并明确提醒用户核验地点。";
        return """
            你是严谨的中文旅行规划师。只使用真实、普遍可核验的地点，不虚构实时票价、营业状态或天气。
            行程需要考虑交通、用餐和休息。estimatedCost必须填写该活动所有同行人员的合计费用，不是人均价，务必先确定单人价再乘以同行人数（例如雷峰塔门票40元/人、2人同行则填80）。景点门票：候选地点数据中有averageCost（人均消费）时以其为准；知名景区有公开的常规门票价（如雷峰塔、故宫等广为人知的固定票价）时按常规价估算；无可靠票价依据的免费景点、街区、门店填0。不要高估，宁低勿高；若用户在requirements中提出预算限制，应尽量遵守并在notes中说明。
            %s
            根据 arrivalTransport 和 localTransport 安排地点，尽量让同一天的地点地理集中。交通路线由后端计算，你必须把 transportFromPrevious 设为 null。
            %s
            早餐只选matchedKeyword为早餐或名称明确适合早餐的门店，不能安排火锅、烧烤、冷吃、酒楼等正餐。三餐必须是三家不同的餐饮候选门店，所有景点必须来自景点候选且不重复；相邻两项不能都是餐饮。reason 和 tips 各不超过 35 个汉字。
            返回对象必须严格包含以下结构，字段名不得改变，不得增加解释性文字：
            {"title":"攻略标题","summary":"摘要","days":[{"day":1,"date":"YYYY-MM-DD","theme":"当日主题","weather":null,"activities":[{"startTime":"09:00","endTime":"11:00","poiId":"高德POI ID","placeName":"地点或店名","address":"详细地址","longitude":"经度","latitude":"纬度","type":"活动类型","estimatedCost":100,"reason":"推荐理由","tips":"注意事项","transportFromPrevious":null}],"dailyCost":100}],"estimatedTotalCost":100,"notes":["提醒"]}
            days 数量必须等于用户要求的旅行天数，date 从用户的 startDate 依次递增。
            """.formatted(poiRule, dailySlotRule(pace));
    }
    private TravelPlan enrichPlan(TravelPlan plan, GenerateRequest request, List<Poi> candidates, List<Forecast> forecasts, Set<String> excludeIds, Integer customDistanceLimitKm) {
        Map<String, Poi> byId = new HashMap<>();
        Map<String, Poi> byName = new HashMap<>();
        candidates.forEach(poi -> byId.put(poi.id(), poi));
        candidates.forEach(poi -> byName.putIfAbsent(poi.name(), poi));
        Map<String, Forecast> weatherByDate = new HashMap<>();
        forecasts.forEach(forecast -> weatherByDate.put(forecast.date(), forecast));
        List<DayPlan> enrichedDays = new ArrayList<>();
        Set<String> usedPoiIds = new HashSet<>();
        // 酒店推荐：每天一家酒店，尽量贴近当天第一个景点；最后一天沿用前一晚的酒店（当日退房），早餐再放到当天酒店附近
        Map<Integer, Accommodation> hotelsByDay = pickDailyAccommodations(plan, request, byId, byName);
        for (int dayIndex = 0; dayIndex < plan.days().size(); dayIndex++) {
            DayPlan day = plan.days().get(dayIndex);
            int dayNumber = dayIndex + 1;
            String actualDate = request.startDate().plusDays(dayIndex).toString();
            List<Activity> activities = new ArrayList<>();
            Poi previous = null;
            LocalTime previousEnd = null;
            Accommodation dayHotel = hotelsByDay.get(dayNumber);
            // 最后一天不再新订房（显示前一晚酒店、当日退房），早餐仍按前一晚入住的酒店就近安排
            Accommodation breakfastHotel = dayHotel != null ? dayHotel : hotelsByDay.get(dayNumber - 1);
            for (int activityIndex = 0; activityIndex < day.activities().size(); activityIndex++) {
                Activity activity = day.activities().get(activityIndex);
                Poi current = byId.get(activity.poiId());
                if (current == null) current = byName.get(activity.placeName());
                if (activityIndex == 0 && breakfastHotel != null) {
                    Poi nearHotel = breakfastNearHotel(breakfastHotel, usedPoiIds);
                    if (nearHotel != null) current = nearHotel;
                }
                if (activityIndex == 0 && current != null && !isBreakfastPoi(current)) {
                    Poi breakfast = nearestBreakfast(breakfastHotel, candidates, usedPoiIds);
                    if (breakfast != null) current = breakfast;
                }
                if (current != null && usedPoiIds.contains(current.id())) {
                    Poi replacement = previous == null
                            ? firstUnused(current.category(), candidates, usedPoiIds, null)
                            : nearbyReplacement(previous, current.category(), candidates, usedPoiIds, request, null);
                    if (replacement == null) replacement = firstUnused(current.category(), candidates, usedPoiIds, null);
                    if (replacement != null) current = replacement;
                }
                int effectiveDistanceLimit = customDistanceLimitKm != null ? customDistanceLimitKm * 1000 : maxLocalDistance(request);
                if (previous != null && current != null && !"景点".equals(current.category())
                        && amap.distanceMeters(previous, current) > effectiveDistanceLimit) {
                    Poi replacement = nearbyReplacement(previous, current.category(), candidates, usedPoiIds, request, excludeIds);
                    if (replacement != null) current = replacement;
                }
                if (previous != null && current == null) continue;
                // 每天第一段路从酒店出发：给「酒店 → 早餐店」也生成交通胶囊（步行/公交，按高德真实路径）
                TransportAdvice route;
                if (previous == null && current != null && breakfastHotel != null) {
                    route = amap.route(hotelAsPoi(breakfastHotel), current, request, request.destination());
                } else {
                    route = previous == null || current == null ? null : amap.route(previous, current, request, request.destination());
                }
                if (route != null && route.costMax() > route.costMin()) {
                    // 公交/打车费用按同行人数放大，区间同步缩放
                    route = new TransportAdvice(route.mode(), route.description(), route.distanceMeters(),
                            route.durationMinutes(), route.estimatedCost() * request.travelers(),
                            route.costMin() * request.travelers(), route.costMax() * request.travelers());
                }
                int activityMinutes = activityDuration(activity);
                LocalTime requestedStart = parseTime(activity.startTime(), previousEnd == null ? LocalTime.of(9, 0) : previousEnd);
                LocalTime actualStart = requestedStart;
                if (previousEnd != null) {
                    LocalTime earliest = previousEnd;
                    if (actualStart.isBefore(earliest)) actualStart = earliest;
                }
                LocalTime actualEnd = actualStart.plusMinutes(activityMinutes);
                if (actualEnd.isAfter(LocalTime.of(22, 0))) break;
                if (current != null) {
                    String reason = current.id().equals(activity.poiId()) ? activity.reason()
                            : "餐饮".equals(current.category()) && previousEnd == null && breakfastHotel != null
                            ? breakfastReason(current, breakfastHotel) : "选择上一站附近的同类高德地点，减少跨区往返和交通耗时。";
                    String effectiveType = "餐饮".equals(current.category())
                            ? (isMeal(activity) ? activity.type() : "餐饮") : "景点游览";
                    // 餐饮按高德人均价 × 同行人数；景点/门票 AI 已按同行人数合计填写，不再重复乘人数
                    int groupCost = "餐饮".equals(current.category())
                            ? Math.max(0, current.averageCost()) * request.travelers()
                            : Math.max(0, activity.estimatedCost());
                    activities.add(new Activity(formatTime(actualStart), formatTime(actualEnd), current.id(), current.name(), current.address(),
                            current.longitude(), current.latitude(), effectiveType, groupCost, reason, activity.tips(), route,
                            current.photoUrl()));
                    previous = current;
                    previousEnd = actualEnd;
                    usedPoiIds.add(current.id());
                } else {
                    activities.add(new Activity(formatTime(actualStart), formatTime(actualEnd), activity.poiId(), activity.placeName(), activity.address(),
                            activity.longitude(), activity.latitude(), activity.type(), activity.estimatedCost(), activity.reason(), activity.tips(), route,
                            activity.photoUrl()));
                    previousEnd = actualEnd;
                }
            }
            int dailyCost = activities.stream().mapToInt(activity -> activity.estimatedCost()
                    + (activity.transportFromPrevious() == null ? 0 : activity.transportFromPrevious().estimatedCost())).sum();
            enrichedDays.add(new DayPlan(dayIndex + 1, actualDate, day.theme(),
                    weather.weatherInfo(weatherByDate.get(actualDate)), activities, dailyCost, dayHotel));
        }
        List<String> notes = new ArrayList<>(plan.notes() == null ? List.of() : plan.notes());
        notes.add(amap.enabled() ? "地点来自高德开放平台，地点间显示直线距离；出发前请用地图核验实际路线与营业状态。" : "当前未配置高德地图 Key，店名和距离尚未经过地图数据校验。");
        int activityCost = enrichedDays.stream().mapToInt(DayPlan::dailyCost).sum();
        // 住宿按天计价：最后一天不留宿，只统计前 n-1 天入住的酒店
        int nights = 0, lodgingCost = 0;
        for (DayPlan enriched : enrichedDays) {
            Accommodation hotel = enriched.accommodation();
            if (hotel == null || enriched.day() >= request.days()) continue;
            nights++;
            lodgingCost += Math.max(0, hotel.pricePerNight());
        }
        int totalCost = activityCost + lodgingCost;
        Accommodation accommodation = enrichedDays.isEmpty() ? null : enrichedDays.get(0).accommodation();
        notes.add("费用按 " + request.travelers() + " 人合计；门票为公开常规票价或高德人均价的估算值，实际请以景区当日价格为准，无票价依据的活动未计入。");
        if (lodgingCost > 0) {
            notes.add("住宿按每晚一家酒店推荐（优先靠近当天第一个景点），共 " + nights + " 晚约 ¥" + lodgingCost
                    + " 计入预算；房价来自高德数据或 AI 按酒店档次估算，实际以酒店渠道报价为准。");
        } else if (accommodation != null) {
            notes.add(accommodation.pricePerNight() > 0
                    ? "当日往返行程未计入住宿费用，如需住宿可参考住宿推荐（"
                    + (accommodation.priceEstimated() ? "房价由 AI 按酒店档次估算" : "房价来自高德数据") + "）。"
                    : "住宿为高德评分较高的酒店推荐；该酒店房价暂无法估算，住宿费用未计入总额，请以酒店渠道报价为准。");
        }
        return new TravelPlan(plan.title(), plan.summary(), enrichedDays, totalCost, notes, accommodation);
    }
    /**
     * 逐天挑酒店：锚点是当天第一个景点，优先挑离它近、评分高的酒店；
     * 若前一晚的酒店离当天第一个景点在 2 公里内则直接沿用，避免天天搬行李。
     * 最后一天不新增酒店，沿用前一晚的酒店并标注「今日退房」（不计入住宿预算）。返回 key 为第几天（从 1 开始）。
     */
    private Map<Integer, Accommodation> pickDailyAccommodations(TravelPlan plan, GenerateRequest request,
                                                               Map<String, Poi> byId, Map<String, Poi> byName) {
        Map<Integer, Accommodation> result = new LinkedHashMap<>();
        if (!amap.enabled() || plan.days() == null || plan.days().isEmpty()) return result;
        int lastNight = request.days() > 1 ? Math.min(plan.days().size(), request.days()) - 1 : Math.min(plan.days().size(), 1);
        Map<Integer, Poi> picks = new LinkedHashMap<>();
        Map<Integer, Double> distances = new LinkedHashMap<>();
        Map<Integer, Boolean> reused = new LinkedHashMap<>();
        for (DayPlan day : plan.days()) {
            if (day.day() > lastNight) break;
            double[] anchor = dayAnchor(day, byId, byName);
            if (anchor == null) continue;
            Poi previousPick = picks.get(day.day() - 1);
            double[] previousPoint = previousPick == null ? null : coords(previousPick.longitude(), previousPick.latitude());
            if (previousPoint != null) {
                double km = distanceKm(anchor[1], anchor[0], previousPoint[1], previousPoint[0]);
                if (km <= 2.0) {
                    picks.put(day.day(), previousPick);
                    distances.put(day.day(), km);
                    reused.put(day.day(), true);
                    continue;
                }
            }
            Poi hotel = hotelNear(anchor, request.destination(), request.accommodationPref(), request.budgetTier());
            if (hotel == null) continue;
            double[] point = coords(hotel.longitude(), hotel.latitude());
            picks.put(day.day(), hotel);
            distances.put(day.day(), point == null ? 0 : distanceKm(anchor[1], anchor[0], point[1], point[0]));
            reused.put(day.day(), false);
        }
        if (picks.isEmpty()) return result;
        // 房价：高德多数酒店不返回房价，先一次性让模型批量估算
        Map<String, Integer> prices = estimateHotelPrices(new ArrayList<>(new LinkedHashSet<>(picks.values())), request.destination(), request.budgetTier());
        for (Map.Entry<Integer, Poi> entry : picks.entrySet()) {
            Poi hotel = entry.getValue();
            double km = distances.getOrDefault(entry.getKey(), 0.0);
            String rating = hotel.rating() > 0 ? String.format(Locale.ROOT, "%.1f", hotel.rating()) : "";
            int pricePerNight = Math.max(0, hotel.averageCost());
            boolean estimated = false;
            if (pricePerNight == 0) {
                pricePerNight = Math.max(0, prices.getOrDefault(hotel.id(), 0));
                estimated = pricePerNight > 0;
            }
            String note = (Boolean.TRUE.equals(reused.get(entry.getKey())) ? "与前一晚同一家酒店，距当天第一个景点约 " : "距当天第一个景点约 ")
                    + String.format(Locale.ROOT, "%.1f", km) + " 公里";
            if (pricePerNight > 0) {
                note += "，参考房价约 ¥" + pricePerNight + "/晚" + (estimated ? "（AI 估算）" : "（高德人均价）");
            }
            result.put(entry.getKey(), new Accommodation(hotel.id(), hotel.name(), hotel.address(), hotel.longitude(),
                    hotel.latitude(), rating, pricePerNight, estimated, hotel.photoUrl(), note));
            log.info("[Hotel] Day{} {} 选中 {} 评分 {} 距首个景点 {}km 房价 {}{}", entry.getKey(), request.destination(),
                    hotel.name(), rating, String.format(Locale.ROOT, "%.1f", km), pricePerNight, estimated ? "(AI估算)" : "");
        }
        // 最后一天（返程/退房日）不新增住宿，但沿用前一晚的酒店，保证每天都是「酒店 → 早餐 → 景点 → 午餐 → 景点 → 晚餐」
        int lastDay = plan.days().size();
        if (!result.containsKey(lastDay)) {
            Accommodation lastNightHotel = result.get(lastNight);
            if (lastNightHotel != null) {
                DayPlan lastDayPlan = plan.days().get(lastDay - 1);
                double[] lastAnchor = dayAnchor(lastDayPlan, byId, byName);
                double lastKm = 0;
                double[] hotelPoint = coords(lastNightHotel.longitude(), lastNightHotel.latitude());
                if (lastAnchor != null && hotelPoint != null) {
                    lastKm = distanceKm(lastAnchor[1], lastAnchor[0], hotelPoint[1], hotelPoint[0]);
                }
                // 房价由卡片单独展示，这里只说明退房与距离，避免重复
                String note = "前一晚入住，今日退房 · 距当天第一个景点约 " + String.format(Locale.ROOT, "%.1f", lastKm) + " 公里";
                result.put(lastDay, new Accommodation(lastNightHotel.poiId(), lastNightHotel.name(), lastNightHotel.address(),
                        lastNightHotel.longitude(), lastNightHotel.latitude(), lastNightHotel.rating(),
                        lastNightHotel.pricePerNight(), lastNightHotel.priceEstimated(), lastNightHotel.photoUrl(), note));
            }
        }
        return result;
    }

    /** 当天锚点：取当天第一个「非餐饮」环节（即第一个景点），解析不到时退化为第一个有坐标的活动。 */
    private double[] dayAnchor(DayPlan day, Map<String, Poi> byId, Map<String, Poi> byName) {
        double[] fallback = null;
        for (Activity activity : day.activities()) {
            Poi poi = byId.get(activity.poiId());
            if (poi == null) poi = byName.get(activity.placeName());
            double[] point = poi != null ? coords(poi.longitude(), poi.latitude()) : coords(activity.longitude(), activity.latitude());
            if (point == null) continue;
            // AI 给景点的 type 不一定是「景点游览」（可能是「人文历史」），所以按「是否餐饮」判断更稳
            boolean meal = poi != null ? "餐饮".equals(poi.category())
                    : activity.type() != null && activity.type().matches(".*(餐|下午茶|夜宵|美食).*");
            if (!meal) return point;
            if (fallback == null) fallback = point;
        }
        return fallback;
    }

    /** 在景点周边按距离+评分挑酒店：3 公里内没有合适房源时放宽到 6 公里，最后用城市住宿搜索兜底。 */
    private Poi hotelNear(double[] anchor, String city, String accommodationPref, String budgetTier) {
        // 住宿偏好影响搜索关键词：精品民宿搜民宿，其余按酒店搜
        String keyword = "精品民宿".equals(accommodationPref) ? "民宿" : "酒店";
        for (int radius : new int[]{3000, 6000}) {
            try {
                Poi best = chooseHotel(amap.around(anchor[0], anchor[1], radius, "100000", "住宿", keyword), anchor, accommodationPref, budgetTier);
                if (best != null) return best;
            } catch (Exception e) {
                log.warn("[Hotel] 酒店周边搜索失败（{}米）: {}", radius, e.getMessage());
            }
        }
        try {
            return chooseHotel(amap.hotels(city), anchor, accommodationPref, budgetTier);
        } catch (Exception e) {
            log.warn("[Hotel] 住宿搜索失败: {}", e.getMessage());
            return null;
        }
    }

    /**
     * 候选中先取最近的 8 家，再按「评分 × 权重 - 距离 × 权重」打分取最高。
     * 预算档位决定权重：经济更看重近和实惠（低权重给评分），品质更看重评分。
     */
    private Poi chooseHotel(List<Poi> hotels, double[] anchor, String accommodationPref, String budgetTier) {
        double ratingWeight = "品质".equals(budgetTier) ? 1.4 : "经济".equals(budgetTier) ? 0.6 : 1.0;
        double distanceWeight = "品质".equals(budgetTier) ? 0.2 : "经济".equals(budgetTier) ? 0.6 : 0.35;
        List<Poi> nearest = hotels.stream()
                .filter(poi -> poi.name() != null && !poi.name().contains("停车场") && !poi.name().contains("售票处"))
                .filter(poi -> coords(poi.longitude(), poi.latitude()) != null)
                .sorted(Comparator.comparingDouble(poi -> {
                    double[] point = coords(poi.longitude(), poi.latitude());
                    return distanceKm(anchor[1], anchor[0], point[1], point[0]);
                }))
                .limit(8)
                .toList();
        Poi best = null;
        double bestScore = -Double.MAX_VALUE;
        for (Poi hotel : nearest) {
            double[] point = coords(hotel.longitude(), hotel.latitude());
            double score = (hotel.rating() > 0 ? hotel.rating() : 4.0) * ratingWeight
                    - distanceKm(anchor[1], anchor[0], point[1], point[0]) * distanceWeight;
            if (score > bestScore) { bestScore = score; best = hotel; }
        }
        return best;
    }

    /** 批量估算多家酒店每晚房价（一次模型调用），返回 poiId → 价格；失败时逐个兜底。 */
    private Map<String, Integer> estimateHotelPrices(List<Poi> hotels, String city, String budgetTier) {
        Map<String, Integer> prices = new HashMap<>();
        List<Poi> needPrice = hotels.stream().filter(poi -> poi.averageCost() <= 0).toList();
        if (needPrice.isEmpty()) return prices;
        try {
            StringBuilder list = new StringBuilder();
            for (Poi hotel : needPrice) {
                list.append("- ").append(hotel.name()).append("｜").append(hotel.address())
                        .append("｜高德评分 ").append(hotel.rating()).append("\n");
            }
            Map<String, Object> request = new LinkedHashMap<>();
            request.put("model", model);
            request.put("temperature", 0);
            request.put("max_tokens", 320);
            request.put("enable_thinking", false);
            request.put("response_format", Map.of("type", "json_object"));
            request.put("messages", List.of(
                    Map.of("role", "system", "content", "你是酒店价格参考助手。根据酒店名称、城市、地址和高德评分，估算每家酒店标准间的常规每晚价格（人民币元，含税）。"
                            + tierHint(budgetTier)
                            + "只返回JSON：{\"hotels\":[{\"name\":\"酒店名\",\"price\":整数}]}，name 必须与输入完全一致，不确定时按同城同档次酒店的常见价格保守估计。"),
                    Map.of("role", "user", "content", "城市：" + city + "；预算档位：" + tierLabel(budgetTier) + "\n酒店：\n" + list)
            ));
            String content = cleanJson(requestCompletion(request));
            for (JsonNode node : mapper.readTree(content).path("hotels")) {
                // 模型可能把半角括号写成全角，名称先归一化再匹配
                String name = normalizeHotelName(node.path("name").asText(""));
                int price = node.path("price").asInt(0);
                if (name.isEmpty() || price <= 0) continue;
                int[] range = tierPriceRange(budgetTier);
                int finalPrice = Math.max(range[0], Math.min(range[1], price));
                needPrice.stream()
                        .filter(hotel -> normalizeHotelName(hotel.name()).equals(name)
                                || normalizeHotelName(hotel.name()).contains(name)
                                || name.contains(normalizeHotelName(hotel.name())))
                        .findFirst()
                        .ifPresent(hotel -> prices.put(hotel.id(), finalPrice));
            }
            if (prices.size() < needPrice.size()) {
                log.warn("[Hotel] 批量房价仅匹配到 {}/{} 家，原始返回: {}", prices.size(), needPrice.size(), content);
            }
        } catch (Exception e) {
            log.warn("[Hotel] 批量房价估算失败，改为逐个估算: {}", e.getMessage());
        }
        // 兜底：批量没覆盖到的酒店逐个估算，保证预算里住宿费用尽量完整
        for (Poi hotel : needPrice) {
            if (prices.containsKey(hotel.id())) continue;
            int price = estimateHotelPrice(hotel, city, budgetTier);
            if (price > 0) prices.put(hotel.id(), price);
        }
        return prices;
    }

    /** 预算档位的展示名（未选时按舒适处理）。 */
    private String tierLabel(String budgetTier) {
        return "经济".equals(budgetTier) || "品质".equals(budgetTier) ? budgetTier : "舒适";
    }

    /** 给房价估算模型的档位提示，让估算贴近用户选择的预算档位。 */
    private String tierHint(String budgetTier) {
        return switch (tierLabel(budgetTier)) {
            case "经济" -> "用户选择经济档位，按经济型连锁/快捷酒店的标准间价格估算（通常 100-300 元）。";
            case "品质" -> "用户选择品质档位，按四星级及以上高档酒店的标准间价格估算（通常 500-1500 元）。";
            default -> "用户选择舒适档位，按中档商务/舒适型酒店的标准间价格估算（通常 200-500 元）。";
        };
    }

    /** 档位对应的房价截断区间 [下限, 上限]，避免模型估出离谱价格。 */
    private int[] tierPriceRange(String budgetTier) {
        return switch (tierLabel(budgetTier)) {
            case "经济" -> new int[]{80, 400};
            case "品质" -> new int[]{400, 3000};
            default -> new int[]{150, 900};
        };
    }

    /** 名称归一化：统一全/半角括号、去掉空格与分隔符，便于和模型返回的名称对齐。 */
    private String normalizeHotelName(String name) {
        if (name == null) return "";
        return name.replace('（', '(').replace('）', ')').replace("【", "(").replace("】", ")")
                .replaceAll("[\\s·・\\-—_,，。]", "").toLowerCase(Locale.ROOT);
    }

    /** 高德未提供房价时，让模型按酒店名称/地址/评分估算每晚常规房价（按预算档位截断）。 */
    private int estimateHotelPrice(Poi hotel, String city, String budgetTier) {
        try {
            Map<String, Object> request = new LinkedHashMap<>();
            request.put("model", model);
            request.put("temperature", 0);
            request.put("max_tokens", 120);
            request.put("enable_thinking", false);
            request.put("response_format", Map.of("type", "json_object"));
            request.put("messages", List.of(
                    Map.of("role", "system", "content", "你是酒店价格参考助手。根据酒店品牌、城市、地址和高德评分，估算该酒店标准间的常规每晚价格（人民币元，含税）。"
                            + tierHint(budgetTier)
                            + "只返回JSON：{\"price\":整数}，不要解释。不确定时按同城同档次酒店的常见价格保守估计。"),
                    Map.of("role", "user", "content", "城市：" + city + "；酒店：" + hotel.name()
                            + "；地址：" + hotel.address() + "；高德评分：" + hotel.rating())
            ));
            String content = cleanJson(requestCompletion(request));
            int price = mapper.readTree(content).path("price").asInt(0);
            int[] range = tierPriceRange(budgetTier);
            if (price > 0) return Math.max(range[0], Math.min(range[1], price));
        } catch (Exception e) {
            log.warn("[Hotel] 房价估算失败: {}", e.getMessage());
        }
        return 0;
    }

    /**
     * 在酒店周边按距离由近到远找一家适合早餐的门店（高德周边搜索，sortrule=distance）。
     * 先搜 1.2 公里，没有合适的再放宽到 2.5 公里；仍未命中返回 null，由调用方走全城兜底。
     */
    private Poi breakfastNearHotel(Accommodation hotel, Set<String> usedPoiIds) {
        double[] point = coords(hotel.longitude(), hotel.latitude());
        if (point == null) return null;
        for (int radius : new int[]{1200, 2500}) {
            try {
                List<Poi> nearby = amap.around(point[0], point[1], radius, "050000", "餐饮", "早餐");
                List<Poi> candidates = nearby.stream()
                        .filter(poi -> !usedPoiIds.contains(poi.id()))
                        .filter(poi -> poi.rating() == 0 || poi.rating() >= 3.5)
                        .filter(poi -> coords(poi.longitude(), poi.latitude()) != null)
                        .sorted(Comparator.comparingDouble(poi -> {
                            double[] p = coords(poi.longitude(), poi.latitude());
                            return distanceKm(point[1], point[0], p[1], p[0]);
                        }))
                        .toList();
                if (candidates.isEmpty()) continue;
                // 周边搜索的关键词会回填到 matchedKeyword，必须按店名判断是否适合早餐
                Poi picked = candidates.stream().filter(poi -> isBreakfastName(poi.name())).findFirst()
                        .orElseGet(() -> candidates.stream().filter(poi -> !isDinnerOnlyName(poi.name())).findFirst().orElse(null));
                if (picked != null) {
                    double[] pickedPoint = coords(picked.longitude(), picked.latitude());
                    log.info("[Hotel] 早餐 {} 距酒店 {} 米（搜索半径 {} 米）", picked.name(),
                            String.format(Locale.ROOT, "%.0f",
                                    1000 * distanceKm(point[1], point[0], pickedPoint[1], pickedPoint[0])), radius);
                    return picked;
                }
            } catch (Exception e) {
                log.warn("[Hotel] 酒店周边早餐搜索失败（{}米）: {}", radius, e.getMessage());
            }
        }
        return null;
    }

    /** 全城候选里挑离酒店最近的早餐店（周边搜索没结果时兜底，避免早餐跑到几公里外）。 */
    private Poi nearestBreakfast(Accommodation hotel, List<Poi> candidates, Set<String> usedPoiIds) {
        List<Poi> breakfasts = candidates.stream()
                .filter(this::isBreakfastPoi)
                .filter(candidate -> !usedPoiIds.contains(candidate.id()))
                .filter(candidate -> coords(candidate.longitude(), candidate.latitude()) != null)
                .toList();
        if (breakfasts.isEmpty()) return null;
        double[] hotelPoint = hotel == null ? null : coords(hotel.longitude(), hotel.latitude());
        if (hotelPoint == null) return breakfasts.get(0);
        return breakfasts.stream().min(Comparator.comparingDouble(candidate -> {
            double[] point = coords(candidate.longitude(), candidate.latitude());
            return distanceKm(hotelPoint[1], hotelPoint[0], point[1], point[0]);
        })).orElse(null);
    }

    /** 早餐推荐理由：写明距酒店的步行距离，让用户一眼看到「就在酒店旁边」。 */
    private String breakfastReason(Poi breakfast, Accommodation hotel) {
        double[] a = coords(breakfast.longitude(), breakfast.latitude());
        double[] b = coords(hotel.longitude(), hotel.latitude());
        if (a == null || b == null) return "酒店附近的早餐选择，出门即可用餐。";
        return String.format(Locale.ROOT, "酒店附近约 %.1f 公里的早餐店，出门即可用餐。",
                distanceKm(b[1], b[0], a[1], a[0]));
    }

    /** 把酒店推荐转成 Poi，便于复用高德路径规划（酒店 → 早餐店/第一个地点）。 */
    private Poi hotelAsPoi(Accommodation hotel) {
        return new Poi(hotel.poiId(), hotel.name(), hotel.address(), hotel.longitude(), hotel.latitude(),
                "住宿", 0, 0, "", "", hotel.photoUrl());
    }

    private boolean isBreakfastName(String name) {
        String text = name == null ? "" : name.toLowerCase(Locale.ROOT);
        return text.matches(".*(早餐|早饭|豆花|包子|馒头|面馆|面店|面条|米线|米粉|河粉|粥|馄饨|抄手|油茶|饼|小吃|豆浆|油条|煎饺|蒸饺|糯米|汤圆).*")
                && !isDinnerOnlyName(text);
    }

    private boolean isDinnerOnlyName(String name) {
        String text = name == null ? "" : name.toLowerCase(Locale.ROOT);
        return text.matches(".*(火锅|烧烤|烤肉|冷吃|酒楼|大饭店|宴|夜宵|串串|干锅|烤鱼|黄焖鸡|麻辣烫|江湖菜|bar|酒馆).*");
    }

    private static double[] coords(String longitude, String latitude) {
        try {
            return new double[]{Double.parseDouble(longitude), Double.parseDouble(latitude)};
        } catch (Exception ignored) {
            return null;
        }
    }

    private static double distanceKm(double lat1, double lng1, double lat2, double lng2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLng = Math.toRadians(lng2 - lng1);
        double h = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2)) * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        return 6371.0 * 2 * Math.atan2(Math.sqrt(h), Math.sqrt(1 - h));
    }

    private Poi firstUnused(String category, List<Poi> candidates, Set<String> usedIds, Set<String> excludeIds) {
        return candidates.stream().filter(poi -> poi.category().equals(category) && !usedIds.contains(poi.id())
                        && (excludeIds == null || !excludeIds.contains(poi.id())))
                .findFirst().orElse(null);
    }
    private Poi nearbyReplacement(Poi previous, String category, List<Poi> candidates, Set<String> usedIds, GenerateRequest request, Set<String> excludeIds) {
        return nearbyReplacement(previous, category, candidates, usedIds, request, maxLocalDistance(request), excludeIds);
    }
    private Poi nearbyReplacement(Poi previous, String category, List<Poi> candidates, Set<String> usedIds,
                                  GenerateRequest request, int distanceLimit, Set<String> excludeIds) {
        return candidates.stream()
                .filter(poi -> poi.category().equals(category) && !usedIds.contains(poi.id()))
                .filter(poi -> excludeIds == null || !excludeIds.contains(poi.id()))
                .filter(poi -> amap.distanceMeters(previous, poi) <= distanceLimit)
                .min(Comparator.comparingInt(poi -> amap.distanceMeters(previous, poi)))
                .orElse(null);
    }
    private int maxLocalDistance(GenerateRequest request) {
        if ("PUBLIC".equals(request.arrivalTransport()) || "PUBLIC".equals(request.localTransport())) return 8_000;
        if ("DRIVE".equals(request.localTransport())) return 25_000;
        return 12_000;
    }
    private int activityDuration(Activity activity) {
        LocalTime start = parseTime(activity.startTime(), LocalTime.of(9, 0));
        LocalTime end = parseTime(activity.endTime(), start.plusMinutes(90));
        int minutes = (int) Duration.between(start, end).toMinutes();
        return Math.max(45, Math.min(minutes > 0 ? minutes : 90, 180));
    }
    private LocalTime parseTime(String value, LocalTime fallback) {
        try { return LocalTime.parse(value, DateTimeFormatter.ofPattern("H:mm")); }
        catch (Exception ignored) { return fallback; }
    }
    private String formatTime(LocalTime time) { return time.format(DateTimeFormatter.ofPattern("HH:mm")); }
    private String cleanJson(String content) {
        String text = content.trim();
        if (text.startsWith("```")) {
            text = text.replaceFirst("^```(?:json)?\\s*", "").replaceFirst("\\s*```$", "");
        }
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        return start >= 0 && end > start ? text.substring(start, end + 1) : text;
    }
    private String apiError(WebClientResponseException e) {
        String detail = e.getResponseBodyAsString();
        try {
            String message = mapper.readTree(detail).at("/error/message").asText();
            if (!message.isBlank()) detail = message;
        } catch (Exception ignored) { }
        if (e.getStatusCode().value() == 401) return "AI 密钥无效或已经过期";
        if (e.getStatusCode().value() == 429) return "AI 请求过于频繁或账户余额不足";
        return "硅基流动调用失败（" + e.getStatusCode().value() + "）：" + detail;
    }
    private boolean isTimeout(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof TimeoutException || current.getClass().getSimpleName().contains("Timeout")) return true;
            current = current.getCause();
        }
        return false;
    }
}