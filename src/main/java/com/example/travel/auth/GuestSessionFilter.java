package com.example.travel.auth;

import com.example.travel.user.User;
import com.example.travel.user.UserRepository;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.UUID;

/**
 * 去掉登录门槛：任何未登录会话在访问 /api/** 时自动绑定到共享的 guest 账号，
 * 行程数据仍归属该账号，历史记录、行程问答等功能照常工作。前端不再出现登录页。
 */
@Component
public class GuestSessionFilter extends OncePerRequestFilter {
    public static final String GUEST_USERNAME = "guest";
    /** 标记当前会话由本过滤器自动绑定的访客会话，供 requireLogin() 识别并拒绝受限功能 */
    public static final String IS_GUEST = "isGuest";
    private final UserRepository users;
    private final BCryptPasswordEncoder encoder;
    private volatile Long guestId;

    public GuestSessionFilter(UserRepository users, BCryptPasswordEncoder encoder) {
        this.users = users;
        this.encoder = encoder;
    }

    /** 只拦截 /api/**，静态资源、H2 控制台等请求放行。 */
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getRequestURI().startsWith("/api/");
    }

    /**
     * 每个 HttpSession 首次访问 /api/** 时自动绑定 guest 账号。
     * 已显式登录的会话会保留原 userId，不会被覆盖。
     */
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        HttpSession session = request.getSession(true);
        if (session.getAttribute(AuthController.USER_ID) == null) {
            session.setAttribute(AuthController.USER_ID, guestUserId());
            session.setAttribute(IS_GUEST, Boolean.TRUE);
        }
        chain.doFilter(request, response);
    }

    /**
     * 获取 guest 账号 ID，首次调用时懒创建。
     * 用 DCL 模式缓存到 volatile 字段，避免每个请求都查库。
     */
    private Long guestUserId() {
        Long cached = guestId;
        if (cached != null && users.existsById(cached)) return cached;
        synchronized (this) {
            if (guestId != null && users.existsById(guestId)) return guestId;
            User guest = users.findByUsername(GUEST_USERNAME)
                    .orElseGet(() -> users.save(new User(GUEST_USERNAME, encoder.encode(UUID.randomUUID().toString()))));
            guestId = guest.getId();
            return guestId;
        }
    }
}