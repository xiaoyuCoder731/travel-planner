package com.example.travel.companion;

import com.example.travel.plan.PlanBudget;
import com.example.travel.plan.PlanLookup;
import com.example.travel.plan.TravelModels.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * AI 伴游：把完整行程压缩为上下文后提问，模型只回答与这份攻略相关的问题。
 * 未启用 AI 时自动降级为基于行程数据的离线回答，因此无 Key 也能完整体验。
 */
@Service
public class CompanionService {
    /** 上下文里的单轮对话；role 为 user/assistant。 */
    public record ChatTurn(String role, String content) {}
    /** 伴游请求：一个新问题 + 最多 12 轮历史对话（防止 token 爆掉）。 */
    public record AskRequest(@NotBlank @Size(max = 300) String question,
                             @Size(max = 12) List<ChatTurn> history) {}
    /** AI 回答：包含文本、回答模式（ai/offline）以及建议追问。 */
    public record Answer(String answer, String mode, List<String> suggestions) {}

    private static final List<String> SUGGESTIONS = List.of(
            "这趟行程大概要花多少钱？",
            "哪天最适合带老人小孩？",
            "下雨的话怎么调整？",
            "帮我把餐饮安排列出来");

    private static final Pattern DAY_PATTERN = Pattern.compile("(?:第\\s*)([1-9]|10)\\s*天|[Dd]([1-9]|10)");

    private final PlanLookup lookup;
    private final ObjectMapper mapper;
    private final WebClient client;
    private final String model;
    private final int timeoutSeconds;

    public CompanionService(PlanLookup lookup, ObjectMapper mapper,
                            @Value("${app.ai.enabled:false}") boolean enabled,
                            @Value("${app.ai.base-url:https://api.siliconflow.cn/v1}") String baseUrl,
                            @Value("${app.ai.api-key:}") String apiKey,
                            @Value("${app.ai.model:Qwen/Qwen3-8B}") String model,
                            @Value("${app.ai.timeout-seconds:180}") int timeoutSeconds) {
        this.lookup = lookup;
        this.mapper = mapper;
        this.model = model;
        this.timeoutSeconds = Math.min(Math.max(timeoutSeconds, 20), 90);
        // 独立构建 WebClient，避免与 OpenAiTravelService 共享同一个 Builder 实例互相覆盖配置
        this.client = enabled && apiKey != null && !apiKey.isBlank()
                ? WebClient.builder().baseUrl(baseUrl)
                    .defaultHeader("Authorization", "Bearer " + apiKey).build()
                : null;
    }

    public Answer ask(Long userId, Long planId, AskRequest request) {
        PlanDetail detail = lookup.detail(lookup.requireOwned(userId, planId));
        String question = request.question().trim();
        if (client == null) {
            return new Answer(localAnswer(detail, question), "local", SUGGESTIONS);
        }
        try {
            return new Answer(callModel(detail, question, request.history()), "ai", SUGGESTIONS);
        } catch (Exception e) {
            String fallback = "模型暂时不可用，已切换为离线伴游。\n\n" + localAnswer(detail, question);
            return new Answer(fallback, "local", SUGGESTIONS);
        }
    }

    private String callModel(PlanDetail detail, String question, List<ChatTurn> history) {
        List<Map<String, String>> messages = new ArrayList<>();
        messages.add(Map.of("role", "system", "content", systemPrompt(detail)));
        if (history != null) {
            int from = Math.max(0, history.size() - 6);
            for (ChatTurn turn : history.subList(from, history.size())) {
                if (turn == null || turn.content() == null || turn.content().isBlank()) continue;
                String role = "assistant".equals(turn.role()) ? "assistant" : "user";
                messages.add(Map.of("role", role, "content", turn.content().substring(0, Math.min(500, turn.content().length()))));
            }
        }
        messages.add(Map.of("role", "user", "content", question));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("temperature", 0.5);
        body.put("max_tokens", 700);
        body.put("messages", messages);

        JsonNode response = client.post().uri("/chat/completions")
                .contentType(MediaType.APPLICATION_JSON).bodyValue(body)
                .retrieve().bodyToMono(JsonNode.class).block(Duration.ofSeconds(timeoutSeconds));
        String content = response == null ? "" : response.at("/choices/0/message/content").asText();
        if (content.isBlank()) throw new IllegalStateException("模型未返回内容");
        return content.trim();
    }

