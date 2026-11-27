package com.example.travel.map;

import com.example.travel.plan.TravelModels.GenerateRequest;
import com.example.travel.plan.TravelModels.TransportAdvice;
import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 高德开放平台服务封装。
 *
 * <p>覆盖三类调用：
 * <ul>
 *   <li>POI 搜索（景点/餐饮候选池，供 AI 生成时筛选真实地点）；</li>
 *   <li>路径规划（地铁/公交/驾车步行，用于估算段间交通时间与费用）；</li>
 *   <li>实景图直链（扩展字段 extensions=all 时一并取回）。</li>
 * </ul>
 * 未配置 key 时 {@link #enabled()} 返回 false，上层调用方应静默降级。</p>
 */
@Service
public class AmapService {
    private static final Logger log = LoggerFactory.getLogger(AmapService.class);

    /**
     * 高德 POI。{@code photoUrl} 是实景图直链（extensions=all 时返回），可能为空。
     */
    public record Poi(String id, String name, String address, String longitude, String latitude,
                      String category, double rating, int averageCost, String matchedKeyword, String typecode,
                      String photoUrl) { }

    private final WebClient client;
    private final String key;
    /** 简单的节流时间戳（单位 ms），避免触发高德免费配额风控。 */
    private long lastRequestAt;
    /** 城市 + 关键词 → 候选 POI 池的 15 分钟短缓存。 */
    private final Map<String, CacheEntry<List<Poi>>> candidateCache = new ConcurrentHashMap<>();
    private static final long CACHE_MILLIS = Duration.ofMinutes(15).toMillis();
    private record CacheEntry<T>(T value, long expiresAt) { }

    public AmapService(WebClient.Builder builder, @Value("${app.amap.base-url}") String baseUrl,
                       @Value("${app.amap.key:}") String key) {
        this.client = builder.baseUrl(baseUrl).build();
        this.key = key;
    }

    /** 未配置 key 时所有外部调用均应跳过。 */
    public boolean enabled() { return key != null && !key.isBlank(); }

    private static final Set<String> ATTRACTION_TYPECODE_QUALITY = Set.of(
            "110200", "110201", "110202", "110203", "110204", "110205", "110206",
            "110207", "110208", "110209", "110210", "110211", "110212", "110213",
            "110102", "110103", "110104"
    );
    private static final Set<String> ATTRACTION_TYPECODE_NOISE = Set.of(
            "110100", "110101", "110105"
    );

    /** 旅行偏好 → 景点补搜关键词（当地美食走餐饮关键词，不在此列）。 */
    private static final Map<String, List<String>> INTEREST_KEYWORDS = Map.of(
            "历史人文", List.of("博物馆", "纪念馆", "古镇"),
            "自然风光", List.of("风景区", "湿地公园", "森林公园"),
            "亲子体验", List.of("游乐园", "动物园", "科技馆"),
            "摄影漫步", List.of("观景台", "创意园", "特色街区")
    );

    public List<Poi> candidates(String city, List<String> foodKeywords) {
        return candidates(city, foodKeywords, List.of());
    }

    /** 按城市+美食关键词+旅行偏好搜候选：兴趣命中的地点前置，让不同偏好拿到不同的候选池。 */
    public List<Poi> candidates(String city, List<String> foodKeywords, List<String> interests) {
        if (!enabled()) return List.of();
        List<String> interestList = interests == null ? List.of() : interests;
        String cacheKey = city + "|" + String.join(",", foodKeywords) + "|" + String.join(",", interestList);
        CacheEntry<List<Poi>> cached = candidateCache.get(cacheKey);
        if (cached != null && cached.expiresAt() > System.currentTimeMillis()) return cached.value();

        List<Poi> attractionRaw = new ArrayList<>();
        attractionRaw.addAll(search(city, "110200", "景点", "", 25));
        attractionRaw.addAll(search(city, "110000", "景点", "景点", 25));
        List<Poi> attractions = attractionRaw.stream()
                .filter(poi -> !ATTRACTION_TYPECODE_NOISE.contains(primaryTc(poi.typecode())))
                .filter(poi -> ATTRACTION_TYPECODE_QUALITY.contains(primaryTc(poi.typecode()))
                        || poi.rating() >= 3.5
                        || poi.typecode().isBlank())
                .collect(java.util.stream.Collectors.toMap(Poi::id, poi -> poi, (a, b) -> a, LinkedHashMap::new))
                .values().stream()
                .sorted(Comparator
                        .comparing((Poi p) -> ATTRACTION_TYPECODE_QUALITY.contains(primaryTc(p.typecode()))).reversed()
                        .thenComparing(Comparator.comparingDouble(Poi::rating).reversed()))
                .limit(20).toList();

        // 兴趣补搜：按偏好的关键词额外搜景点（110000 风景名胜 + 140000 科教文化 + 080000 体育休闲），
        // 命中的地点排在候选池最前面，保证"选什么兴趣就看到什么类型的去处理"
        Set<String> interestWords = new LinkedHashSet<>();
        List<Poi> interestMatches = new ArrayList<>();
        Set<String> seenIds = attractions.stream().map(Poi::id).collect(java.util.stream.Collectors.toSet());
        for (String interest : interestList) {
            for (String keyword : INTEREST_KEYWORDS.getOrDefault(interest, List.of())) {
                interestWords.add(keyword);
                try {
                    List<Poi> found = search(city, "110000|140000|080000", "景点", keyword, 6);
                    int added = 0;
                    for (Poi poi : found) {
                        if (poi.name().contains("停车场") || poi.name().contains("售票处")) continue;
                        if (seenIds.add(poi.id())) { interestMatches.add(poi); added++; }
                    }
                    if (added > 0) log.info("[Amap] 兴趣[{}] 关键词[{}] 补入 {} 个候选", interest, keyword, added);
                } catch (Exception e) {
                    log.warn("[Amap] 兴趣[{}] 关键词[{}] 补搜失败：{}", interest, keyword, e.getMessage());
                }
            }
        }

        log.info("[Amap] {} 景点候选: {}", city, attractions.stream().map(p -> p.name() + "(" + primaryTc(p.typecode()) + ")").toList());

        List<Poi> result = new ArrayList<>();
        // 兴趣命中的候选前置（matchedKeyword 标记了命中的关键词），提示词也会要求优先安排
        interestMatches.stream().limit(12).forEach(result::add);
        result.addAll(attractions);
        List<Poi> food = new ArrayList<>(search(city, "050000", "餐饮", "", 8));
        food.addAll(search(city, "050000", "餐饮", "早餐", 8));
        if (interestList.contains("当地美食")) {
            food.addAll(search(city, "050000", "餐饮", "美食街", 6));
            food.addAll(search(city, "050000", "餐饮", "老字号", 6));
        }
        for (String keyword : foodKeywords.stream().limit(4).toList()) {
            food.addAll(search(city, "050000", "餐饮", keyword, 5));
        }
        food.stream().collect(java.util.stream.Collectors.toMap(Poi::id, poi -> poi, (a, b) -> a, LinkedHashMap::new))
                .values().stream().sorted(Comparator
                        .comparing((Poi poi) -> !poi.matchedKeyword().isBlank()).reversed()
                        .thenComparing(Comparator.comparingDouble(Poi::rating).reversed()))
                .limit(24).forEach(result::add);
        List<Poi> value = List.copyOf(result);
        candidateCache.put(cacheKey, new CacheEntry<>(value, System.currentTimeMillis() + CACHE_MILLIS));
        return value;
    }

    private static String primaryTc(String typecode) {
        if (typecode == null || typecode.isBlank()) return "";
        return typecode.split("\\|")[0];
    }

    private List<Poi> search(String city, String types, String category, String keywords, int offset) {
        JsonNode root = withQuotaRetry(() -> client.get().uri(builder -> builder.path("/v3/place/text")
                                .queryParam("key", key).queryParam("city", city).queryParam("citylimit", true)
                                .queryParam("keywords", keywords).queryParam("types", types).queryParam("offset", offset).queryParam("page", 1)
                                .queryParam("extensions", "all").build())
                        .retrieve().bodyToMono(JsonNode.class).block(Duration.ofSeconds(15)), "地点搜索");
        ensureSuccess(root, "地点搜索");
        List<Poi> pois = new ArrayList<>();
        for (JsonNode node : root.path("pois")) {
            Poi poi = toPoi(node, category, keywords);
            if (poi != null) pois.add(poi);
        }
        return pois;
    }

    /** 住宿候选：高德住宿服务类 POI（酒店/民宿），带评分、人均价与实景图。 */
    public List<Poi> hotels(String city) {
        if (!enabled()) return List.of();
        List<Poi> all = new ArrayList<>();
        all.addAll(search(city, "100000", "住宿", "酒店", 25));
        all.addAll(search(city, "100000", "住宿", "民宿", 10));
        return all.stream()
                .filter(poi -> !poi.name().contains("停车场") && !poi.name().contains("售票处"))
                .filter(poi -> poi.rating() > 0 || poi.averageCost() > 0)
                .collect(java.util.stream.Collectors.toMap(Poi::id, poi -> poi, (a, b) -> a, LinkedHashMap::new))
                .values().stream()
                .sorted(Comparator.comparingDouble(Poi::rating).reversed())
                .limit(20).toList();
    }

    /** 指定坐标周边搜索（用于把早餐安排到酒店附近），按距离由近到远返回。 */
    public List<Poi> around(double longitude, double latitude, int radiusMeters, String types,
                            String category, String keywords) {
        if (!enabled()) return List.of();
        JsonNode root = withQuotaRetry(() -> client.get().uri(builder -> builder.path("/v3/place/around")
                        .queryParam("key", key).queryParam("location", longitude + "," + latitude)
                        .queryParam("types", types).queryParam("keywords", keywords)
                        .queryParam("radius", radiusMeters).queryParam("sortrule", "distance")
                        .queryParam("offset", 25).queryParam("page", 1).queryParam("extensions", "all").build())
                .retrieve().bodyToMono(JsonNode.class).block(Duration.ofSeconds(15)), "周边搜索");
        ensureSuccess(root, "周边搜索");
        List<Poi> pois = new ArrayList<>();
        for (JsonNode node : root.path("pois")) {
            Poi poi = toPoi(node, category, keywords);
            if (poi != null) pois.add(poi);
        }
        return pois;
    }

    /** 按任意关键词搜索指定类目（用于把用户补充需求里点名的地点补进候选池）。 */
    public List<Poi> searchKeyword(String city, String types, String category, String keyword, int offset) {
        return search(city, types, category, keyword, offset);
    }

    private Poi toPoi(JsonNode node, String category, String keywords) {
        String[] location = node.path("location").asText().split(",");
        if (location.length != 2 || node.path("name").asText().isBlank()) return null;
        return new Poi(node.path("id").asText(), node.path("name").asText(), text(node.path("address")),
                location[0], location[1], category, number(node.at("/biz_ext/rating")),
                (int) Math.round(number(node.at("/biz_ext/cost"))), keywords,
                text(node.path("typecode")), firstPhoto(node));
    }

    /** 取第一张实景图（含游客上传的评论图）；高德对部分餐饮/小店的返回为空数组，交给前端降级。 */
    private String firstPhoto(JsonNode node) {
        JsonNode photos = node.path("photos");
        if (!photos.isArray() || photos.isEmpty()) return "";
        String url = text(photos.get(0).path("url"));
        return url.startsWith("http") ? url : "";
    }

    private double number(JsonNode node) {
        try { return Double.parseDouble(node.asText("0")); } catch (NumberFormatException ignored) { return 0; }
    }

    /**
     * 站点间真实路径规划：步行 &lt; 1.5km 直接判步行，其余按用户市内交通偏好调
     * 高德路径规划 API（公交 / 驾车）。任何失败都降级为直线估算，绝不阻塞生成流程。
     * <p>费用以区间返回：公交为高德估算票价到各段线路票价之和，打车按计价上下浮动。</p>
     */
    public TransportAdvice route(Poi from, Poi to, GenerateRequest request, String city) {
        if (!enabled() || from == null || to == null) return null;
        int straight = straightDistance(from, to);
        try {
            if (straight < WALK_THRESHOLD) return routeWalking(from, to);
            if ("DRIVE".equals(request.localTransport())) return routeDriving(from, to);
            if ("PUBLIC".equals(request.localTransport())) return routeTransit(from, to, city);
            // 灵活模式：短途打车更省时，长途公交更划算
            return straight <= 6000 ? routeDriving(from, to) : routeTransit(from, to, city);
        } catch (RuntimeException e) {
            log.warn("[Amap] 路径规划降级为直线估算: {} -> {} 原因: {}", from.name(), to.name(), e.getMessage());
            return fallbackRoute(from, to, straight, request);
        }
    }

    private static final int WALK_THRESHOLD = 1500;

    private TransportAdvice routeWalking(Poi from, Poi to) {
        JsonNode path = atFirstPath("/v3/direction/walking", from, to, "步行路线规划");
        int distance = path.path("distance").asInt();
        int minutes = secondsToMinutes(path.path("duration").asInt());
        return new TransportAdvice("步行",
                from.name() + " → " + to.name() + "，步行" + formatDistance(distance),
                distance, minutes, 0, 0, 0);
    }

    private TransportAdvice routeDriving(Poi from, Poi to) {
        JsonNode root = withQuotaRetry(() -> client.get().uri(builder -> builder.path("/v3/direction/driving")
                        .queryParam("key", key)
                        .queryParam("origin", from.longitude() + "," + from.latitude())
                        .queryParam("destination", to.longitude() + "," + to.latitude())
                        .queryParam("strategy", 0).build())
                .retrieve().bodyToMono(JsonNode.class).block(Duration.ofSeconds(15)), "驾车路线规划");
        ensureSuccess(root, "驾车路线规划");
        JsonNode path = root.at("/route/paths/0");
        int distance = path.path("distance").asInt();
        int minutes = secondsToMinutes(path.path("duration").asInt());
        int taxi = Math.max(10, (int) Math.round(path.path("taxi_cost").asDouble(taxiCost(distance))));
        String description = from.name() + " → " + to.name() + "，打车" + formatDistance(distance);
        return new TransportAdvice("打车/驾车", description, distance, minutes, taxi,
                (int) Math.round(taxi * 0.9), (int) Math.round(taxi * 1.2));
    }

    private TransportAdvice routeTransit(Poi from, Poi to, String city) {
        JsonNode root = withQuotaRetry(() -> client.get().uri(builder -> builder.path("/v3/direction/transit/integrated")
                        .queryParam("key", key).queryParam("city", city)
                        .queryParam("origin", from.longitude() + "," + from.latitude())
                        .queryParam("destination", to.longitude() + "," + to.latitude()).build())
                .retrieve().bodyToMono(JsonNode.class).block(Duration.ofSeconds(15)), "公交路线规划");
        ensureSuccess(root, "公交路线规划");
        JsonNode transit = root.at("/route/transits/0");
        int distance = root.at("/route/distance").asInt(straightDistance(from, to));
        int minutes = secondsToMinutes(transit.path("duration").asInt());
        // 票价区间全部来自高德：cost 为高德估算总花费，各段线路 price 为上车票价，
        // 每换乘一条线路要再买一次票，因此区间 = [高德估算, 各段票价之和]
        int cost = (int) Math.ceil(transit.path("cost").asDouble(0));
        List<Integer> prices = buslinePrices(transit);
        int min = cost > 0 ? cost : (prices.isEmpty() ? 2 : Collections.min(prices));
        int max = prices.isEmpty() ? min + 2 : Math.max(min + 1, prices.stream().mapToInt(Integer::intValue).sum());
        String lines = transitLines(transit);
        String description = from.name() + " → " + to.name()
                + (lines.isBlank() ? "" : " · " + lines);
        return new TransportAdvice("公交/地铁", description, distance, minutes, (min + max) / 2, min, max);
    }

    /** 规划失败时的兜底：直线距离估算，费用区间放宽以覆盖真实路径绕行。 */
    private TransportAdvice fallbackRoute(Poi from, Poi to, int straight, GenerateRequest request) {
        String mode = straight < WALK_THRESHOLD ? "步行"
                : "DRIVE".equals(request.localTransport()) ? "打车/驾车"
                : "PUBLIC".equals(request.localTransport()) ? "公交/地铁"
                : straight <= 6000 ? "打车/驾车" : "公交/地铁";
        String description = from.name() + " → " + to.name() + "，直线约" + formatDistance(straight) + "（实测路线请以地图为准）";
        return mode.equals("步行")
                ? new TransportAdvice(mode, description, straight, Math.round(straight / 80f / 60f) + 1, 0, 0, 0)
                : new TransportAdvice(mode, description, straight, 0, 0, 0, 0);
    }

    /** walking 接口返回结构与其余两个不同，单独取 paths[0]。 */
    private JsonNode atFirstPath(String apiPath, Poi from, Poi to, String action) {
        JsonNode root = withQuotaRetry(() -> client.get().uri(builder -> builder.path(apiPath)
                        .queryParam("key", key)
                        .queryParam("origin", from.longitude() + "," + from.latitude())
                        .queryParam("destination", to.longitude() + "," + to.latitude()).build())
                .retrieve().bodyToMono(JsonNode.class).block(Duration.ofSeconds(15)), action);
        ensureSuccess(root, action);
        JsonNode path = root.at("/route/paths/0");
        if (path.isMissingNode()) throw new IllegalStateException("高德" + action + "无可用路线");
        return path;
    }

    /** 从公交方案里提取乘坐的线路名（地铁2号线 → 7号线），最多三段避免描述过长；先去掉起终点括号后缀再去重，同一线路的多个上车点变体只显示一次。 */
    private String transitLines(JsonNode transit) {
        List<String> names = new ArrayList<>();
        for (JsonNode segment : transit.path("segments")) {
            for (JsonNode line : segment.at("/bus/buslines")) {
                String name = text(line.path("name"));
                int paren = name.indexOf('(');
                if (paren > 0) name = name.substring(0, paren).trim();
                if (name.isBlank() || names.contains(name)) continue;
                names.add(name);
            }
        }
        return names.stream().limit(3).reduce((a, b) -> a + " → " + b).orElse("");
    }

    /** 收集各段公交/地铁线路的票价（busline.price，高德未返回时为空列表）；同一线路的多个变体只计一次票价。 */
    private List<Integer> buslinePrices(JsonNode transit) {
        List<Integer> prices = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (JsonNode segment : transit.path("segments")) {
            for (JsonNode line : segment.at("/bus/buslines")) {
                String name = text(line.path("name"));
                int paren = name.indexOf('(');
                if (paren > 0) name = name.substring(0, paren).trim();
                if (name.isBlank() || !seen.add(name)) continue;
                int price = (int) Math.round(line.path("price").asDouble(0));
                if (price > 0) prices.add(price);
            }
        }
        return prices;
    }

    private int secondsToMinutes(int seconds) {
        return seconds <= 0 ? 0 : Math.max(1, Math.round(seconds / 60f));
    }

    public int distanceMeters(Poi from, Poi to) {
        return straightDistance(from, to);
    }

    private void ensureSuccess(JsonNode root, String action) {
        if (root == null || !"1".equals(root.path("status").asText())) {
            throw new IllegalStateException("高德" + action + "失败：" + (root == null ? "无响应" : root.path("info").asText()));
        }
    }

    private JsonNode withQuotaRetry(java.util.function.Supplier<JsonNode> request, String action) {
        JsonNode result = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            throttle();
            result = request.get();
            if (result == null || !"CUQPS_HAS_EXCEEDED_THE_LIMIT".equals(result.path("info").asText())) {
                return result;
            }
            pause(700L * (attempt + 1));
        }
        throw new IllegalStateException("高德" + action + "请求过于频繁，请稍后重试");
    }

    private synchronized void throttle() {
        long waitMillis = 400 - (System.currentTimeMillis() - lastRequestAt);
        if (waitMillis > 0) pause(waitMillis);
        lastRequestAt = System.currentTimeMillis();
    }

    private void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("高德请求被中断", e);
        }
    }

    private String text(JsonNode node) { return node.isTextual() ? node.asText() : ""; }
    private int taxiCost(int distance) { return Math.max(10, 10 + Math.max(0, distance - 3000) / 1000 * 2); }
    private String formatDistance(int meters) { return meters < 1000 ? meters + "米" : String.format(Locale.ROOT, "%.1f公里", meters / 1000.0); }
    private int straightDistance(Poi a, Poi b) {
        double lat1 = Math.toRadians(Double.parseDouble(a.latitude()));
        double lat2 = Math.toRadians(Double.parseDouble(b.latitude()));
        double dLat = lat2 - lat1;
        double dLon = Math.toRadians(Double.parseDouble(b.longitude()) - Double.parseDouble(a.longitude()));
        double h = Math.sin(dLat / 2) * Math.sin(dLat / 2) + Math.cos(lat1) * Math.cos(lat2) * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        return (int) Math.round(6371000 * 2 * Math.atan2(Math.sqrt(h), Math.sqrt(1 - h)));
    }
}