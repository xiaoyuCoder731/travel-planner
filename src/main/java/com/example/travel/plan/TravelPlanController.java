package com.example.travel.plan;

import com.example.travel.auth.AuthController;
import com.example.travel.auth.GuestSessionFilter;
import com.example.travel.plan.TravelModels.*;
import jakarta.servlet.http.HttpSession;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 行程规划 REST 控制器。
 *
 * <p>提供：① 新建/列表/详情/删除/收藏；② 根据反馈重生成；③ PDF/PNG 导出。
 * 未订阅 SSE 的调用方可以直接调生成接口，但不会收到 {@link ProgressHub} 推送。
 *
 * <p>权限策略：
 * <ul>
 *     <li>访客(guest)：生成、列表、查看详情；</li>
 *     <li>真实用户：额外支持收藏、删除、PDF/PNG导出；</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/plans")
public class TravelPlanController {
    private final TravelPlanService service;
    private final PdfExportService pdfExport;

    public TravelPlanController(TravelPlanService service, PdfExportService pdfExport) {
        this.service = service;
        this.pdfExport = pdfExport;
    }

    /** 新建行程。可选的 taskId 用来关联 SSE 订阅；不传时生成流程静默完成。 */
    @PostMapping
    public PlanDetail generate(@Valid @RequestBody GenerateRequest request,
                               @RequestParam(required = false) String taskId,
                               HttpSession session) {
        PlanDetail detail = service.generate(userId(session), request, taskId);
        // 游客会话：记录本次生成的攻略，待登录后转移到真实用户名下
        if (Boolean.TRUE.equals(session.getAttribute(GuestSessionFilter.IS_GUEST))) {
            recordPendingPlan(session, detail.id());
        }
        return detail;
    }

    /** 把游客生成的 planId 追加到 session 的待认领清单（去重）。 */
    @SuppressWarnings("unchecked")
    private void recordPendingPlan(HttpSession session, Long planId) {
        Object attr = session.getAttribute(AuthController.PENDING_PLAN_IDS);
        List<Long> ids;
        if (attr instanceof List<?> list) {
            ids = new ArrayList<>((List<Long>) (List<?>) list);
        } else {
            ids = new ArrayList<>();
        }
        if (!ids.contains(planId)) ids.add(planId);
        session.setAttribute(AuthController.PENDING_PLAN_IDS, ids);
    }

    /** 列出当前用户的全部攻略（不含完整行程体）；访客会话返回空列表。 */
    @GetMapping
    public List<PlanSummary> list(HttpSession session) {
        if (Boolean.TRUE.equals(session.getAttribute(GuestSessionFilter.IS_GUEST))) {
            return List.of();
        }
        return service.list(userId(session));
    }

    /** 查询单条攻略详情，越权访问会被拦截。 */
    @GetMapping("/{id}")
    public PlanDetail get(@PathVariable Long id, HttpSession session) {
        return service.get(userId(session), id);
    }

    /** 删除攻略。 */
    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable Long id, HttpSession session) {
        requireLogin(session);
        service.delete(userId(session), id);
    }

    /** 根据反馈对已有攻略做部分/全量重新生成。 */
    @PostMapping("/{id}/regenerate")
    public PlanDetail regenerate(@PathVariable Long id,
                                 @Valid @RequestBody RegenerateRequest feedback,
                                 @RequestParam(required = false) String taskId,
                                 HttpSession session) {
        return service.regenerate(userId(session), id, feedback, taskId);
    }

    /** 收藏/取消收藏切换。 */
    @PostMapping("/{id}/favourite")
    public PlanDetail toggleFavourite(@PathVariable Long id, HttpSession session) {
        requireLogin(session);
        return service.toggleFavourite(userId(session), id);
    }

    /** 把攻略导出为 PDF 下载；文件名经 RFC 5987 编码，支持中文。 */
    @GetMapping("/{id}/export.pdf")
    public ResponseEntity<byte[]> exportPdf(@PathVariable Long id, HttpSession session) {
        requireLogin(session);
        PlanDetail detail = service.get(userId(session), id);
        byte[] bytes = pdfExport.render(detail);
        return buildExportResponse(detail, bytes, MediaType.APPLICATION_PDF, ".pdf");
    }

    /** 把攻略导出为 PNG 长图（纵向拼接的每一页位图），便于分享到社交平台。 */
    @GetMapping("/{id}/export.png")
    public ResponseEntity<byte[]> exportPng(@PathVariable Long id, HttpSession session) {
        requireLogin(session);
        PlanDetail detail = service.get(userId(session), id);
        byte[] bytes = pdfExport.renderPng(detail);
        return buildExportResponse(detail, bytes, MediaType.IMAGE_PNG, ".png");
    }

    // ===================== private helper =====================

    /**
     * 组装导出下载响应，统一处理文件名清洗、编码、Content-Disposition
     */
    private ResponseEntity<byte[]> buildExportResponse(PlanDetail detail, byte[] body, MediaType mediaType, String suffix) {
        String dest = detail.request() == null ? "行程" : detail.request().destination();
        String dateStr = detail.request() == null ? "" : detail.request().startDate().toString();
        String rawName = "行程单-" + sanitizeFilename(dest) + "-" + dateStr + suffix;

        String encoded = URLEncoder.encode(rawName, StandardCharsets.UTF_8)
                .replace("+", "%20");

        return ResponseEntity.ok()
                .header("Content-Disposition", "attachment; filename*=UTF-8''" + encoded)
                .contentType(mediaType)
                .header("Cache-Control", "private, no-store")
                .body(body);
    }

    /** 清洗文件名，剔除操作系统非法字符 */
    private String sanitizeFilename(String name) {
        return name.replaceAll("[\\\\/:*?\"<>|]", "_");
    }

    /** 从 session 取当前用户 ID；未登录时抛 401 */
    private Long userId(HttpSession session) {
        Object idAttr = session.getAttribute(AuthController.USER_ID);
        if (!(idAttr instanceof Long uid)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录");
        }
        return uid;
    }

    /** 需要真实登录用户；guest访客拒绝 */
    private void requireLogin(HttpSession session) {
        Boolean isGuest = (Boolean) session.getAttribute("isGuest");
        if (Boolean.TRUE.equals(isGuest)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "访客账号无法使用该功能，请登录账号");
        }
    }
}