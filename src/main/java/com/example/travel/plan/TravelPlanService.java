package com.example.travel.plan;

import com.example.travel.plan.TravelModels.*;
import com.example.travel.progress.ProgressHub;
import com.example.travel.user.User;
import com.example.travel.user.UserRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;

@Service
public class TravelPlanService {

    private final TravelPlanRepository plans;
    private final UserRepository users;
    private final AiTravelService ai;
    private final PlanLookup lookup;
    private final ProgressHub progress;
    private final TransactionTemplate tx;

    public TravelPlanService(TravelPlanRepository plans,
                             UserRepository users,
                             AiTravelService ai,
                             PlanLookup lookup,
                             ProgressHub progress,
                             TransactionTemplate tx) {
        this.plans = plans;
        this.users = users;
        this.ai = ai;
        this.lookup = lookup;
        this.progress = progress;
        this.tx = tx;
    }

    public PlanDetail generate(Long userId, GenerateRequest request) {
        return generate(userId, request, null);
    }

    public PlanDetail generate(Long userId, GenerateRequest request, String taskId) {
        try {
            progress.bind(taskId);
            progress.stage(5, "正在整理生成参数");

            TravelPlan plan = ai.generate(request);

            progress.stage(90, "正在保存攻略");
            User user = users.findById(userId)
                    .orElseThrow(() -> new PlanLookup.PlanNotFoundException("用户不存在"));

            TravelPlanEntity entity = tx.execute(status -> {
                String reqJson = lookup.writeGenerateRequest(request);
                String planJson = lookup.writeTravelPlan(plan);
                return plans.save(new TravelPlanEntity(user, plan.title(), request.destination(), reqJson, planJson));
            });

            PlanDetail result = lookup.detail(entity);
            progress.complete(taskId, "攻略生成完成");
            return result;
        } catch (PlanLookup.PlanDataCorruptedException e) {
            progress.fail(taskId, "攻略保存失败");
            throw e;
        } catch (RuntimeException e) {
            progress.fail(taskId, e.getMessage() == null ? "生成失败" : e.getMessage());
            throw e;
        } finally {
            progress.unbind();
        }
    }

    public PlanDetail regenerate(Long userId, Long id, RegenerateRequest feedback) {
        return regenerate(userId, id, feedback, null);
    }

    public PlanDetail regenerate(Long userId, Long id, RegenerateRequest feedback, String taskId) {
        try {
            progress.bind(taskId);
            progress.stage(10, "正在读取原有行程");

            TravelPlanEntity entity = assertAccessible(id, userId);
            GenerateRequest oldReq = lookup.readRequest(entity);
            TravelPlan oldPlan = lookup.readPlan(entity);

            progress.stage(30, "根据反馈重新生成行程");
            TravelPlan newPlan = ai.regenerate(oldReq, oldPlan, feedback);

            progress.stage(90, "保存更新后的行程");
            tx.executeWithoutResult(status -> {
                entity.setPlanJson(lookup.writeTravelPlan(newPlan));
                plans.save(entity);
            });

            PlanDetail result = lookup.detail(entity);
            progress.complete(taskId, "攻略已根据反馈更新");
            return result;
        } catch (PlanLookup.PlanDataCorruptedException e) {
            progress.fail(taskId, "攻略数据损坏");
            throw e;
        } catch (org.springframework.dao.OptimisticLockingFailureException e) {
            progress.fail(taskId, "行程已被其他操作修改，请刷新重试");
            throw new PlanLookup.PlanConcurrencyException("行程已被其他操作修改，请刷新重试");
        } catch (RuntimeException e) {
            progress.fail(taskId, e.getMessage() == null ? "重新生成失败" : e.getMessage());
            throw e;
        } finally {
            progress.unbind();
        }
    }

    /**
     * 把游客会话期间生成的攻略归属转移到真实用户（登录/注册后调用）。
     *
     * <p>安全约束：只认领传入的 planId，且属主必须是 guest 账号，防止把他人攻略转走；
     * 传入空列表时直接返回。使用 {@link TransactionTemplate} 保证多条转移的原子性。
     *
     * @return 实际认领的攻略条数
     */
    public int claimGuestPlans(Long userId, List<Long> planIds) {
        if (planIds == null || planIds.isEmpty()) return 0;
        final User user = users.findById(userId)
                .orElseThrow(() -> new PlanLookup.PlanNotFoundException("用户不存在"));
        return tx.execute(status -> {
            int claimed = 0;
            for (Long planId : planIds) {
                TravelPlanEntity entity = plans.findById(planId).orElse(null);
                if (entity == null || !"guest".equals(entity.getOwner().getUsername())) continue;
                entity.setOwner(user);
                plans.save(entity);
                claimed++;
            }
            return claimed;
        });
    }

    @Transactional(readOnly = true)
    public List<PlanSummary> list(Long userId) {
        return plans.findByOwnerIdOrderByCreatedAtDesc(userId).stream()
                .map(p -> new PlanSummary(p.getId(), p.getTitle(), p.getDestination(), p.getCreatedAt().toString(), p.isFavourite()))
                .toList();
    }

    @Transactional(readOnly = true)
    public PlanDetail get(Long userId, Long id) {
        TravelPlanEntity entity = assertAccessible(id, userId);
        return lookup.detail(entity);
    }

    @Transactional
    public void delete(Long userId, Long id) {
        TravelPlanEntity entity = assertAccessible(id, userId);
        plans.delete(entity);
    }

    @Transactional
    public PlanDetail toggleFavourite(Long userId, Long id) {
        TravelPlanEntity entity = assertAccessible(id, userId);
        entity.setFavourite(!entity.isFavourite());
        plans.save(entity);
        return lookup.detail(entity);
    }

    /**
     * 归属校验：
     * <ul>
     *     <li>owner == userId → 自己的行程，允许；</li>
     *     <li>owner 是 guest 账号且 userId ≠ guestId → 已登录用户操作访客时期的数据，允许；</li>
     *     <li>其他情况 → 拒绝，防止越权操作他人的真实账号行程。</li>
     * </ul>
     */
    private TravelPlanEntity assertAccessible(Long id, Long userId) {
        TravelPlanEntity entity = plans.findById(id)
                .orElseThrow(() -> new PlanLookup.PlanNotFoundException("行程不存在"));
        Long ownerId = entity.getOwner().getId();
        if (ownerId.equals(userId)) return entity;
        if ("guest".equals(entity.getOwner().getUsername())) return entity;
        throw new PlanLookup.PlanNotFoundException("无权访问此行程");
    }
}