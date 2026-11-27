package com.example.travel.progress;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 生成进度事件总线。
 *
 * <p>约束：一个 taskId 同一时刻只允许一个活跃 SSE 订阅；新订阅会覆盖旧订阅。
 * <p>一次规划涉及两条 HTTP 连接：SSE 订阅连接持有 emitter，业务 POST 连接负责生成。
 * 业务线程用 ThreadLocal 绑定 taskId，在生成流程的关键节点发布阶段事件；
 * 由于事件是「状态型」而非「增量型」，偶发丢失中间事件不会破坏前端展示。
 * <p>注意：ThreadLocal 绑定仅在【同步业务线程】有效；@Async/线程池异步场景下失效。
 */
@Component
public class ProgressHub {
    private static final Logger log = LoggerFactory.getLogger(ProgressHub.class);

    /** 推送的进度事件。status ∈ {running, done, error}。 */
    public record Event(String stage, int progress, String message, String status) {}

    /** 每个 taskId 对应一个 SSE 订阅者与发起用户（防止跨用户滥用）。 */
    private static final class Holder {
        private final SseEmitter emitter;
        private final Long userId;
        Holder(SseEmitter emitter, Long userId) {
            this.emitter = emitter;
            this.userId = userId;
        }
        Long userId() { return userId; }
        SseEmitter emitter() { return emitter; }
    }

    /** taskId → 订阅者映射，由 SSE 连接建立时注册，断开时自动清理。 */
    private final Map<String, Holder> channels = new ConcurrentHashMap<>();
    /** 业务线程通过 {@link #bind(String)} 绑定 taskId，之后 {@link #stage(int, String)} 会自动发到对应 channel。 */
    private final ThreadLocal<String> currentTask = new ThreadLocal<>();

    /** 注册 SSE emitter；连接完成/超时/出错时自动从 channels 移除。 */
    public void register(String taskId, Long userId, SseEmitter emitter) {
        Holder holder = new Holder(emitter, userId);
        channels.put(taskId, holder);
        emitter.onCompletion(() -> {
            channels.remove(taskId);
            log.debug("SSE completed, taskId={}", taskId);
        });
        emitter.onTimeout(() -> {
            channels.remove(taskId);
            log.warn("SSE timeout, taskId={}", taskId);
        });
        emitter.onError(error -> {
            channels.remove(taskId);
            log.warn("SSE error, taskId={}", taskId, error);
        });
        log.debug("Register SSE taskId={}, userId={}", taskId, userId);
    }

    /** 判断某个 taskId 是否属于该用户（拒绝越权关闭/订阅） */
    public boolean belongsTo(String taskId, Long userId) {
        Holder holder = channels.get(taskId);
        return holder != null && holder.userId().equals(userId);
    }

    /** 业务线程开始处理任务前绑定 taskId，之后 stage() 才能正确投递。 */
    public void bind(String taskId) {
        if (taskId != null && !taskId.isBlank()) {
            currentTask.set(taskId);
        }
    }

    /** 业务线程结束后解绑，避免 ThreadLocal 泄漏。 */
    public void unbind() {
        currentTask.remove();
    }

    /** 生成流程调用：未绑定任务（同步无SSE接口）静默忽略。 */
    public void stage(int progress, String message) {
        String taskId = currentTask.get();
        if (taskId != null) {
            send(taskId, new Event("生成中", progress, message, "running"));
        }
    }

    /** 向指定 taskId 推送事件；连接已断开时自动移除。 */
    private void send(String taskId, Event event) {
        Holder holder = channels.get(taskId);
        if (holder == null) return;
        try {
            holder.emitter().send(SseEmitter.event().name("progress").data(event));
        } catch (IOException | IllegalStateException e) {
            log.warn("Send SSE failed, remove taskId={}", taskId, e);
            channels.remove(taskId);
        }
    }

    /** 生成成功：progress 置 100，status=done */
    public void complete(String taskId, String message) {
        finish(taskId, 100, message, "done");
    }

    /** 生成失败：progress 置 -1，status=error */
    public void fail(String taskId, String message) {
        finish(taskId, -1, message, "error");
    }

    /** 推送终态事件后关闭 emitter 并从 channels 移除 */
    private void finish(String taskId, int progress, String message, String status) {
        if (taskId == null || taskId.isBlank()) return;
        Holder holder = channels.remove(taskId);
        if (holder == null) return;
        try {
            holder.emitter().send(SseEmitter.event().name("progress")
                    .data(new Event("done".equals(status) ? "完成" : "失败", progress, message, status)));
            holder.emitter().complete();
            log.debug("Task finish, taskId={}, status={}", taskId, status);
        } catch (Exception ignored) {
            log.debug("Task already closed, taskId={}", taskId);
        }
    }

    /**
     * 前端主动关闭订阅，**必须校验调用者归属**
     * @param taskId 任务ID
     * @param callerUserId 当前操作人userId
     * @return true：成功关闭；false：不属于该用户或任务不存在
     */
    public boolean close(String taskId, Long callerUserId) {
        if (taskId == null || !belongsTo(taskId, callerUserId)) {
            return false;
        }
        Holder holder = channels.remove(taskId);
        if (holder != null) {
            holder.emitter().complete();
            log.debug("Manual close taskId={}, userId={}", taskId, callerUserId);
        }
        return true;
    }

    @Deprecated
    public void close(String taskId) {
        throw new UnsupportedOperationException("必须携带调用者userId做权限校验");
    }
}