    private String systemPrompt(PlanDetail detail) {
        return """
                你是「旅策」的 AI 伴游，只回答与用户当前这份旅行攻略相关的问题。
                严格依据下面给出的行程事实作答，不得虚构票价、营业时间、天气或地点；
                行程里没有的信息要如实说明，并给出可执行的通用建议。
                用简体中文，语气自然亲切，分点作答，控制在 300 字以内。
                涉及费用时说明是「同行人合计」还是「人均」，避免误导。

                ===== 当前攻略 =====
                %s
                ===== 攻略结束 =====
                """.formatted(context(detail));
    }

    /** 压缩成纯文本上下文，只保留回答所需的字段，避免把坐标与大段 JSON 塞进 prompt。 */
    private String context(PlanDetail detail) {
        GenerateRequest r = detail.request();
        TravelPlan p = detail.plan();
        StringBuilder sb = new StringBuilder();
        sb.append("标题：").append(p.title()).append("\n")
          .append("摘要：").append(p.summary()).append("\n")
          .append("目的地：").append(r.destination())
          .append("；出发日期：").append(r.startDate())
          .append("；天数：").append(r.days())
          .append("；同行人数：").append(r.travelers())
          .append("；节奏：").append(r.pace())
          .append("；兴趣：").append(r.interests() == null ? "无" : String.join("、", r.interests()))
          .append("；补充要求：").append(r.requirements() == null ? "无" : r.requirements()).append("\n");
        PlanBudget.Summary cost = PlanBudget.of(p);
        sb.append("费用（同行人合计）：总计 ").append(cost.total()).append(" 元，其中交通 ")
          .append(cost.transport()).append("、门票 ").append(cost.tickets()).append("、餐饮 ").append(cost.food());
        if (cost.lodging() > 0) sb.append("、住宿 ").append(cost.lodging()).append("（").append(cost.nights()).append(" 晚）");
        sb.append("；人均约 ").append(cost.perPerson(r.travelers())).append(" 元\n");
        if (p.days() != null) {
            for (DayPlan day : p.days()) {
                sb.append("D").append(day.day()).append(" ").append(day.date())
                  .append("｜主题：").append(day.theme())
                  .append("｜当日合计约 ").append(day.dailyCost()).append(" 元");
                if (day.weather() != null) {
                    sb.append("｜天气：").append(day.weather().dayWeather())
                      .append(" ").append(day.weather().minTemperature()).append("-")
                      .append(day.weather().maxTemperature()).append("℃");
                }
                sb.append("\n");
                if (day.activities() != null) {
                    for (Activity a : day.activities()) {
                        sb.append("  ").append(a.startTime()).append("-").append(a.endTime()).append(" ")
                          .append(a.placeName()).append("（").append(a.type()).append("，约 ")
                          .append(a.estimatedCost()).append(" 元）｜").append(a.reason())
                          .append("｜提示：").append(a.tips()).append("\n");
                    }
                }
            }
        }
        if (p.notes() != null) sb.append("出发前提醒：").append(String.join("；", p.notes())).append("\n");
        if (sb.length() > 7000) sb.setLength(7000);
        return sb.toString();
    }

