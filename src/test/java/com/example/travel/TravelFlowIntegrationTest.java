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
 * 端到端流程集成测试：注册 → 生成行程 → 列表查询全链路打通。
 * 运行在演示模式（app.ai.enabled=false）下，不依赖任何外部 API Key。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:testdb",
        "app.ai.enabled=false"
})
@AutoConfigureMockMvc
class TravelFlowIntegrationTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;

    @Test
    void registerGenerateAndListPlan() throws Exception {
        MockHttpSession session = new MockHttpSession();
        mvc.perform(post("/api/auth/register").session(session).contentType("application/json")
                .content(mapper.writeValueAsString(Map.of("username", "traveler", "password", "secret12"))))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.username").value("traveler"));

        Map<String, Object> request = Map.of(
                "destination", "杭州", "startDate", LocalDate.now().plusDays(2).toString(),
                "days", 3, "travelers", 2, "pace", "轻松",
                "interests", new String[]{"历史人文", "当地美食"},
                "arrivalTransport", "PUBLIC", "localTransport", "PUBLIC", "requirements", "少走路");
        String generated = mvc.perform(post("/api/plans").session(session).contentType("application/json")
                .content(mapper.writeValueAsString(request)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.id").isNumber())
                .andExpect(jsonPath("$.plan.days", hasSize(3)))
                .andExpect(jsonPath("$.request.destination").value("杭州"))
                .andReturn().getResponse().getContentAsString();

        long planId = mapper.readTree(generated).path("id").asLong();
        mvc.perform(post("/api/plans/{id}/regenerate", planId).session(session).contentType("application/json")
                        .content(mapper.writeValueAsString(Map.of(
                                "unsatisfiedDays", new int[]{2},
                                "unsatisfiedTypes", new String[]{"景点"},
                                "feedback", "第二天更轻松一些"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(planId))
                .andExpect(jsonPath("$.plan.days", hasSize(3)));

        mvc.perform(get("/api/plans").session(session)).andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1))).andExpect(jsonPath("$[0].destination").value("杭州"));
    }
}