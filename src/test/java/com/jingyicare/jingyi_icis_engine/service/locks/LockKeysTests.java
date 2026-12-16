package com.jingyicare.jingyi_icis_engine.service.locks;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import java.time.LocalDateTime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class LockKeysTests {
    @Test
    void doctorKeysSeparateClinicalResourcesAndRejectInvalidOwners() {
        assertThat(LockKeys.doctorDiseaseMeta()).isEqualTo("doctor_disease_meta");
        assertThat(LockKeys.deptDoctorScoreType("A"))
            .isNotEqualTo(LockKeys.deptDoctorScoreType("B"));
        assertThat(LockKeys.deptDoctorScoreType("医".repeat(255))).hasSize(255);
        assertThat(LockKeys.patientDoctorScore(7)).isNotEqualTo(LockKeys.patientDoctorScore(8))
            .isNotEqualTo(LockKeys.patientTargetDailyBalance(7))
            .isNotEqualTo(LockKeys.patientDiagnosis(7))
            .isNotEqualTo(LockKeys.patientSnapshot(7));
        assertThatIllegalArgumentException().isThrownBy(() -> LockKeys.patientDoctorScore(-1));
        assertThatIllegalArgumentException().isThrownBy(() -> LockKeys.patientDiagnosis(0));
        assertThatIllegalArgumentException()
            .isThrownBy(() -> LockKeys.patientTargetDailyBalance(0));
        assertThatIllegalArgumentException().isThrownBy(() -> LockKeys.deptDoctorScoreType(" "));
    }

    @Test
    void tubeAndSkincareKeysSeparateDepartmentsAndPatients() {
        assertThat(LockKeys.tubeType("A")).isEqualTo("tube_types:A")
            .isNotEqualTo(LockKeys.tubeType("B"));
        assertThat(LockKeys.skincareType("A")).isEqualTo("skincare_types:A")
            .isNotEqualTo(LockKeys.skincareType("B"));
        assertThat(LockKeys.patientTubeRecord(7)).isEqualTo("patient_tube_records:7");
        assertThat(LockKeys.patientSkincarePlan(7)).isEqualTo("patient_skincare_plans:7");
        assertThatIllegalArgumentException().isThrownBy(() -> LockKeys.patientTubeRecord(0));
        assertThatIllegalArgumentException().isThrownBy(() -> LockKeys.patientSkincarePlan(-1));
        assertThatIllegalArgumentException().isThrownBy(() -> LockKeys.tubeType(" "));
        assertThatIllegalArgumentException().isThrownBy(() -> LockKeys.skincareType(null));
        String dept = "科".repeat(255);
        assertThat(LockKeys.tubeType(dept)).hasSize(255);
        assertThat(LockKeys.skincareType(dept)).hasSize(255);
    }

    @Test
    void separatesLisMetadataPatientReportsAndCriticalResults() {
        assertThat(LockKeys.lisMetadata()).isEqualTo("lis_metadata");
        assertThat(LockKeys.patientLisItem(1)).isEqualTo("patient_lis_item:1")
            .isNotEqualTo(LockKeys.patientLisItem(2))
            .isNotEqualTo(LockKeys.patientCriticalLis(1));
        assertThatIllegalArgumentException().isThrownBy(() -> LockKeys.patientLisItem(0));
    }

    @Test
    void shouldScopeBedKeysByDepartmentAndRoundCountTimeToMicros() {
        LocalDateTime time = LocalDateTime.parse("2026-11-03T23:59:59.999999900");
        LocalDateTime nextDay = LocalDateTime.parse("2026-11-04T00:00");
        assertThat(LockKeys.bedConfig("icu")).isEqualTo("bed_configs:icu")
            .isNotEqualTo(LockKeys.bedConfig("icu2"));
        assertThat(LockKeys.BedCount("icu", time)).isEqualTo("bed_counts:icu:" + nextDay)
            .isEqualTo(LockKeys.BedCount("icu", nextDay))
            .isNotEqualTo(LockKeys.BedCount("icu2", nextDay))
            .isNotEqualTo(LockKeys.BedCount("icu", nextDay.plusNanos(1000)));
    }

    @Test
    void shouldScopeDepartmentCatalogSeparatelyFromIndividualDepartments() {
        assertThat(LockKeys.departments()).isEqualTo("departments")
            .isNotEqualTo(LockKeys.department("departments"));
    }

    @Test
    void shouldScopeRoleKeysToRoleId() {
        assertThat(LockKeys.role(1)).isEqualTo("role:1")
            .isNotEqualTo(LockKeys.role(2))
            .isNotEqualTo(LockKeys.account("1"));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void shouldRejectNonPositiveRoleIds(int roleId) {
        assertThatIllegalArgumentException().isThrownBy(() -> LockKeys.role(roleId));
    }

    @Test
    void shouldScopeAccountKeysToRbacAccountId() {
        assertThat(LockKeys.account("admin")).isEqualTo("account:admin")
            .isNotEqualTo(LockKeys.account("other-account"))
            .isNotEqualTo(LockKeys.department("admin"));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "\t\n"})
    void shouldRejectMissingRbacAccountId(String invalid) {
        assertThatIllegalArgumentException().isThrownBy(() -> LockKeys.account(invalid));
    }

    @Test
    void shouldUseReadableDeviceKeys() {
        assertThat(LockKeys.deviceInfo("00063", "1号监护仪")).isEqualTo("device_infos:00063:1号监护仪");
        assertThat(LockKeys.deviceIp("10.0.0.1")).isEqualTo("device_ip:10.0.0.1");
        assertThat(LockKeys.deviceIp("2001:db8::1")).isEqualTo("device_ip:2001:db8::1");
    }

    @Test
    void shouldKeepDeviceNamesAndIpsDistinct() {
        assertThat(LockKeys.deviceInfo("icu", "a:b"))
            .isEqualTo("device_infos:icu:a:b")
            .isNotEqualTo(LockKeys.deviceInfo("icu:a", "b"))
            .isNotEqualTo(LockKeys.deviceInfo("other", "a:b"))
            .isNotEqualTo(LockKeys.deviceInfo("icu", "A:B"));
        assertThat(LockKeys.deviceInfo("icu%3Aa", "b"))
            .isNotEqualTo(LockKeys.deviceInfo("icu:a", "b"));
        assertThat(LockKeys.deviceInfo("", "")).isNotEqualTo(LockKeys.deviceInfo("", " "));
        assertThat(LockKeys.deviceIp("10.0.0.1"))
            .isNotEqualTo(LockKeys.deviceInfo("", "10.0.0.1"))
            .isNotEqualTo(LockKeys.deviceIp("10.0.0.2"));
    }

    @Test
    void shouldTruncateDeviceNameKeyAfterJoiningAt255CodePoints() {
        String prefix = "device_infos:00063:";
        String name = "机".repeat(254 - prefix.length()) + "📟";
        assertThat(LockKeys.deviceInfo("00063", name)).isEqualTo(prefix + name);
        assertThat(LockKeys.deviceInfo("00063", name + "甲")).isEqualTo(prefix + name);
    }

    @Test
    void shouldTruncateDeviceIpKeyIncludingItsPrefix() {
        String prefix = "device_ip:";
        String value = "1".repeat(255 - prefix.length());
        assertThat(LockKeys.deviceIp(value)).isEqualTo(prefix + value);
        assertThat(LockKeys.deviceIp(value + "2")).isEqualTo(prefix + value);
    }

    @Test
    void shouldScopeBgaParamKeysToDepartment() {
        assertThat(LockKeys.bgaParam("icu")).isEqualTo("bga_params:icu")
            .isNotEqualTo(LockKeys.bgaParam("other-icu"))
            .isNotEqualTo(LockKeys.department("icu"));
        assertThat(LockKeys.bgaSyncSource("icu")).isEqualTo(LockKeys.deptSystemSettings("icu", 16))
            .isNotEqualTo(LockKeys.bgaSyncSource("other-icu"))
            .isNotEqualTo(LockKeys.bgaParam("icu"));
        String key = LockKeys.bgaSyncSource("科".repeat(255));
        assertThat(key.codePointCount(0, key.length())).isEqualTo(255);
        String paramKey = LockKeys.bgaParam("科".repeat(255));
        assertThat(paramKey.codePointCount(0, paramKey.length())).isEqualTo(255);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "\t\n"})
    void shouldRejectMissingBgaDepartment(String invalid) {
        assertThatIllegalArgumentException().isThrownBy(() -> LockKeys.bgaParam(invalid));
        assertThatIllegalArgumentException().isThrownBy(() -> LockKeys.bgaSyncSource(invalid));
    }

    @Test
    void shouldUseSharedMonitoringParamListKey() {
        assertThat(LockKeys.monitoringParam()).isEqualTo("monitoring_params");
    }

    @Test
    void shouldScopeDepartmentMonitoringConfigurationToOneKey() {
        assertThat(LockKeys.deptMonitoringGroup("icu"))
            .isEqualTo("dept_monitoring_groups:icu")
            .isNotEqualTo(LockKeys.deptMonitoringGroup("other-icu"))
            .isNotEqualTo(LockKeys.department("icu"))
            .isNotEqualTo(LockKeys.monitoringParam());
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "\t\n"})
    void shouldRejectMissingMonitoringDepartment(String invalid) {
        assertThatIllegalArgumentException()
            .isThrownBy(() -> LockKeys.deptMonitoringGroup(invalid));
    }

    @Test
    void shouldScopePatientMonitoringConfigurationToOneKey() {
        assertThat(LockKeys.patientMonitoringGroups(42L))
            .isEqualTo("patient_monitoring_groups:42")
            .isNotEqualTo(LockKeys.patientMonitoringGroups(43L))
            .isNotEqualTo(LockKeys.deptMonitoringGroup("42"))
            .isNotEqualTo(LockKeys.patientMonitoringRecord(42L));
    }

    @Test
    void shouldScopeScoreKeysToDepartmentAndCode() {
        assertThat(LockKeys.deptScoreGroup("icu"))
            .isEqualTo("dept_score_groups:icu");
        assertThat(LockKeys.deptScoreGroup("icu", "gcs"))
            .isEqualTo("dept_score_groups:icu:gcs")
            .isNotEqualTo(LockKeys.deptScoreGroup("other-icu", "gcs"))
            .isNotEqualTo(LockKeys.deptScoreGroup("icu", "rass"))
            .isNotEqualTo(LockKeys.deptScoreGroup("icu"));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "\t\n"})
    void shouldRejectMissingDepartmentOrScoreCode(String invalid) {
        assertThatIllegalArgumentException()
            .isThrownBy(() -> LockKeys.deptScoreGroup(invalid));
        assertThatIllegalArgumentException()
            .isThrownBy(() -> LockKeys.deptScoreGroup(invalid, "gcs"));
        assertThatIllegalArgumentException()
            .isThrownBy(() -> LockKeys.deptScoreGroup("icu", invalid));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "2026-11-03T12:00:00",
        "2026-11-03T12:00:30.123456789",
        "2026-11-03T23:59:59.999999999"
    })
    void shouldPreserveEffectiveTimePrecision(LocalDateTime input) {
        assertThat(LockKeys.nursingRecord(42L, input))
            .isEqualTo("nursing_record:42:" + input);
    }

    @Test
    void shouldDistinguishPatientsAndEffectiveTimes() {
        LocalDateTime time = LocalDateTime.of(2026, 11, 3, 12, 0);
        String key = LockKeys.nursingRecord(42L, time);

        assertThat(key).isNotEqualTo(LockKeys.nursingRecord(43L, time));
        assertThat(key).isNotEqualTo(LockKeys.nursingRecord(42L, time.plusNanos(1)));
    }

    @Test
    void shouldScopeSnapshotKeyToPatient() {
        String key = LockKeys.patientSnapshot(42L);

        assertThat(key).isEqualTo("patient_snapshot:42");
        assertThat(key).isNotEqualTo(LockKeys.patientSnapshot(43L));
        assertThat(key).isNotEqualTo(LockKeys.medicationOrderGroup(42L));
    }

    @Test
    void shouldScopePatientScoreAndMonitoringKeysAndUseDatabasePrecision() {
        LocalDateTime time = LocalDateTime.parse("2026-11-03T12:00:30.123456100");
        LocalDateTime databaseTime = time.withNano(123456000);
        assertThat(LockKeys.patientScore(42L, "gcs", time))
            .isEqualTo("patient_score:42:gcs:" + databaseTime)
            .isNotEqualTo(LockKeys.patientScore(43L, "gcs", time))
            .isNotEqualTo(LockKeys.patientScore(42L, "rass", time))
            .isNotEqualTo(LockKeys.patientMonitoringRecord(42L));
        assertThat(LockKeys.patientMonitoringRecord(42L))
            .isEqualTo("patient_monitoring_record:42")
            .isNotEqualTo(LockKeys.patientMonitoringRecord(43L))
            .isNotEqualTo(LockKeys.medicationOrderGroup(42L));
    }

    @Test
    void shouldScopeNursingReportLockByPatient() {
        assertThat(LockKeys.patientNursingReport(42L))
            .isEqualTo("patient_nursing_reports:42")
            .isNotEqualTo(LockKeys.patientNursingReport(43L))
            .isNotEqualTo(LockKeys.patientMonitoringRecord(42L))
            .isNotEqualTo(LockKeys.medicationOrderGroup(42L));
    }

    @Test
    void shouldScopeCriticalLisLockByPatient() {
        assertThat(LockKeys.patientCriticalLis(42L))
            .isEqualTo("patient_critical_lis:42")
            .isNotEqualTo(LockKeys.patientCriticalLis(43L))
            .isNotEqualTo(LockKeys.patientNursingReport(42L));
    }

    @Test
    void shouldRejectInvalidPatientTimedResources() {
        LocalDateTime time = LocalDateTime.of(2026, 11, 3, 12, 0);
        assertThatIllegalArgumentException()
            .isThrownBy(() -> LockKeys.patientScore(0L, "gcs", time));
        assertThatIllegalArgumentException()
            .isThrownBy(() -> LockKeys.patientScore(42L, " ", time));
        assertThatIllegalArgumentException()
            .isThrownBy(() -> LockKeys.patientScore(42L, "gcs", null));
    }

    @ParameterizedTest
    @ValueSource(longs = {0L, -1L})
    void shouldRejectNonPositivePatientIds(long pid) {
        assertThatIllegalArgumentException().isThrownBy(() ->
            LockKeys.patientMonitoringGroups(pid));
        assertThatIllegalArgumentException().isThrownBy(() ->
            LockKeys.patientMonitoringRecord(pid));
        assertThatIllegalArgumentException().isThrownBy(() ->
            LockKeys.patientNursingReport(pid));
        assertThatIllegalArgumentException().isThrownBy(() ->
            LockKeys.patientCriticalLis(pid));
        assertThatIllegalArgumentException().isThrownBy(() ->
            LockKeys.nursingRecord(pid, LocalDateTime.of(2026, 11, 3, 12, 0)));
        assertThatIllegalArgumentException().isThrownBy(() ->
            LockKeys.patientSnapshot(pid));
    }

    @Test
    void shouldRejectMissingEffectiveTime() {
        assertThatIllegalArgumentException().isThrownBy(() -> LockKeys.nursingRecord(42L, null));
    }
}
