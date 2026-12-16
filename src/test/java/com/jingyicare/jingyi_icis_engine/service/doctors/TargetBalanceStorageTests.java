package com.jingyicare.jingyi_icis_engine.service.doctors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.*;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;

class TargetBalanceStorageTests extends DoctorScoreDatabaseFixture {
    @Test
    void targetReplacementAcceptsZeroAndRejectsAmbiguousHistoricalTargets() {
        SetTargetBalanceReq request = SetTargetBalanceReq.newBuilder().setPid(pid)
            .setTargetDateIso8601(iso(start(0))).setTargetBalanceMl(-300).build();
        assertThat(overview.setTargetBalance(ProtoUtils.protoToJson(request)).getRt().getCode())
            .isZero();
        String zero = ProtoUtils.protoToJson(request.toBuilder().setTargetBalanceMl(0));
        assertThat(overview.setTargetBalance(zero).getRt().getCode()).isZero();
        assertThat(jdbc.queryForList("""
            SELECT target_balance_ml FROM patient_target_daily_balances
            WHERE pid = ? AND shift_start_time = ? AND NOT is_deleted
            """, Double.class, pid, start(0))).containsExactly(0d);

        jdbc.update("""
            INSERT INTO patient_target_daily_balances
                (pid, shift_start_time, target_balance_ml, modified_at, is_deleted)
            VALUES (?, ?, 450, ?, FALSE)
            """, pid, start(0), start(1));
        ReturnCode error = overview.setTargetBalance(ProtoUtils.protoToJson(request)).getRt();
        assertThat(error.getCode()).isEqualTo(StatusCode.INVALID_PARAM_VALUE.getNumber());
        assertThat(error.getMsg()).contains("多条", "核对");
        assertThat(jdbc.queryForList("""
            SELECT target_balance_ml FROM patient_target_daily_balances
            WHERE pid = ? AND shift_start_time = ? AND NOT is_deleted ORDER BY id
            """, Double.class, pid, start(0))).containsExactly(0d, 450d);
        assertThat(count("patient_target_daily_balances")).isEqualTo(3);
    }

    @Test
    void targetReplacementRollsBackSoftDeletionWhenNewValueCannotBeStored() {
        SetTargetBalanceReq old = SetTargetBalanceReq.newBuilder().setPid(pid)
            .setTargetDateIso8601(iso(start(0))).setTargetBalanceMl(300).build();
        assertThat(overview.setTargetBalance(ProtoUtils.protoToJson(old)).getRt().getCode())
            .isZero();
        jdbc.execute("ALTER TABLE patient_target_daily_balances ADD CONSTRAINT reject_target "
            + "CHECK (pid <> " + pid + " OR target_balance_ml <> 400)");
        try {
            String invalid = ProtoUtils.protoToJson(
                old.toBuilder().setTargetBalanceMl(400).build());
            assertThatThrownBy(() -> overview.setTargetBalance(invalid))
                .hasStackTraceContaining("reject_target");
        } finally {
            jdbc.execute("ALTER TABLE patient_target_daily_balances DROP CONSTRAINT reject_target");
        }
        assertThat(jdbc.queryForList("""
            SELECT target_balance_ml FROM patient_target_daily_balances
            WHERE pid = ? AND NOT is_deleted
            """, Double.class, pid)).containsExactly(300d);
    }


    @Autowired private PatientOverviewService overview;
}
