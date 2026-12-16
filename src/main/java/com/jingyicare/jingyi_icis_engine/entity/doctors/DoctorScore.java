package com.jingyicare.jingyi_icis_engine.entity.doctors;

import java.time.LocalDateTime;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 各量表共用主键，同一患者、类型和评分时刻只能有一条有效记录。 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
@Entity
@Table(name = "doctor_scores")
public class DoctorScore {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @Column(nullable = false, length = 32)
    private String type;
    @Column(nullable = false)
    private Long pid;
    @Column(name = "dept_id", nullable = false)
    private String deptId;
    @Column(name = "score_time", nullable = false)
    private LocalDateTime scoreTime;
    @Column(name = "scored_by", nullable = false)
    private String scoredBy;
    @Column(name = "scored_by_account_name")
    private String scoredByAccountName;
    @Column(name = "eval_start_at")
    private LocalDateTime evalStartAt;
    @Column(name = "eval_end_at")
    private LocalDateTime evalEndAt;
    @Column(name = "total_score", nullable = false)
    private Integer totalScore;
    private Boolean complete;
    @Column(name = "assessment_pb", nullable = false, columnDefinition = "TEXT")
    private String assessmentPb;
    @Column(name = "is_deleted", nullable = false)
    private Boolean isDeleted;
    @Column(name = "deleted_by")
    private String deletedBy;
    @Column(name = "deleted_by_account_name")
    private String deletedByAccountName;
    @Column(name = "deleted_at")
    private LocalDateTime deletedAt;
    @Column(name = "created_by")
    private String createdBy;
    @Column(name = "created_at")
    private LocalDateTime createdAt;
    @Column(name = "modified_by")
    private String modifiedBy;
    @Column(name = "modified_at", nullable = false)
    private LocalDateTime modifiedAt;
}
