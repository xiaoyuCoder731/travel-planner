package com.example.travel.weather;

import com.example.travel.plan.TravelModels.WeatherInfo;
import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 和风天气（devapi）七天天气预报封装。
 *
 * <p>返回的 {@link Forecast} 直接作为旅行规划的输入数据：
 * AI 会在每日行程里提醒「有雨时带伞」「高温时避峰」。
 * 未配置 key 时 {@code forecasts} 返回空列表，上层调用静默降级。
 * <p>注意：当前使用 .block() 同步调用 WebClient；高并发场景建议改为异步。
 */
@Service
public class QWeatherService {
    private static final Logger log = LoggerFactory.getLogger(QWeatherService.class);

    /**
     * 单日预报：昼夜天气、最高/最低温、风向风力、降水概率pop。
     * precip字段在和风API中为降水量，降水概率字段为pop。
     */
    public record Forecast(String date, String dayWeather, String nightWeather, String maxTemperature,
                           String minTemperature, String dayWind, String windScale, String pop) { }

    private final WebClient client;
    private final String key;
    /** 按城市名缓存预报，TTL 30分钟，避免反复消耗和风免费额度。 */
    private final Map<String, CacheEntry> cache = new ConcurrentHashMap<>();
    private record CacheEntry(List<Forecast> forecasts, long expiresAt) { }

    public QWeatherService(WebClient.Builder builder,
                           @Value("${app.qweather.host}") String host,
                           @Value("${app.qweather.key:}") String key) {
        this.client = builder
                .baseUrl(normalizeHost(host))
                .defaultHeader("X-QW-Api-Key", key)
                .build();
        this.key = key;
    }

    public boolean enabled() {
        return key != null && !key.isBlank();
    }

    public List<Forecast> forecasts(String city) {
        if (!enabled()) {
            log.debug("和风天气key未配置，跳过天气查询");
            return List.of();
        }

        CacheEntry cached = cache.get(city);
        if (cached != null && cached.expiresAt() > System.currentTimeMillis()) {
            log.debug("命中天气缓存，city={}", city);
            return cached.forecasts();
        }

        JsonNode cityResult;
        try {
            cityResult = client.get()
                    .uri(builder -> builder.path("/geo/v2/city/lookup")
                            .queryParam("location", city)
                            .queryParam("number", 1)
                            .build())
                    .retrieve()
                    .bodyToMono(JsonNode.class)
                    .block(Duration.ofSeconds(15));
        } catch (Exception e) {
            log.error("调用和风城市查询接口异常 city={}", city, e);
            throw new WeatherApiException("城市位置查询服务异常");
        }

        ensureSuccess(cityResult, "城市查询");
        String locationId = cityResult.at("/location/0/id").asText();
        if (locationId.isBlank()) {
            log.warn("和风天气未找到城市：{}", city);
            throw new WeatherApiException("未找到该城市：" + city);
        }

        JsonNode weatherResult;
        try {
            weatherResult = client.get()
                    .uri(builder -> builder.path("/v7/weather/7d")
                            .queryParam("location", locationId)
                            .build())
                    .retrieve()
                    .bodyToMono(JsonNode.class)
                    .block(Duration.ofSeconds(15));
        } catch (Exception e) {
            log.error("调用和风7天预报接口异常 locationId={}", locationId, e);
            throw new WeatherApiException("天气预报服务异常");
        }

        ensureSuccess(weatherResult, "天气预报查询");
        List<Forecast> result = new ArrayList<>();
        for (JsonNode day : weatherResult.path("daily")) {
            result.add(new Forecast(
                    day.path("fxDate").asText(),
                    day.path("textDay").asText(),
                    day.path("textNight").asText(),
                    day.path("tempMax").asText(),
                    day.path("tempMin").asText(),
                    day.path("windDirDay").asText(),
                    day.path("windScaleDay").asText(),
                    day.path("pop").asText()
            ));
        }
        List<Forecast> value = List.copyOf(result);
        cache.put(city, new CacheEntry(value, System.currentTimeMillis() + Duration.ofMinutes(30).toMillis()));
        log.debug("天气查询成功，写入缓存 city={}", city);
        return value;
    }

    public WeatherInfo weatherInfo(Forecast forecast) {
        if (forecast == null) return null;
        return new WeatherInfo(
                forecast.date(),
                forecast.dayWeather(),
                forecast.nightWeather(),
                forecast.minTemperature(),
                forecast.maxTemperature(),
                forecast.dayWind() + forecast.windScale() + "级",
                advice(forecast)
        );
    }

    private String advice(Forecast forecast) {
        String weather = forecast.dayWeather() + forecast.nightWeather();
        if (weather.matches(".*(暴雨|大雨|雷|雪|冰雹|台风).*")) {
            return "天气可能明显影响户外活动，优先安排室内场馆并预留交通时间。";
        }
        if (weather.matches(".*(雨|阵雨).*")) {
            return "携带雨具和防滑鞋，户外行程准备室内替代方案。";
        }
        try {
            int high = Integer.parseInt(forecast.maxTemperature());
            int low = Integer.parseInt(forecast.minTemperature());
            if (high >= 33) return "午后注意防晒补水，减少长时间户外步行。";
            if (low <= 5) return "昼夜温差或低温明显，注意保暖。";
        } catch (NumberFormatException ignored) {
        }
        return "天气总体适合出行，出发前仍需查看实时预报。";
    }

    private void ensureSuccess(JsonNode root, String action) {
        String code = root == null ? "" : root.path("code").asText();
        if (!"200".equals(code)) {
            log.warn("和风天气{}返回非200 code={}", action, code);
            throw new WeatherApiException("和风天气" + action + "失败，状态码：" + code);
        }
    }

    private static String normalizeHost(String host) {
        String value = host == null || host.isBlank() ? "https://devapi.qweather.com" : host.trim();
        if (!value.startsWith("http://") && !value.startsWith("https://")) {
            value = "https://" + value;
        }
        return value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
    }

    /** 天气模块自定义业务异常 */
    public static class WeatherApiException extends RuntimeException {
        public WeatherApiException(String message) {
            super(message);
        }
    }
}
