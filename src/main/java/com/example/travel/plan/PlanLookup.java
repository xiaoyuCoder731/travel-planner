package com.example.travel.plan;

import com.example.travel.plan.TravelModels.GenerateRequest;
import com.example.travel.plan.TravelModels.PlanDetail;
import com.example.travel.plan.TravelModels.TravelPlan;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 行程读取收口：权限校验 + JSON字段反序列化，伴游、PDF导出、行程详情等模块统一入口
 * 避免多处重复写 Jackson 反序列化、重复权限判断
 */
@Component
public class PlanLookup {
    private final TravelPlanRepository plans;
    private final ObjectMapper mapper;

    public PlanLookup(TravelPlanRepository plans, ObjectMapper mapper) {
        this.plans = plans;
        this.mapper = mapper;
    }

    /**
     * 校验：该行程必须是 userId 本人拥有，返回实体
     * 仅【属主】访问；分享/公开访问不要用这个方法
     */
    public TravelPlanEntity requireOwned(Long userId, Long planId) {
        return plans.findByIdAndOwnerId(planId, userId)
                .orElseThrow(() -> new PlanNotFoundException("攻略不存在或无权访问"));
    }

    /**
     * 【预留扩展】可访问校验：后续支持公开、分享链接
     */
    public TravelPlanEntity requireAccessible(Long userId, Long planId) {
        // 示例骨架，以后加 share / public 逻辑
        return requireOwned(userId, planId);
    }

    /**
     * 组装对外返回详情对象 PlanDetail
     */
    public PlanDetail detail(TravelPlanEntity entity) {
        Long planId = entity.getId();
        GenerateRequest request = readRequest(entity);
        TravelPlan plan = readPlan(entity);
        String createdAt = entity.getCreatedAt() instanceof LocalDateTime
                ? entity.getCreatedAt().toString()
                : String.valueOf(entity.getCreatedAt());
        boolean favourite = entity.isFavourite();
        return new PlanDetail(planId, request, plan, createdAt, favourite);
    }

    public GenerateRequest readRequest(TravelPlanEntity entity) {
        return readJson(entity.getId(), entity.getRequestJson(), GenerateRequest.class, "requestJson");
    }

    public TravelPlan readPlan(TravelPlanEntity entity) {
        return readJson(entity.getId(), entity.getPlanJson(), TravelPlan.class, "planJson");
    }

    public String writeGenerateRequest(GenerateRequest req) {
        try { return mapper.writeValueAsString(req); }
        catch (JsonProcessingException e) { throw new PlanDataCorruptedException("GenerateRequest序列化失败", e); }
    }

    public String writeTravelPlan(TravelPlan plan) {
        try { return mapper.writeValueAsString(plan); }
        catch (JsonProcessingException e) { throw new PlanDataCorruptedException("TravelPlan序列化失败", e); }
    }

    /**
     * 通用反序列化
     * @param planId 行程ID，用于日志定位坏数据
     * @param json json字符串，允许null/blank
     * @param type 目标类型
     * @param fieldName 字段标识：requestJson / planJson
     */
    @SuppressWarnings("unchecked")
    private <T> T readJson(Long planId, String json, Class<T> type, String fieldName) {
        if (json == null || json.isBlank()) {
            if (GenerateRequest.class.equals(type)) {
                return (T) defaultGenerateRequest();
            }
            throw new PlanDataCorruptedException(
                    String.format("行程[%d]字段[%s]为空，无法解析", planId, fieldName));
        }
        try {
            return mapper.readValue(json, type);
        } catch (JsonProcessingException e) {
            throw new PlanDataCorruptedException(
                    String.format("行程[%d]字段[%s]JSON解析失败，数据损坏", planId, fieldName), e);
        }
    }

    private GenerateRequest defaultGenerateRequest() {
        return new GenerateRequest(
                "目的地",
                LocalDate.now(),
                1,
                1,
                "适中",
                java.util.List.of(),
                "PUBLIC",
                "PUBLIC",
                "",
                null,
                null
        );
    }

    // ============ 自定义业务异常（放到单独文件 PlanExceptions.java 更佳） ============
    public static class PlanNotFoundException extends RuntimeException {
        public PlanNotFoundException(String msg) {
            super(msg);
        }
    }

    public static class PlanDataCorruptedException extends RuntimeException {
        public PlanDataCorruptedException(String msg, Throwable cause) {
            super(msg, cause);
        }
        public PlanDataCorruptedException(String msg) {
            super(msg);
        }
    }

    public static class PlanConcurrencyException extends RuntimeException {
        public PlanConcurrencyException(String msg) {
            super(msg);
        }
    }
}