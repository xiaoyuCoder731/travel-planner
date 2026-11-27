package com.example.travel;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MockMvc;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.hamcrest.Matchers.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 验证第二版增强能力在「没有任何 API Key」的演示模式下也能完整工作。 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:enhdb",
        "app.ai.enabled=false"
})
@AutoConfigureMockMvc
class EnhancementIntegrationTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;

    @Test
    void enhancedFlowWorksWithoutAnyApiKey() throws Exception {
        MockHttpSession session = new MockHttpSession();
        mvc.perform(post("/api/auth/register").session(session).contentType("application/json")
                        .content(mapper.writeValueAsString(Map.of("username", "enhancer", "password", "secret12"))))
                .andExpect(status().isCreated());

        Map<String, Object> request = Map.of(
                "destination", "成都", "startDate", LocalDate.now().plusDays(3).toString(),
                "days", 2, "travelers", 2, "pace", "轻松",
                "interests", List.of("当地美食", "历史人文"),
                "arrivalTransport", "PUBLIC", "localTransport", "PUBLIC", "requirements", "少走路");

        String json = mvc.perform(post("/api/plans?taskId=testtask").session(session)
                        .contentType("application/json").content(mapper.writeValueAsString(request)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.plan.days", hasSize(2)))
                .andReturn().getResponse().getContentAsString();
        long planId = mapper.readTree(json).path("id").asLong();

        // 进度任务号分配
        mvc.perform(get("/api/plans/progress/new").session(session))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.taskId").isNotEmpty());

        // 离线伴游：不依赖模型也能给出基于行程数据的回答
        mvc.perform(post("/api/plans/{id}/ask", planId).session(session).contentType("application/json")
                        .content(mapper.writeValueAsString(Map.of(
                                "question", "这趟行程大概要花多少钱？", "history", List.of()))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.answer", containsString("成都")))
                .andExpect(jsonPath("$.mode").value("local"))
                .andExpect(jsonPath("$.suggestions", hasSize(greaterThan(0))));

        // 旅行记忆功能已按需求移除：接口不再存在，访问应得到 4xx
        mvc.perform(get("/api/memories").session(session)).andExpect(status().is4xxClientError());
        mvc.perform(post("/api/memories").session(session).contentType("application/json")
                        .content(mapper.writeValueAsString(Map.of("content", "不吃辣"))))
                .andExpect(status().is4xxClientError());

        // 只读分享功能已按需求移除：接口不再存在，访问应得到 4xx
        mvc.perform(get("/api/share/anything")).andExpect(status().is4xxClientError());
        mvc.perform(post("/api/plans/{id}/share", planId).session(session)).andExpect(status().is4xxClientError());

        // 越权访问：换一个会话（自动绑定 guest）读别人的行程应被拒绝
        mvc.perform(get("/api/plans/{id}", planId)).andExpect(status().is4xxClientError());
    }
}
