package com.example.travel.common;

import com.example.travel.plan.PlanLookup;
import org.springframework.http.*;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.resource.NoResourceFoundException;
import java.util.Map;

/**
 * 全局 REST 异常处理器。
 *
 * <p>所有异常被统一转为 {@code {"message": "..."} } JSON，避免 Whitelabel 错误页暴露给前端。
 * 所有响应强制 {@code Content-Type: application/json}：否则当客户端（浏览器）带
 * {@code Accept: text/html} 访问出错接口时，Spring 协商出 text/html，而 Jackson 无法把 Map
 * 写成 text/html，异常处理器本身会抛 HttpMessageNotWritableException，回退成 Whitelabel 500。</p>
 */
@RestControllerAdvice
public class ApiExceptionHandler {
    /** 统一构造异常响应：显式绑定 JSON，忽略客户端 Accept 协商，确保错误体始终是 JSON。 */
    private ResponseEntity<Map<String,String>> error(HttpStatusCode status, String message) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).body(Map.of("message", message));
    }

    /** 找不到路由或静态资源：返回 404，不能落进兜底的 500（否则所有 404 都会被误报成服务器错误） */
    @ExceptionHandler({NoResourceFoundException.class, NoHandlerFoundException.class})
    ResponseEntity<Map<String,String>> notFound(Exception e) {
        return error(HttpStatus.NOT_FOUND, "接口或资源不存在");
    }
    /** JSR-303 参数校验失败：只取第一个字段的错误信息，前端提示更聚焦。 */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    ResponseEntity<Map<String,String>> validation(MethodArgumentNotValidException e) {
        String message=e.getBindingResult().getFieldErrors().stream().findFirst().map(x->x.getField()+"："+x.getDefaultMessage()).orElse("请求参数错误");
        return error(HttpStatus.BAD_REQUEST, message);
    }
    /** 业务层主动抛出的带状态码异常，如 401/403/409 等。 */
    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<Map<String,String>> status(ResponseStatusException e) { return error(e.getStatusCode(), String.valueOf(e.getReason())); }
    /** 行程不存在 / 越权访问 / 用户不存在：404。需在兜底 Exception 之前声明，避免被吞成 500。 */
    @ExceptionHandler(PlanLookup.PlanNotFoundException.class)
    ResponseEntity<Map<String,String>> planNotFound(PlanLookup.PlanNotFoundException e) {
        return error(HttpStatus.NOT_FOUND, e.getMessage());
    }
    /** 乐观锁并发冲突：409，提示客户端刷新重试。 */
    @ExceptionHandler(PlanLookup.PlanConcurrencyException.class)
    ResponseEntity<Map<String,String>> planConflict(PlanLookup.PlanConcurrencyException e) {
        return error(HttpStatus.CONFLICT, e.getMessage());
    }
    /** 行程 JSON 数据损坏：属于服务端数据问题，500。 */
    @ExceptionHandler(PlanLookup.PlanDataCorruptedException.class)
    ResponseEntity<Map<String,String>> planCorrupted(PlanLookup.PlanDataCorruptedException e) {
        return error(HttpStatus.INTERNAL_SERVER_ERROR, e.getMessage());
    }
    /** 兜底：未被前述处理器捕获的异常一律返回 500，避免堆栈外泄。 */
    @ExceptionHandler(Exception.class)
    ResponseEntity<Map<String,String>> general(Exception e) { return error(HttpStatus.INTERNAL_SERVER_ERROR, e.getMessage()==null?"服务器处理失败":e.getMessage()); }
}