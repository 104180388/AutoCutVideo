package com.autocut.repository;

import com.autocut.entity.UserEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Optional;

@Repository
public interface UserRepository extends JpaRepository<UserEntity, Long> {
    Optional<UserEntity> findByEmailIgnoreCase(String email);
    Optional<UserEntity> findByEmail(String email);
    boolean existsByRoleIgnoreCase(String role);

    /**
     * Admin gốc — id nhỏ nhất. F02 FR-8 dùng để gán chủ cho video mồ côi.
     *
     * <p>Chọn theo id nhỏ nhất chứ không phải theo lần đăng nhập gần nhất: việc này
     * chạy lúc khởi động, không có ai đăng nhập. Id nhỏ nhất là tài khoản được tạo
     * sớm nhất, tức Admin gốc của hệ thống.
     */
    Optional<UserEntity> findFirstByRoleIgnoreCaseOrderByIdAsc(String role);
}