    /** 离线降级：按问题关键词从真实行程数据里组织答案，不是固定占位文案。 */
    private String localAnswer(PlanDetail detail, String question) {
        TravelPlan plan = detail.plan();
        List<DayPlan> days = plan.days() == null ? List.of() : plan.days();
        String head = "【离线伴游 · 依据当前攻略数据】\n";

        if (contains(question, "预算", "花", "钱", "费用", "多少钱", "贵", "成本", "几元")) {
            PlanBudget.Summary cost = PlanBudget.of(plan);
            int travelers = Math.max(1, detail.request().travelers());
            StringBuilder sb = new StringBuilder(head)
                    .append("「").append(plan.title()).append("」预计合计约 ").append(cost.total())
                    .append(" 元（").append(travelers).append(" 人同行，人均约 ").append(cost.perPerson(travelers)).append(" 元）。构成：交通 ")
                    .append(cost.transport()).append("、门票 ").append(cost.tickets()).append("、餐饮 ").append(cost.food());
            if (cost.lodging() > 0) sb.append("、住宿 ").append(cost.lodging()).append("（").append(cost.nights()).append(" 晚）");
            sb.append("。逐日：\n");
            for (DayPlan day : days) {
                int dayTransport = 0;
                if (day.activities() != null) {
                    for (Activity a : day.activities()) {
                        if (a.transportFromPrevious() != null) dayTransport += Math.max(0, a.transportFromPrevious().estimatedCost());
                    }
                }
                int dayLodging = day.accommodation() == null ? 0 : Math.max(0, day.accommodation().pricePerNight());
                sb.append("· D").append(day.day()).append("（").append(day.date()).append("）：约 ")
                  .append(day.dailyCost() + dayTransport + dayLodging).append(" 元\n");
            }
            return sb.append("\n想压预算，优先调整餐饮与景点门票；开启 AI 模式后我可以逐项给建议。").toString();
        }

        if (contains(question, "天气", "下雨", "降雨", "降温", "冷", "热", "穿", "伞")) {
            StringBuilder sb = new StringBuilder(head).append("各日天气：\n");
            for (DayPlan day : days) {
                WeatherInfo w = day.weather();
                sb.append("· D").append(day.day()).append(" ").append(day.date()).append("：")
                  .append(w == null ? "暂无预报，临近出发请重新确认"
                          : w.dayWeather() + " / " + w.nightWeather() + " " + w.minTemperature()
                            + "-" + w.maxTemperature() + "℃ · " + w.advice())
                  .append("\n");
            }
            return sb.append("\n遇到降雨时，建议把当天室外景点替换为博物馆、商圈等室内活动，并保留半天机动时间。").toString();
        }

        if (contains(question, "吃", "餐", "美食", "辣", "素食", "餐厅", "小吃")) {
            StringBuilder sb = new StringBuilder(head).append("行程里的餐饮安排：\n");
            for (DayPlan day : days) {
                if (day.activities() == null) continue;
                for (Activity a : day.activities()) {
                    if (contains(String.valueOf(a.type()), "早餐", "午餐", "晚餐", "餐饮", "美食")) {
                        sb.append("· D").append(day.day()).append(" ").append(a.startTime())
                          .append(" ").append(a.placeName()).append("（约 ").append(a.estimatedCost())
                          .append(" 元）").append("\n");
                    }
                }
            }
            return sb.append("\n饮食禁忌可在「补充要求」里写明，重新生成时会一并考虑。").toString();
        }

        Matcher matcher = DAY_PATTERN.matcher(question);
        if (matcher.find()) {
            int dayNumber = Integer.parseInt(matcher.group(1) != null ? matcher.group(1) : matcher.group(2));
            for (DayPlan day : days) {
                if (day.day() != dayNumber) continue;
                StringBuilder sb = new StringBuilder(head).append("D").append(dayNumber)
                        .append("（").append(day.date()).append("）主题：").append(day.theme()).append("\n");
                if (day.activities() != null) {
                    for (Activity a : day.activities()) {
                        sb.append("· ").append(a.startTime()).append("-").append(a.endTime()).append(" ")
                          .append(a.placeName()).append("｜").append(a.reason()).append("\n");
                    }
                }
                return sb.append("当日合计约 ").append(day.dailyCost()).append(" 元。").toString();
            }
        }

        if (contains(question, "老人", "小孩", "亲子", "带娃", "轻松", "爬坡", "累", "行动不便", "适合")) {
            DayPlan easiest = days.stream().min((a, b) ->
                    Integer.compare(a.activities() == null ? 0 : a.activities().size(),
                                    b.activities() == null ? 0 : b.activities().size())).orElse(null);
            StringBuilder sb = new StringBuilder(head);
            if (easiest != null) {
                sb.append("相对最轻松的是 D").append(easiest.day()).append("（").append(easiest.theme())
                  .append("）。");
            }
            return sb.append("带老人或小孩出行时建议：每天保留 1-2 小时午休，避免连续安排爬坡与长距离换乘；")
                     .append("优先选择有室内休息区的景点，并把「少走路、少爬坡」写进补充要求重新生成。")
                     .toString();
        }

        return head + "这是「" + plan.title() + "」，共 " + days.size() + " 天、"
                + detail.request().travelers() + " 人同行，预计合计约 " + PlanBudget.of(plan).total() + " 元。\n"
                + "你可以问我：某一天的安排、费用构成、天气应对、餐饮清单、亲子与老人友好度。\n"
                + "当前为离线回答；在 IDEA 或 start-ai.cmd 中启用 AI 模式后，我会结合整份行程做更具体的追问解答。";
    }

    private static boolean contains(String value, String... keywords) {
        if (value == null) return false;
        for (String keyword : keywords) if (value.contains(keyword)) return true;
        return false;
    }
}