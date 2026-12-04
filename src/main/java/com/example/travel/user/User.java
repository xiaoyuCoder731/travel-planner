package com.example.travel.user;

import jakarta.persistence.*;
import java.time.LocalDateTime;

/**
 * 用户实体。映射到 {@code app_user} 表。
 *
 * <p>密码由 {@code AuthController} 与 {@code GuestSessionFilter} 用 BCrypt 编码后存入 {@code passwordHash}。
 * 全局唯一的 {@code guest} 账号由 {@code GuestSessionFilter} 懒创建，用于自动登录的匿名会话。
 */
@Entity
@Table(name = "app_user", uniqueConstraints = @UniqueConstraint(columnNames = "username"))
public class User {
    public static final String ANON_PREFIX = "anon-";

    public boolean isAnonymous() {
        return username != null && username.startsWith(ANON_PREFIX);
    }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 32)
    private String username;

    @Column(nullable = false)
    private String passwordHash;

    @Column(nullable = false, updatable = false)
    private LocalDateTime createdAt;

    protected User() {}

    public User(String username, String passwordHash) {
        this.username = username;
        this.passwordHash = passwordHash;
    }

    @PrePersist
    public void prePersist() {
        if (createdAt == null) {
            createdAt = LocalDateTime.now();
        }
    }

    public Long getId() {
        return id;
    }

    public String getUsername() {
        return username;
    }

    public String getPasswordHash() {
        return passwordHash;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    // 修改密码时使用
    public void setPasswordHash(String passwordHash) {
        this.passwordHash = passwordHash;
    }
}