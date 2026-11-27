package com.example.travel.plan;

import com.example.travel.plan.TravelModels.*;

/**
 * AI 生成服务的抽象契约。
 *
 * <p>两套实现通过 {@code @ConditionalOnProperty("app.ai.enabled")} 互斥装配：
 * <ul>
 *   <li>{@link DemoTravelService} — 演示模式，不调任何外部 API；</li>
 *   <li>{@link OpenAiTravelService} — 真实 AI 模式，逐日调用大模型，配合高德/和风天气数据。</li>
 * </ul>
 * regenerate 默认实现直接复用 generate，各实现可按反馈做增量替换。</p>
 */
public interface AiTravelService {
    TravelPlan generate(GenerateRequest request);
    default TravelPlan regenerate(GenerateRequest request, TravelPlan existing, RegenerateRequest feedback) {
        return generate(request);
    }
}