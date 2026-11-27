package com.example.travel.plan;

import com.example.travel.user.User;
import jakarta.persistence.*;
import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.annotation.LastModifiedDate;
import org.springframework.data.jpa.domain.support.AuditingEntityListener;

import java.time.LocalDateTime;

/**
 * 攻略持久化实体。
 *
 * <p>行程内容以 JSON 字符串形式存入 {@code requestJson} / {@code planJson}（LOB），
 * 读取时由 {@link PlanLookup} / {@link TravelPlanService} 反序列化为 {@link TravelModels} 中的 record。
 *
 * <p>字段约定：
 * <ul>
 *     <li>requestJson：生成请求快照，创建后永不修改；</li>
 *     <li>planJson：AI生成行程，regenerate 时覆盖更新；</li>
 *     <li>title / destination：冗余存储，用于列表快速查询，创建后不再变更，与JSON快照保持创建时刻的值；</li>
 * </ul>
 */
@Entity
@Table(name = "travel_plan")
@EntityListeners(AuditingEntityListener.class)
public class TravelPlanEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** 所属用户；游客登录后可把归属转移到真实用户，故 owner_id 允许更新（并发由 @Version 乐观锁保护） */
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "owner_id", nullable = false)
    private User owner;

    @Column(nullable = false, length = 80, updatable = false)
    private String title;

    @Column(nullable = false, length = 60, updatable = false)
    private String destination;

    /** 生成时的请求参数快照（JSON），创建后不可修改 */
    @Lob
    @Column(nullable = false, updatable = false, columnDefinition = "TEXT")
    private String requestJson;

    /** AI输出的完整行程（JSON），regenerate时覆盖更新 */
    @Lob
    @Column(nullable = false, columnDefinition = "TEXT")
    private String planJson;

    @CreatedDate
    @Column(nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @LastModifiedDate
    @Column(nullable = false)
    private LocalDateTime updatedAt;

    @Column(nullable = false)
    private boolean favourite = false;

    /** 乐观锁，防止并发修改覆盖丢失（regenerate 和 toggleFavourite 并发） */
    @Version
    private Long version;

    protected TravelPlanEntity() {}

    public TravelPlanEntity(User owner, String title, String destination, String requestJson, String planJson) {
        this.owner = owner;
        this.title = title;
        this.destination = destination;
        this.requestJson = requestJson;
        this.planJson = planJson;
    }

    public Long getId() {
        return id;
    }

    public User getOwner() {
        return owner;
    }

    /** 游客登录后把行程归属转移到真实用户。 */
    public void setOwner(User owner) {
        this.owner = owner;
    }

    public String getTitle() {
        return title;
    }

    public String getDestination() {
        return destination;
    }

    public String getRequestJson() {
        return requestJson;
    }

    public String getPlanJson() {
        return planJson;
    }

    public void setPlanJson(String planJson) {
        this.planJson = planJson;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public LocalDateTime getUpdatedAt() {
        return updatedAt;
    }

    public boolean isFavourite() {
        return favourite;
    }

    public void setFavourite(boolean favourite) {
        this.favourite = favourite;
    }

    public Long getVersion() {
        return version;
    }
}
