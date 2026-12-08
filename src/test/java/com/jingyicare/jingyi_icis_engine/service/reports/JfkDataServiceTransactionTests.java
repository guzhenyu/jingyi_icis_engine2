package com.jingyicare.jingyi_icis_engine.service.reports;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.LocalDateTime;
import java.util.List;
import java.util.function.Supplier;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.DeptMonitoringGroup;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisJfk.JfkDataSourcePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringGroupBetaPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.TypeEnumPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.ValueMeta.ValueMetaPB;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.DeptMonitoringGroupRepository;
import com.jingyicare.jingyi_icis_engine.repository.patients.PatientRecordRepository;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.monitorings.MonEnums;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.PatientMonMetaService;
import com.jingyicare.jingyi_icis_engine.service.reports.JfkDataService.DataSourcesResult;
import com.jingyicare.jingyi_icis_engine.service.reports.jfkdatasources.JfkDataSourceHandler;
import com.jingyicare.jingyi_icis_engine.service.reports.jfkdatasources.JfkDataSourceSupport;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.utils.Pair;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;

@SpringBootTest(properties = "jingyi.test.postgresql.database-name=jfk_data_sources_tx_test")
@DirtiesContext
class JfkDataServiceTransactionTests extends TestsBase {
    @Test
    void precedingFailureSkipsTheLaterLayout() {
        JfkDataSourcePB first = JfkDataSourcePB.newBuilder().setMetaId("first").build();
        JfkDataSourcePB balance = JfkDataSourcePB.newBuilder().setMetaId("balance").build();
        JfkDataSourceHandler read = mock(JfkDataSourceHandler.class);
        when(read.getMetaId()).thenReturn(first.getMetaId());
        when(read.handle(first)).thenReturn(new Pair<>(
            ReturnCode.newBuilder().setCode(StatusCode.PATIENT_NOT_FOUND_VALUE).build(), null));
        JfkDataSourceHandler.Transactional writer = mock(JfkDataSourceHandler.Transactional.class);
        when(writer.getMetaId()).thenReturn(balance.getMetaId());

        DataSourcesResult result = service(read, writer)
            .getDataSources(List.of(first, balance), resultValue -> resultValue);

        assertThat(result.returnCode().getCode()).isEqualTo(StatusCode.PATIENT_NOT_FOUND_VALUE);
        assertThat(result.failedMetaId()).isEqualTo(first.getMetaId());
        assertThat(result.dataSources()).isEmpty();
        verify(writer, never()).prepare(balance);
        verify(writer, never()).handle(balance);
    }

    @Test
    void failedFirstWriteSkipsTheLaterLayout() {
        JfkDataSourcePB first = JfkDataSourcePB.newBuilder().setMetaId("first").build();
        JfkDataSourcePB later = JfkDataSourcePB.newBuilder().setMetaId("later").build();
        ReturnCode failure = ReturnCode.newBuilder()
            .setCode(StatusCode.INTERNAL_EXCEPTION_VALUE).build();
        JfkDataSourceHandler.Transactional writer = mock(JfkDataSourceHandler.Transactional.class);
        when(writer.getMetaId()).thenReturn(first.getMetaId());
        when(writer.prepare(first)).thenReturn(() -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
            return new Pair<>(failure, null);
        });
        LayoutWriter laterWriter = mock(LayoutWriter.class);
        when(laterWriter.getMetaId()).thenReturn(later.getMetaId());
        when(laterWriter.monitoringGroupPatientId(later)).thenReturn(Long.MAX_VALUE);

        DataSourcesResult result = service(writer, laterWriter)
            .getDataSources(List.of(first, later), resultValue -> resultValue);

