package com.example.travel.plan;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.List;
import java.util.Optional;

public interface TravelPlanRepository extends JpaRepository<TravelPlanEntity, Long> {

    /**
     * 列出某个用户的全部攻略，按创建时间倒序。
     * 适合小量数据；数据量大时优先使用分页版本。
     */
    List<TravelPlanEntity> findByOwnerIdOrderByCreatedAtDesc(Long ownerId);

    /**
     * 分页查询用户攻略，按创建时间倒序（预留，后续前端做分页时启用）
     */
    Page<TravelPlanEntity> findByOwnerIdOrderByCreatedAtDesc(Long ownerId, Pageable pageable);

    /**
     * 根据id+属主id查询；仅当该攻略属于此用户时返回，用于越权校验收口。
     */
    Optional<TravelPlanEntity> findByIdAndOwnerId(Long id, Long ownerId);
}
