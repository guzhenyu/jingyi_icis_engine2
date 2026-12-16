package com.jingyicare.jingyi_icis_engine.repository.skincares;

import java.time.LocalDateTime;
import java.util.List;

import jakarta.persistence.EntityManager;

import org.springframework.stereotype.Repository;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.entity.skincares.*;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;

/** 各列表在同一条 SQL 内取得主项和属性。查询已删除主项时保持原有的子项过滤语义。 */
@Repository
@RequiredArgsConstructor
public class SkincareQueries {
    public record TypeRow(SkincareType type, SkincareTypeAttribute attr) {}
    public record PlanRow(PatientSkincarePlan plan, PatientSkincarePlanAttr attr) {}
    public record RecordRow(PatientSkincareRecord record, PatientSkincareRecordAttr attr) {}

    public List<TypeRow> types(int id, String dept, String type, String name, int deleted) {
        return em.createQuery("""
            select t, a from SkincareType t
            left join SkincareTypeAttribute a on a.skincareTypeId = t.id
                and a.isDeleted = :childDeleted
            where (:id <= 0 or t.id = :id) and (:dept = '' or t.deptId = :dept)
              and (:type = '' or t.type = :type) and (:name = '' or t.name = :name)
              and (:allRows = true or t.isDeleted = :deleted)
            order by t.id, a.displayOrder, a.id
            """, TypeRow.class)
            .setParameter("id", id).setParameter("dept", filter(dept))
            .setParameter("type", filter(type)).setParameter("name", filter(name))
            .setParameter("allRows", deleted < 0).setParameter("deleted", deleted > 0)
            .setParameter("childDeleted", deleted > 0).getResultList();
    }

    public List<SkincareTypeAttribute> typeAttributes(
        int id, int typeId, String code, String name, int category,
        int initial, int maintenance, int show, int deleted
    ) {
        return em.createQuery("""
            select a from SkincareTypeAttribute a
            where (:id <= 0 or a.id = :id) and (:type <= 0 or a.skincareTypeId = :type)
              and (:code = '' or a.attrCode = :code) and (:name = '' or a.attrName = :name)
              and (:category <= 0 or a.categoryId = :category)
              and (cast(:initial as boolean) is null or a.isInitial = :initial)
              and (cast(:maintenance as boolean) is null or a.isMaintenance = :maintenance)
              and (cast(:show as boolean) is null or a.showInTable = :show)
              and (cast(:deleted as boolean) is null or a.isDeleted = :deleted)
            order by a.skincareTypeId, a.displayOrder, a.id
            """, SkincareTypeAttribute.class)
            .setParameter("id", id).setParameter("type", typeId)
            .setParameter("code", filter(code)).setParameter("name", filter(name))
            .setParameter("category", category)
            .setParameter("initial", flag(initial))
            .setParameter("maintenance", flag(maintenance))
            .setParameter("show", flag(show))
            .setParameter("deleted", flag(deleted)).getResultList();
    }

    public List<PlanRow> plans(
        long id, String dept, long pid, int parentId, int deleted,
        LocalDateTime start, LocalDateTime end
    ) {
        return em.createQuery("""
            select p, a from PatientSkincarePlan p
            left join PatientSkincarePlanAttr a on a.patientSkincarePlanId = p.id
                and a.isDeleted = :childDeleted
            where (:id <= 0 or p.id = :id) and (:dept = '' or p.deptId = :dept)
              and (:pid <= 0 or p.pid = :pid) and (:parent <= 0 or p.skincareTypeId = :parent)
              and (:allRows = true or p.isDeleted = :deleted)
              and p.createdAt between :start and :end
            order by p.createdAt desc, p.id desc, a.skincareAttrId, a.id
            """, PlanRow.class)
            .setParameter("id", id).setParameter("dept", filter(dept))
            .setParameter("pid", pid).setParameter("parent", parentId)
            .setParameter("allRows", deleted < 0).setParameter("deleted", deleted > 0)
            .setParameter("childDeleted", deleted > 0)
            .setParameter("start", start).setParameter("end", end).getResultList();
    }

    public List<PatientSkincarePlanAttr> planAttrs(
        long id, long parentId, int code, int deleted
    ) {
        return em.createQuery("""
            select a from PatientSkincarePlanAttr a
            where (:id <= 0 or a.id = :id)
              and (:parent <= 0 or a.patientSkincarePlanId = :parent)
              and (:code <= 0 or a.skincareAttrId = :code)
              and (:allRows = true or a.isDeleted = :deleted)
            order by a.patientSkincarePlanId, a.skincareAttrId, a.id
            """, PatientSkincarePlanAttr.class)
            .setParameter("id", id).setParameter("parent", parentId)
            .setParameter("code", code).setParameter("allRows", deleted < 0)
            .setParameter("deleted", deleted > 0).getResultList();
    }

    public List<RecordRow> records(
        long id, String dept, long pid, long parentId, int deleted,
        LocalDateTime start, LocalDateTime end
    ) {
        return em.createQuery("""
            select p, a from PatientSkincareRecord p
            left join PatientSkincareRecordAttr a on a.patientSkincareRecordId = p.id
                and a.isDeleted = :childDeleted
            where (:id <= 0 or p.id = :id) and (:dept = '' or p.deptId = :dept)
              and (:pid <= 0 or p.pid = :pid)
              and (:parent <= 0 or p.patientSkincarePlanId = :parent)
              and (:allRows = true or p.isDeleted = :deleted)
              and p.createdAt between :start and :end
            order by p.createdAt desc, p.id desc, a.skincareAttrId, a.id
            """, RecordRow.class)
            .setParameter("id", id).setParameter("dept", filter(dept))
            .setParameter("pid", pid).setParameter("parent", parentId)
            .setParameter("allRows", deleted < 0).setParameter("deleted", deleted > 0)
            .setParameter("childDeleted", deleted > 0)
            .setParameter("start", start).setParameter("end", end).getResultList();
    }

    public List<PatientSkincareRecordAttr> recordAttrs(
        long id, long parentId, int code, int deleted
    ) {
        return em.createQuery("""
            select a from PatientSkincareRecordAttr a
            where (:id <= 0 or a.id = :id)
              and (:parent <= 0 or a.patientSkincareRecordId = :parent)
              and (:code <= 0 or a.skincareAttrId = :code)
              and (:allRows = true or a.isDeleted = :deleted)
            order by a.patientSkincareRecordId, a.skincareAttrId, a.id
            """, PatientSkincareRecordAttr.class)
            .setParameter("id", id).setParameter("parent", parentId)
            .setParameter("code", code).setParameter("allRows", deleted < 0)
            .setParameter("deleted", deleted > 0).getResultList();
    }

    private static String filter(String value) {
        return StrUtils.isBlank(value) ? "" : value;
    }

    private static Boolean flag(int value) {
        return value < 0 ? null : value > 0;
    }

    private final EntityManager em;
}
