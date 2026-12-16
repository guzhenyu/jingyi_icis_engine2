package com.jingyicare.jingyi_icis_engine.service.skincares;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.entity.skincares.SkincareTypeAttribute;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSkincare.PatientSkincarePlanAttrPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSkincare.PatientSkincareRecordAttrPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.GenericValuePB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.TypeEnumPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.ValueMetaPB;
import com.jingyicare.jingyi_icis_engine.repository.skincares.SkincareAttributeStore;
import com.jingyicare.jingyi_icis_engine.repository.skincares.SkincareAttributeStore.Existing;
import com.jingyicare.jingyi_icis_engine.repository.skincares.SkincareAttributeStore.Mutation;
import com.jingyicare.jingyi_icis_engine.repository.skincares.SkincareAttributeStore.Subject;
import com.jingyicare.jingyi_icis_engine.repository.skincares.SkincareTypeAttributeRepository;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;

/** 先在同一患者和科室锁内校验所有属性，得到变更集后才能开始写主表。 */
@Service
@RequiredArgsConstructor
public class SkincareAttributes {
    public record Input(long id, long parent, int code, GenericValuePB value) {
        public static Input of(PatientSkincarePlanAttrPB attr) {
            return new Input(attr.getId(), attr.getPatientSkincarePlanId(),
                attr.getSkincareAttrId(), attr.hasValue() ? attr.getValue() : null);
        }

        public static Input of(PatientSkincareRecordAttrPB attr) {
            return new Input(attr.getId(), attr.getPatientSkincareRecordId(),
                attr.getSkincareAttrId(), attr.hasValue() ? attr.getValue() : null);
        }
    }

    public enum Mode {
        ADD, UPDATE, PATCH
    }

    public List<Mutation> prepare(
        Subject subject, long parent, String dept, int type, List<Input> inputs, Mode mode
    ) {
        if (inputs.isEmpty()) return List.of();
        StatusCode missing = subject == Subject.PLAN
            ? StatusCode.PATIENT_SKINCARE_PLAN_ATTR_NOT_FOUND
            : StatusCode.PATIENT_SKINCARE_RECORD_ATTR_NOT_FOUND;
        StatusCode duplicate = subject == Subject.PLAN
            ? StatusCode.PATIENT_SKINCARE_PLAN_ATTR_ALREADY_EXISTS
            : StatusCode.PATIENT_SKINCARE_RECORD_ATTR_ALREADY_EXISTS;
        Map<Long, Existing> active = new HashMap<>();
        Map<Integer, Long> deleted = new HashMap<>();
        Set<Integer> used = new HashSet<>();
        if (parent > 0) {
            for (Existing row : storage.existing(subject, parent)) {
                if (row.deleted()) {
                    deleted.putIfAbsent(row.code(), row.id());
                } else {
                    active.put(row.id(), row);
                    used.add(row.code());
                }
            }
        }

        List<Integer> codes = new ArrayList<>();
        Set<Integer> seen = new HashSet<>();
        List<Mutation> changes = new ArrayList<>();
        for (Input input : inputs) {
            long id = input.id();
            if (id < 0 || input.parent() < 0 || input.code() < 0
                || (input.parent() != 0 && input.parent() != parent)
                || (mode == Mode.ADD && id != 0) || (mode == Mode.UPDATE && id == 0)) {
                throw new SkincareException(missing);
            }
            Existing old = active.get(id);
            if (id > 0 && (old == null || (mode == Mode.PATCH && input.parent() != parent))) {
                throw new SkincareException(missing);
            }
            int code = input.code();
            if (old != null && mode == Mode.UPDATE && code == 0) code = old.code();
            if (old != null && old.code() != code) throw new SkincareException(missing);
            if (!seen.add(code) || (id == 0 && used.contains(code))) {
                throw new SkincareException(duplicate);
            }
            if (input.value() == null && (mode != Mode.PATCH || old == null)) {
                throw new SkincareException(StatusCode.INVALID_PARAM_VALUE);
            }
            codes.add(code);
        }
        Map<Integer, SkincareTypeAttribute> definitions = new HashMap<>();
        for (SkincareTypeAttribute attr : attributes.findActiveDefinitions(dept, codes)) {
            definitions.put(attr.getId(), attr);
        }
        for (int i = 0; i < inputs.size(); i++) {
            Input input = inputs.get(i);
            int code = codes.get(i);
            SkincareTypeAttribute attr = definitions.get(code);
            if (attr == null) throw new SkincareException(StatusCode.SKINCARE_TYPE_ATTR_NOT_FOUND);
            if (attr.getSkincareTypeId() != type) {
                throw new SkincareException(StatusCode.SKINCARE_TYPE_ATTR_ID_NOT_MATCH);
            }
            String value = null;
            if (input.value() != null) {
                validate(attr, input.value());
                value = ProtoUtils.encodeGenericValue(input.value());
                if (mode == Mode.PATCH && input.id() > 0
                    && value.equals(active.get(input.id()).value())) continue;
            }
            long id = input.id() > 0 ? input.id() : deleted.getOrDefault(code, 0L);
            changes.add(new Mutation(id, code, value));
        }
        return changes;
    }

    // 多选文本以逗号连接后存入 strVal。全默认值的合法类型由定义确定。
    private static void validate(SkincareTypeAttribute attr, GenericValuePB value) {
        ValueMetaPB meta = ProtoUtils.decodeValueMeta(attr.getAttrTypePb());
        TypeEnumPB type = meta == null ? TypeEnumPB.NOT_USED : meta.getValueType();
        if (type == TypeEnumPB.NOT_USED || type == TypeEnumPB.UNRECOGNIZED
            || !Float.isFinite(value.getFloatVal()) || !Double.isFinite(value.getDoubleVal())
            || (type != TypeEnumPB.BOOL && value.getBoolVal())
            || (type != TypeEnumPB.INT32 && value.getInt32Val() != 0)
            || (type != TypeEnumPB.INT64 && value.getInt64Val() != 0)
            || (type != TypeEnumPB.FLOAT && value.getFloatVal() != 0)
            || (type != TypeEnumPB.DOUBLE && value.getDoubleVal() != 0)
            || (type != TypeEnumPB.STRING && !value.getStrVal().isEmpty())) {
            throw new SkincareException(StatusCode.INVALID_PARAM_VALUE);
        }
    }

    private final SkincareAttributeStore storage;
    private final SkincareTypeAttributeRepository attributes;
}
