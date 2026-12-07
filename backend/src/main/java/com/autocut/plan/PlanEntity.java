package com.autocut.plan;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

/**
 * Một gói trong bảng {@code plans}. Hạn mức nằm ở DB chứ không hard-code, để đổi
 * giá hoặc hạn mức không phải build lại.
 */
@Entity
@Table(name = "plans")
public class PlanEntity {

    @Id
    @Column(name = "code", length = 20, nullable = false)
    private String code;

    @Column(name = "name", length = 100, nullable = false)
    private String name;

    @Column(name = "tier_rank", nullable = false)
    private Integer tierRank;

    @Column(name = "storage_bytes", nullable = false)
    private Long storageBytes;

    @Column(name = "ai_minutes_per_month", nullable = false)
    private Integer aiMinutesPerMonth;

    @Column(name = "max_members", nullable = false)
    private Integer maxMembers;

    @Column(name = "watermark_enabled", nullable = false)
    private Boolean watermarkEnabled;

    @Column(name = "allow_ai_analyze", nullable = false)
    private Boolean allowAiAnalyze;

    @Column(name = "allow_export", nullable = false)
    private Boolean allowExport;

    @Column(name = "is_active", nullable = false)
    private Boolean active;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected PlanEntity() {
        // JPA
    }

    public String getCode() { return code; }
    public String getName() { return name; }
    public Integer getTierRank() { return tierRank; }
    public Long getStorageBytes() { return storageBytes; }
    public Integer getAiMinutesPerMonth() { return aiMinutesPerMonth; }
    public Integer getMaxMembers() { return maxMembers; }
    public Boolean getWatermarkEnabled() { return watermarkEnabled; }
    public Boolean getAllowAiAnalyze() { return allowAiAnalyze; }
    public Boolean getAllowExport() { return allowExport; }
    public Boolean getActive() { return active; }
    public Instant getUpdatedAt() { return updatedAt; }

    public PlanCode toCode() {
        return PlanCode.fromCode(code);
    }
}
