package com.example.travel;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.data.jpa.repository.config.EnableJpaAuditing;

/**
 * 旅策 AI 行程规划应用启动类。
 *
 * <p>基于 Spring Boot 3.x，按包路径扫描各模块组件：
 * <ul>
 *   <li>{@code auth} — 用户注册/登录/会话；</li>
 *   <li>{@code plan} — 攻略生成、存储、导出；</li>
 *   <li>{@code companion} — AI 伴游问答；</li>
 *   <li>{@code progress} — SSE 进度推送；</li>
 *   <li>{@code map} / {@code weather} — 高德与和风天气的数据服务。</li>
 * </ul>
 */
@SpringBootApplication
@EnableJpaAuditing
public class TravelAiPlannerApplication {
    public static void main(String[] args) {
        SpringApplication.run(TravelAiPlannerApplication.class, args);
    }
}