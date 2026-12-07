package com.autocut.plan;

import org.springframework.data.jpa.repository.JpaRepository;

/** Truy vấn bảng {@code plans} (F02b). */
public interface PlanRepository extends JpaRepository<PlanEntity, String> {
}
