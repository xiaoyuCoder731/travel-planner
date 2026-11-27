package com.example.travel.user;

import org.springframework.data.jpa.repository.JpaRepository;
import java.util.Optional;

/**
 * 用户表数据访问层。
 * 按用户名查询，用于登录校验、注册名校验、guest匿名账号懒创建。
 */
public interface UserRepository extends JpaRepository<User, Long> {

    /** 根据用户名查询用户（登录、guest账号查找） */
    Optional<User> findByUsername(String username);

    /** 判断用户名是否已存在（注册防重） */
    boolean existsByUsername(String username);
}
