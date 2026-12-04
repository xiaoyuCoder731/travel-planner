package com.example.travel.auth;

import com.example.travel.plan.TravelPlanService;
import com.example.travel.user.User;
import com.example.travel.user.UserRepository;
import jakarta.servlet.http.HttpSession;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;

/**
 * 用户鉴权 REST 控制器。
 *
 * <p>这里不使用 Spring Security，全部用 HttpSession 存 userId；
 * {@link GuestSessionFilter} 会为未登录会话自动绑定共享的 {@code guest} 账号，
 * 因此实际生产中前端不会直接调用这些接口。</p>
 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {
    /** 存放在 HttpSession 中的用户 ID key，被各模块复用。 */
    public static final String USER_ID = "userId";
    /** 游客会话期间生成的攻略ID列表：登录后把这些攻略归属转移到真实用户。 */
    public static final String PENDING_PLAN_IDS = "pendingPlanIds";
    private final UserRepository users;
    private final BCryptPasswordEncoder encoder;
    private final TravelPlanService planService;
    public AuthController(UserRepository users, BCryptPasswordEncoder encoder, TravelPlanService planService) {
        this.users = users;
        this.encoder = encoder;
        this.planService = planService;
    }

    /** 注册新用户并自动登录（session 立即绑定 userId）。 */
    @PostMapping("/register")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> register(@Valid @RequestBody Credentials body, HttpSession session) {
        if (users.existsByUsername(body.username())) throw new ResponseStatusException(HttpStatus.CONFLICT, "用户名已存在");
        User user = users.save(new User(body.username(), encoder.encode(body.password())));
        session.setAttribute(USER_ID, user.getId());
        session.removeAttribute(GuestSessionFilter.IS_GUEST);
        claimPendingPlans(session, user.getId());
        return profile(user);
    }

    /** 密码校验通过后绑定 userId 到 session。 */
    @PostMapping("/login")
    public Map<String, Object> login(@Valid @RequestBody Credentials body, HttpSession session) {
        User user = users.findByUsername(body.username()).orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED, "用户名或密码错误"));
        if (!encoder.matches(body.password(), user.getPasswordHash())) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "用户名或密码错误");
        session.setAttribute(USER_ID, user.getId());
        session.removeAttribute(GuestSessionFilter.IS_GUEST);
        claimPendingPlans(session, user.getId());
        return profile(user);
    }

    /** 返回当前登录用户资料（仅 id 与 username，不回传密码）；访客会话返回 401。 */
    @GetMapping("/me")
    public Map<String, Object> me(HttpSession session) {
        Object id = session.getAttribute(USER_ID);
        if (id == null) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录");
        User user = users.findById((Long) id).orElseThrow();
        if (GuestSessionFilter.GUEST_USERNAME.equals(user.getUsername()))
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录");
        return profile(user);
    }

    /** 销毁会话；下次请求会被 {@link GuestSessionFilter} 自动绑定回 guest 账号。 */
    @PostMapping("/logout")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void logout(HttpSession session) { session.invalidate(); }

    /**
     * 把游客会话期间生成的攻略归属转移到刚登录的真实用户。
     *
     * <p>只认领当前 session 中记录的 planId，且 {@link TravelPlanService#claimGuestPlans}
     * 内部再次校验属主必须是 guest 账号——两层校验保证不会把别人的攻略转走。
     * 认领后清理 session 标记，避免重复登录/登出时再次转移。
     */
    @SuppressWarnings("unchecked")
    private void claimPendingPlans(HttpSession session, Long userId) {
        Object attr = session.getAttribute(PENDING_PLAN_IDS);
        if (!(attr instanceof List<?> ids) || ids.isEmpty()) return;
        planService.claimGuestPlans(userId, (List<Long>) (List<?>) ids);
        session.removeAttribute(PENDING_PLAN_IDS);
    }

    /** 构造对外返回的用户资料（剥离敏感字段）。 */
    private Map<String, Object> profile(User user) { return Map.of("id", user.getId(), "username", user.getUsername()); }

    /** 注册/登录共用的请求体：用户名与密码，带 JSR-303 约束。 */
    public record Credentials(@NotBlank @Pattern(regexp = "[A-Za-z0-9_]{3,20}", message = "用户名需为3-20位字母、数字或下划线") String username,
                              @NotBlank @Size(min = 6, max = 72, message = "密码需为6-72位") String password) {}
}