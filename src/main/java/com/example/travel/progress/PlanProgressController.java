package com.example.travel.progress;

import com.example.travel.auth.AuthController;
import jakarta.servlet.http.HttpSession;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.Map;
import java.util.UUID;

/**
 * 分配任务号并提供 SSE 订阅端点；订阅按用户隔离，不能跨用户窥探进度。
 * 权限规则：访客/登录用户均可订阅进度（和生成、查看详情权限一致）；
 * 收藏、导出等操作单独在 TravelPlanController 限制真实账号。
 *
 * <p>流程：
 * 1. GET /api/plans/progress/new → 获取 taskId
 * 2. GET /api/plans/progress/{taskId} → SSE订阅
 * 3. POST /api/plans?taskId=xxx → 提交生成，进度推送到SSE
 */
@RestController
@RequestMapping("/api/plans/progress")
public class PlanProgressController {
    /** 一次生成最长 10 分钟，与 AI 超时配置保持同一量级 */
    private static final long SSE_TIMEOUT_MILLIS = 10 * 60 * 1000L;

    private final ProgressHub hub;

    public PlanProgressController(ProgressHub hub) {
        this.hub = hub;
    }

    /**
     * 前端发起生成前先获取一个唯一 taskId，避免多次并发生成互相覆盖进度
     */
    @GetMapping("/new")
    public Map<String, String> create(HttpSession session) {
        userId(session);
        return Map.of("taskId", UUID.randomUUID().toString().replace("-", ""));
    }

    /**
     * 订阅进度事件流。
     * 业务生成接口 POST /api/plans 通过 query 参数传入同一个 taskId，
     * 业务线程的阶段事件会推送到这个 SSE 连接。
     */
    @GetMapping(value = "/{taskId}", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(@PathVariable String taskId, HttpSession session) {
        Long uid = userId(session);
        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MILLIS);

        // 关键：各种断开场景自动清理，防止内存泄漏
        emitter.onCompletion(() -> hub.close(taskId, uid));
        emitter.onTimeout(() -> hub.close(taskId, uid));
        emitter.onError((ex) -> hub.close(taskId, uid));

        hub.register(taskId, uid, emitter);
        return emitter;
    }

    /**
     * 前端主动关闭订阅（用户离开页面），释放服务端 emitter
     */
    @DeleteMapping("/{taskId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void close(@PathVariable String taskId, HttpSession session) {
        Long uid = userId(session);
        hub.close(taskId, uid);
    }

    /**
     * 从 session 取当前用户 ID；未登录时 GuestSessionFilter 已自动绑定 guest
     */
    private Long userId(HttpSession session) {
        Object id = session.getAttribute(AuthController.USER_ID);
        if (id == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录");
        }
        return (Long) id;
    }
}