        assertThat(result.returnCode()).isEqualTo(failure);
        assertThat(result.failedMetaId()).isEqualTo(first.getMetaId());
        assertThat(result.dataSources()).isEmpty();
        verify(writer).prepare(first);
        verify(laterWriter, never()).prepare(later);
        verify(laterWriter, never()).handle(later);
        verify(laterWriter, never()).handleWithPatientMonitoringGroupLock(later);
    }

    @Test
    void firstWritePreparationCommitsBeforeTheRestOfTheBatchCanRollBack() {
        JfkDataSourcePB first = JfkDataSourcePB.newBuilder().setMetaId("first").build();
        JfkDataSourcePB balance = JfkDataSourcePB.newBuilder().setMetaId("balance").build();
        JfkDataSourcePB last = JfkDataSourcePB.newBuilder().setMetaId("last").build();
        JfkDataSourceHandler read = mock(JfkDataSourceHandler.class);
        when(read.getMetaId()).thenReturn(first.getMetaId());
        when(read.handle(first)).thenAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return new Pair<>(ReturnCode.getDefaultInstance(), first);
        });
        JfkDataSourceHandler.Transactional writer = mock(JfkDataSourceHandler.Transactional.class);
        when(writer.getMetaId()).thenReturn(balance.getMetaId());
        String medicationKey = LockKeys.medicationOrderGroup(Long.MAX_VALUE);
        String monitoringKey = LockKeys.patientMonitoringRecord(Long.MAX_VALUE);
        String reportKey = LockKeys.patientNursingReport(Long.MAX_VALUE);
        when(writer.transactionLockKeys(balance))
            .thenReturn(List.of(medicationKey, monitoringKey, reportKey));
        when(writer.prepare(balance)).thenAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            assertThat(countRows(medicationKey)).isZero();
            assertThat(countRows(monitoringKey)).isZero();
            assertThat(countRows(reportKey)).isZero();
            lockExecutor.execute(List.of(LAYOUT_KEY), () -> null);
            Supplier<Pair<ReturnCode, JfkDataSourcePB>> execute = () -> {
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
                assertThat(countRows(medicationKey)).isOne();
                assertThat(countRows(monitoringKey)).isOne();
                assertThat(countRows(reportKey)).isOne();
                jdbc.update(
                    "INSERT INTO app_transaction_locks(resource_key) VALUES (?)", WRITE_KEY);
                return new Pair<>(ReturnCode.getDefaultInstance(), balance);
            };
            return execute;
        });
        JfkDataSourceHandler fail = mock(JfkDataSourceHandler.class);
        when(fail.getMetaId()).thenReturn(last.getMetaId());
        when(fail.handle(last)).thenAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
            assertThat(countRows(WRITE_KEY)).isOne();
            throw new IllegalStateException("测试末尾数据源失败");
        });

        assertThatThrownBy(() -> service(read, writer, fail)
            .getDataSources(List.of(first, balance, last), resultValue -> resultValue))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("测试末尾数据源失败");
        assertThat(countRows(LAYOUT_KEY)).isOne();
        assertThat(countRows(WRITE_KEY)).isZero();
        assertThat(countRows(medicationKey)).isZero();
        assertThat(countRows(monitoringKey)).isZero();
        assertThat(countRows(reportKey)).isZero();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void laterLayoutSharesTheBatchTransaction(boolean failBatch) {
        String firstDept = "jfk_first_layout_" + failBatch;
        String laterDept = "jfk_later_layout_" + failBatch;
        long firstPid = createPatientWithBalanceGroup(firstDept);
        long laterPid = createPatientWithBalanceGroup(laterDept);
        String firstKey = LockKeys.patientMonitoringGroups(firstPid);
        String laterKey = LockKeys.patientMonitoringGroups(laterPid);
        String firstMedicationKey = LockKeys.medicationOrderGroup(firstPid);
        String laterMedicationKey = LockKeys.medicationOrderGroup(laterPid);
        String firstMonitoringKey = LockKeys.patientMonitoringRecord(firstPid);
        String laterMonitoringKey = LockKeys.patientMonitoringRecord(laterPid);
        String firstReportKey = LockKeys.patientNursingReport(firstPid);
        String laterReportKey = LockKeys.patientNursingReport(laterPid);
        assertThat(countPatientGroups(firstPid)).isZero();
        assertThat(countPatientGroups(laterPid)).isZero();
        assertThat(countRows(firstKey)).isZero();
        assertThat(countRows(laterKey)).isZero();

        JfkDataSourcePB first = JfkDataSourcePB.newBuilder().setMetaId("first").build();
        JfkDataSourcePB later = JfkDataSourcePB.newBuilder().setMetaId("later").build();
        JfkDataSourcePB last = JfkDataSourcePB.newBuilder().setMetaId("last").build();
        JfkDataSourceHandler.Transactional firstWriter =
            mock(JfkDataSourceHandler.Transactional.class);
        when(firstWriter.getMetaId()).thenReturn(first.getMetaId());
        when(firstWriter.transactionLockKeys(first))
            .thenReturn(List.of(firstMedicationKey, firstMonitoringKey, firstReportKey));
        when(firstWriter.prepare(first)).thenAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            assertThat(patientMonMetaService.listPatientMonitoringGroups(
                firstPid, firstDept, MonEnums.GROUP_TYPE_BALANCE, List.of(), "system"))
                .extracting(MonitoringGroupBetaPB::getName).containsExactly(firstDept);
            Supplier<Pair<ReturnCode, JfkDataSourcePB>> execute = () -> {
                assertThat(countPatientGroups(firstPid)).isOne();
                assertThat(countPatientGroups(laterPid)).isZero();
                assertThat(countRows(laterKey)).isOne();
                assertThat(countRows(firstMedicationKey)).isOne();
                assertThat(countRows(laterMedicationKey)).isOne();
                assertThat(countRows(firstMonitoringKey)).isOne();
                assertThat(countRows(laterMonitoringKey)).isOne();
                assertThat(countRows(firstReportKey)).isOne();
                assertThat(countRows(laterReportKey)).isOne();
                return new Pair<>(ReturnCode.getDefaultInstance(), first);
            };
            return execute;
        });

        LayoutWriter laterWriter = mock(LayoutWriter.class);
        when(laterWriter.getMetaId()).thenReturn(later.getMetaId());
        when(laterWriter.monitoringGroupPatientId(later)).thenReturn(laterPid);
        when(laterWriter.transactionLockKeys(later))
            .thenReturn(List.of(laterMedicationKey, laterMonitoringKey, laterReportKey));
        when(laterWriter.handleWithPatientMonitoringGroupLock(later)).thenAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
            assertThat(patientMonMetaService.listPatientMonitoringGroupsWithLock(
                laterPid, laterDept, MonEnums.GROUP_TYPE_BALANCE, List.of(), "system"))
                .extracting(MonitoringGroupBetaPB::getName).containsExactly(laterDept);
            return new Pair<>(ReturnCode.getDefaultInstance(), later);
        });

        JfkDataSourceHandler lastHandler = mock(JfkDataSourceHandler.class);
        when(lastHandler.getMetaId()).thenReturn(last.getMetaId());
        when(lastHandler.handle(last)).thenAnswer(invocation -> {
            assertThat(countPatientGroups(laterPid)).isOne();
            if (failBatch) throw new IllegalStateException("测试批次失败");
            return new Pair<>(ReturnCode.getDefaultInstance(), last);
        });

        JfkDataService service = service(firstWriter, laterWriter, lastHandler);
        List<JfkDataSourcePB> inputs = List.of(first, later, last);
        if (failBatch) {
            assertThatThrownBy(() -> service.getDataSources(inputs, resultValue -> resultValue))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("测试批次失败");
        } else {
            DataSourcesResult result = service.getDataSources(inputs, resultValue -> resultValue);
            assertThat(result.returnCode().getCode()).isEqualTo(StatusCode.OK_VALUE);
            assertThat(result.dataSources()).containsExactlyElementsOf(inputs);
        }

        verify(laterWriter, never()).prepare(later);
        verify(laterWriter, never()).handle(later);
        assertThat(countPatientGroups(firstPid)).isOne();
        assertThat(countRows(firstKey)).isOne();
        assertThat(countPatientGroups(laterPid)).isEqualTo(failBatch ? 0 : 1);
        assertThat(countRows(laterKey)).isEqualTo(failBatch ? 0 : 1);
        assertThat(countRows(firstMedicationKey)).isEqualTo(failBatch ? 0 : 1);
        assertThat(countRows(laterMedicationKey)).isEqualTo(failBatch ? 0 : 1);
        assertThat(countRows(firstMonitoringKey)).isEqualTo(failBatch ? 0 : 1);
        assertThat(countRows(laterMonitoringKey)).isEqualTo(failBatch ? 0 : 1);
        assertThat(countRows(firstReportKey)).isEqualTo(failBatch ? 0 : 1);
        assertThat(countRows(laterReportKey)).isEqualTo(failBatch ? 0 : 1);
    }

    private long createPatientWithBalanceGroup(String deptId) {
        LocalDateTime now = LocalDateTime.of(2026, 12, 1, 0, 0);
        String sumTypePb = ProtoUtils.encodeValueMeta(ValueMetaPB.newBuilder()
            .setValueType(TypeEnumPB.FLOAT).build());
        deptGroups.save(DeptMonitoringGroup.builder().deptId(deptId).name(deptId)
            .groupType(MonEnums.GROUP_TYPE_BALANCE).balanceRole(MonEnums.BALANCE_TYPE_IN)
            .displayOrder(1).sumTypePb(sumTypePb).isDeleted(false)
            .modifiedBy("system").modifiedAt(now).build());

        PatientRecord patient = new PatientRecord();
        patient.setDeptId(deptId);
        patient.setIcuName("JFK 出入量分组事务测试");
        patient.setAdmissionStatus(1);
        patient.setAdmissionTime(now);
        patient.setCreatedAt(now);
        return patients.save(patient).getId();
    }

    private int countPatientGroups(long pid) {
        return jdbc.queryForObject(
            "SELECT COUNT(*) FROM patient_monitoring_groups WHERE pid = ?", Integer.class, pid);
    }

    private JfkDataService service(JfkDataSourceHandler... handlers) {
        JfkDataSourceSupport support = mock(JfkDataSourceSupport.class);
        when(support.getStatusMsgList()).thenReturn(List.of("ok"));
        return new JfkDataService(support, List.of(handlers), transactionManager, lockExecutor);
    }

    private int countRows(String key) {
        return jdbc.queryForObject(
            "SELECT COUNT(*) FROM app_transaction_locks WHERE resource_key = ?",
            Integer.class, key);
    }

    private interface LayoutWriter extends JfkDataSourceHandler.Transactional,
            JfkDataSourceHandler.WithPatientMonitoringGroups {}

    private static final String LAYOUT_KEY = "jfk_tx_test_layout";
    private static final String WRITE_KEY = "jfk_tx_test_write";

    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private LockExecutor lockExecutor;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PatientMonMetaService patientMonMetaService;
    @Autowired private DeptMonitoringGroupRepository deptGroups;
    @Autowired private PatientRecordRepository patients;
}
