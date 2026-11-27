package com.example.travel;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MockMvc;

import java.time.LocalDate;
import java.util.Map;

import static org.hamcrest.Matchers.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * 游客生成攻略 → 登录后归属转移到真实用户 → 该用户可正常访问/导出的全链路。
 * 演示模式运行（app.ai.enabled=false），不依赖任何外部 API Key。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:claimdb",
        "app.ai.enabled=false"
})
@AutoConfigureMockMvc
class GuestClaimIntegrationTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;

    private Map<String, Object> request() {
        return Map.of(
                "destination", "成都", "startDate", LocalDate.now().plusDays(3).toString(),
                "days", 2, "travelers", 2, "pace", "轻松",
                "interests", new String[]{"当地美食"},
                "arrivalTransport", "PUBLIC", "localTransport", "PUBLIC", "requirements", ""
        );
    }

    @Test
    void guestPlanIsClaimedAfterLoginAndOwnedByNewUser() throws Exception {
        MockHttpSession guestSession = new MockHttpSession();

        // 1. 游客（未登录）直接生成攻略，GuestSessionFilter 自动绑定 guest 账号
        String body = mvc.perform(post("/api/plans").session(guestSession)
                        .contentType("application/json").content(mapper.writeValueAsString(request())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").isNumber())
                .andReturn().getResponse().getContentAsString();
        long planId = mapper.readTree(body).path("id").asLong();

        // 2. 游客此时没有真实账号，导出/收藏会被 requireLogin 拒绝
        mvc.perform(get("/api/plans/{id}/export.pdf", planId).session(guestSession))
                .andExpect(status().isUnauthorized());

        // 3. 在同一个会话里注册（模拟游客点导出后跳转登录/注册）
        mvc.perform(post("/api/auth/register").session(guestSession)
                        .contentType("application/json")
                        .content(mapper.writeValueAsString(Map.of("username", "claimer", "password", "secret12"))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.username").value("claimer"));

        // 4. 登录后：这份攻略成为该用户的最近行程
        mvc.perform(get("/api/plans").session(guestSession))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].id").value(planId));

        // 5. 登录后：详情可访问、导出通过鉴权、收藏可用
        mvc.perform(get("/api/plans/{id}", planId).session(guestSession))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(planId));
        mvc.perform(get("/api/plans/{id}/export.pdf", planId).session(guestSession))
                .andExpect(status().isOk());
        mvc.perform(post("/api/plans/{id}/favourite", planId).session(guestSession))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.favourite").value(true));
    }

    @Test
    void anotherUserCannotSeeClaimedPlan() throws Exception {
        MockHttpSession guestSession = new MockHttpSession();
        String body = mvc.perform(post("/api/plans").session(guestSession)
                        .contentType("application/json").content(mapper.writeValueAsString(request())))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        long planId = mapper.readTree(body).path("id").asLong();

        // 游客注册并认领
        mvc.perform(post("/api/auth/register").session(guestSession)
                        .contentType("application/json")
                        .content(mapper.writeValueAsString(Map.of("username", "owner1", "password", "secret12"))))
                .andExpect(status().isCreated());

        // 另一个全新会话注册另一个账号，看不到被认领的攻略
        MockHttpSession otherSession = new MockHttpSession();
        mvc.perform(post("/api/auth/register").session(otherSession)
                        .contentType("application/json")
                        .content(mapper.writeValueAsString(Map.of("username", "owner2", "password", "secret12"))))
                .andExpect(status().isCreated());
        mvc.perform(get("/api/plans").session(otherSession))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(0)));
        mvc.perform(get("/api/plans/{id}", planId).session(otherSession))
                .andExpect(status().isNotFound());
    }
}
