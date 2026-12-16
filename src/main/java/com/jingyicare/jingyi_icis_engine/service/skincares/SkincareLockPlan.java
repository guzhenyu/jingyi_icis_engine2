package com.jingyicare.jingyi_icis_engine.service.skincares;

import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Supplier;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.repository.skincares.PatientSkincareJdbc;
import com.jingyicare.jingyi_icis_engine.repository.skincares.PatientSkincareJdbc.Owner;
import com.jingyicare.jingyi_icis_engine.repository.skincares.PatientSkincareJdbc.Target;
import com.jingyicare.jingyi_icis_engine.repository.skincares.SkincareTypeJdbc;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;

@Service
@RequiredArgsConstructor
class SkincareLockPlan {
    int newType(String dept, Supplier<Integer> action) {
        return locks.execute(List.of(typeKey(dept)), action);
    }

    int metadata(int id, boolean attribute, boolean delete, Supplier<Integer> action) {
        Integer result = locks.executePlannedIfPresent(
            () -> SkincareTypeJdbc.owner(jdbc, id, attribute),
            owner -> List.of(typeKey(owner.dept())),
            owner -> owner.equals(SkincareTypeJdbc.owner(jdbc, id, attribute)),
            owner -> action.get(), null);
        if (result != null) return result;
        if (delete) return 0;
        throw new SkincareException(attribute ? StatusCode.SKINCARE_TYPE_ATTR_NOT_FOUND
            : StatusCode.SKINCARE_TYPE_NOT_FOUND);
    }

    long patient(Target target, long id, boolean metadata, boolean delete,
                 Function<Owner, Long> action) {
        Long result = locks.executePlannedIfPresent(
            () -> PatientSkincareJdbc.owner(jdbc, target, id, false),
            owner -> patientKeys(owner, metadata),
            owner -> owner.equals(PatientSkincareJdbc.owner(jdbc, target, id, true)),
            owner -> {
                if (!Objects.equals(owner.patientDept(), owner.department())) {
                    throw new SkincareException(StatusCode.PATIENT_DEPT_MISMATCH);
                }
                return action.apply(owner);
            }, null);
        if (result != null) return result;
        if (delete) return 0;
        throw new SkincareException(switch (target) {
            case PATIENT -> StatusCode.PATIENT_NOT_FOUND;
            case PLAN -> StatusCode.PATIENT_SKINCARE_PLAN_NOT_FOUND;
            case PLAN_ATTR -> StatusCode.PATIENT_SKINCARE_PLAN_ATTR_NOT_FOUND;
            case RECORD -> StatusCode.PATIENT_SKINCARE_RECORD_NOT_FOUND;
            case RECORD_ATTR -> StatusCode.PATIENT_SKINCARE_RECORD_ATTR_NOT_FOUND;
        });
    }

    private static String typeKey(String dept) {
        if (StrUtils.isBlank(dept)) throw new SkincareException(StatusCode.INVALID_PARAM_VALUE);
        return LockKeys.skincareType(dept);
    }

    private static List<String> patientKeys(Owner owner, boolean metadata) {
        String patient = LockKeys.patientSkincarePlan(owner.pid());
        String snapshot = LockKeys.patientSnapshot(owner.pid());
        return metadata ? List.of(patient, snapshot, typeKey(owner.department()))
            : List.of(patient, snapshot);
    }

    private final JdbcTemplate jdbc;
    private final LockExecutor locks;
}
