package com.example.travel.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.web.reactive.function.client.WebClient;

/**
 * 全局 Bean 配置：
 * <ul>
 *   <li>{@link BCryptPasswordEncoder} — 用户密码哈希；</li>
 *   <li>{@link WebClient.Builder} — 被各服务复用的 WebClient 构建器（注意：
 *       共享同一个 Builder 实例时 baseUrl/header 等配置会互相覆盖，
 *       高并发场景下需为特定服务单独创建实例，例如 {@code CompanionService} 与 {@code PhotoController}）。</li>
 * </ul>
 */
@Configuration
public class AppConfig {
    @Bean BCryptPasswordEncoder passwordEncoder() { return new BCryptPasswordEncoder(); }
    @Bean WebClient.Builder webClientBuilder() { return WebClient.builder(); }
}