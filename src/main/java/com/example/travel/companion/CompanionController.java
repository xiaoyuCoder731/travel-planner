package com.example.travel.companion;

import com.example.travel.auth.AuthController;
import jakarta.servlet.http.HttpSession;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/**
 * 攻略问答（伴游）控制器。
 *
 * <p>把某份行程作为上下文喂给 AI，模型只回答与这份攻略相关的问题，
 * 避免无关闲聊。未启用 AI 时 {@link CompanionService} 会自动降级为离线回答。</p>
 */
@RestController
@RequestMapping("/api/plans")
public class CompanionController {
    private final CompanionService companion;

    public CompanionController(CompanionService companion) { this.companion = companion; }

    /** 对指定攻略发问。越权访问会由 {@link com.example.travel.plan.PlanLookup} 拦截。 */
    @PostMapping("/{id}/ask")
    public CompanionService.Answer ask(@PathVariable Long id,
                                       @Valid @RequestBody CompanionService.AskRequest body,
                                       HttpSession session) {
        return companion.ask(userId(session), id, body);
    }

    /** 从 session 取当前用户 ID；未登录时 {@link com.example.travel.auth.GuestSessionFilter} 已自动绑定 guest。 */
    private Long userId(HttpSession session) {
        Object id = session.getAttribute(AuthController.USER_ID);
        if (id == null) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录");
        return (Long) id;
    }
}