package com.jingyicare.jingyi_icis_engine.entity.medications;

import java.time.LocalDateTime;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import lombok.Getter;
import lombok.Setter;

@Entity
@Getter
@Setter
@Table(name = "medication_catalog")
public class MedicationCatalog {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private String code;

    @Column(nullable = false)
    private String name;

    @Column(nullable = false)
    private String spec;

    @Column(nullable = false)
    private double dose;

    @Column(name = "dose_unit", nullable = false)
    private String doseUnit;

    @Column(name = "package_count", nullable = false)
    private int packageCount;

    @Column(name = "package_unit", nullable = false)
    private String packageUnit;

    @Column(name = "should_calculate_rate", nullable = false)
    private boolean shouldCalculateRate;

    @Column(nullable = false)
    private int type;

    private String company;

    @Column(nullable = false)
    private double price;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    @Column(name = "created_by")
    private String createdBy;

    @Column(nullable = false)
    private boolean confirmed;

    @Column(name = "confirmed_by")
    private String confirmedBy;

    @Column(name = "is_deleted", nullable = false)
    private boolean deleted;

    @Column(name = "deleted_by")
    private String deletedBy;

    @Column(name = "deleted_at")
    private LocalDateTime deletedAt;
}
