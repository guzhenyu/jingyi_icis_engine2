package com.jingyicare.jingyi_icis_engine.service.orders.nursing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntSupplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.annotation.DirtiesContext;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import com.jingyicare.jingyi_icis_engine.entity.medications.MedicalOrder;
import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationFrequency;
import com.jingyicare.jingyi_icis_engine.entity.nursingorders.NursingExecutionRecord;
import com.jingyicare.jingyi_icis_engine.entity.nursingorders.NursingOrder;
import com.jingyicare.jingyi_icis_engine.entity.nursingorders.NursingOrderTemplate;
import com.jingyicare.jingyi_icis_engine.entity.nursingorders.NursingOrderTemplateGroup;
import com.jingyicare.jingyi_icis_engine.entity.patients.PatientRecord;
import com.jingyicare.jingyi_icis_engine.entity.snapshots.PatientSnapshot;
import com.jingyicare.jingyi_icis_engine.entity.users.RbacDepartment;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.AddNursingOrdersReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.DeleteNursingExeRecordReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.DeleteNursingOrderReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.DeleteNursingOrderTemplateGroupReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.DeleteNursingOrderTemplateReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetNursingOrderDetailsReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetNursingOrderDetailsResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetNursingOrderReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetNursingOrderResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetNursingOrderTemplatesReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetNursingOrderTemplatesResp;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.GetNursingOrdersReq;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.UpdateNursingExeRecordReq;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationFrequencySpec;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisNursingOrder.MedicalOrderTypeNamePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisNursingOrder.NursingOrderConfigPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisNursingOrder.NursingOrderIssueInputPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisNursingOrder.NursingOrderTemplatePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisNursingOrderViews
    .NursingExecutionRecordPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisNursingOrderViews.NursingOrderGroupViewPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisNursingOrderViews.NursingOrderViewPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisNursingRecord.NursingRecordPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisNursingScore.ScoreGroupPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.NursingOrderCompletionPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.PatientSnapshotPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisSnapshot.ScoreRecordFactPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.ReturnCode;
import com.jingyicare.jingyi_icis_engine.repository.medications.MedicalOrderRepository;
import com.jingyicare.jingyi_icis_engine.repository.medications.MedicationFrequencyRepository;
import com.jingyicare.jingyi_icis_engine.repository.nursingorders.NursingExecutionRecordRepository;
import com.jingyicare.jingyi_icis_engine.repository.nursingorders.NursingOrderRepository;
import com.jingyicare.jingyi_icis_engine.repository.nursingorders.NursingOrderTemplateGroupRepository;
import com.jingyicare.jingyi_icis_engine.repository.nursingorders.NursingOrderTemplateRepository;
import com.jingyicare.jingyi_icis_engine.repository.patients.PatientRecordRepository;
import com.jingyicare.jingyi_icis_engine.repository.snapshots.PatientSnapshotRepository;
import com.jingyicare.jingyi_icis_engine.repository.users.RbacDepartmentRepository;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.orders.medication.MedicationOrderEnums;
import com.jingyicare.jingyi_icis_engine.service.orders.meta.frequencies.MedicationFrequencyCommand;
import com.jingyicare.jingyi_icis_engine.service.orders.meta.nursing.NursingOrderTemplateMetaService;
import com.jingyicare.jingyi_icis_engine.service.patients.PatientEnums;
import com.jingyicare.jingyi_icis_engine.service.settings.SettingsStore;
import com.jingyicare.jingyi_icis_engine.service.snapshots.SnapshotService;
import com.jingyicare.jingyi_icis_engine.testutils.PatientTestUtils;
import com.jingyicare.jingyi_icis_engine.testutils.TestsBase;
import com.jingyicare.jingyi_icis_engine.utils.Pair;
import com.jingyicare.jingyi_icis_engine.utils.ProtoUtils;
import com.jingyicare.jingyi_icis_engine.utils.TimeUtils;

@SpringBootTest(properties = "jingyi.test.postgresql.database-name=nursing_order_transaction_test")
@DirtiesContext
class NursingOrderTransactionTests extends TestsBase {
    @BeforeEach
    void login() {
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(
                "admin", null, AuthorityUtils.createAuthorityList("ROLE_1")));
    }

    @AfterEach
    void logout() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void batchSigningRejectsLateInvalidStopTimeAndInBatchDuplicates() {
        long pid = createPatient(301L).getId();
        NursingOrderTemplate template = createTemplate("签发回滚测试组");
        NursingOrderIssueInputPB valid = orderFromTemplate(template);
        NursingOrderIssueInputPB invalid = valid.toBuilder()
            .setOrderTimeIso8601(iso(START.plusHours(2)))
            .setStopTimeIso8601(iso(START.plusHours(1))).build();

        assertThat(sign(pid, valid, invalid)).isEqualTo(
            StatusCode.NURSING_ORDER_STOP_TIME_IS_NOT_AFTER_ORDER_TIME_VALUE);
        assertThat(orderRepo.findByPidAndIsDeletedFalse(pid)).isEmpty();
        assertThat(sign(pid, valid, valid))
            .isEqualTo(StatusCode.NURSING_ORDER_ALREADY_EXISTS_VALUE);
        assertThat(orderRepo.findByPidAndIsDeletedFalse(pid)).isEmpty();
        assertThat(sign(pid, valid)).isEqualTo(StatusCode.OK_VALUE);
    }

    @Test
    void invalidHisOrderRollsBackEarlierInsertAndUpdate() {
        PatientRecord patient = createPatient(302L);
        MedicalOrder initial = medicalOrder(patient, "nursing-his-update", START, FREQUENCY);
        medOrderRepo.save(initial);
        assertThat(listStatus(patient.getId())).isEqualTo(StatusCode.OK_VALUE);

        initial.setMedicationNote("不得写入的备注");
        medOrderRepo.save(initial);
        medOrderRepo.save(medicalOrder(
            patient, "nursing-his-new", START.plusMinutes(1), FREQUENCY));
        String unsupported = createUnsupportedFrequency("nursing_transaction_unsupported");
        medOrderRepo.save(medicalOrder(patient, "nursing-his-invalid", START.plusMinutes(2),
            unsupported));

        assertThat(listStatus(patient.getId())).isEqualTo(
            StatusCode.NURSING_ORDER_FREQUENCY_NOT_EXISTS_VALUE);
        assertThat(detail(patient.getId()).getRt().getCode()).isEqualTo(
            StatusCode.NURSING_ORDER_FREQUENCY_NOT_EXISTS_VALUE);
        assertThat(orderRepo.findByMedicalOrderId(initial.getOrderId()).orElseThrow().getName())
            .isEqualTo("机械深度排痰");
        assertThat(orderRepo.findByMedicalOrderId("nursing-his-new")).isEmpty();
        assertThat(orderRepo.findByMedicalOrderId("nursing-his-invalid")).isEmpty();
        Integer count = jdbc.queryForObject(
            "SELECT COUNT(*) FROM nursing_execution_records WHERE pid = ?",
            Integer.class, patient.getId());
        assertThat(count).isZero();
    }

    @Test
    void hisSyncKeepsTheOriginalIcuAdmissionForAnExistingOrder() {
        PatientRecord original = createPatient(303L);
        PatientRecord next = createPatient(304L);
        next.setHisPatientId(original.getHisPatientId());
        patientRepo.save(next);

        MedicalOrder source = medicalOrder(original, "nursing-his-owner", START, FREQUENCY);
        medOrderRepo.save(source);
        assertThat(listStatus(original.getId())).isEqualTo(StatusCode.OK_VALUE);

        source.setMedicationNote("另一条住院记录不能改写");
        medOrderRepo.save(source);
        assertThat(listStatus(next.getId())).isEqualTo(StatusCode.OK_VALUE);

        NursingOrder stored = orderRepo.findByMedicalOrderId(source.getOrderId()).orElseThrow();
        assertThat(stored.getPid()).isEqualTo(original.getId());
        assertThat(stored.getName()).isEqualTo("机械深度排痰");
        assertThat(orderRepo.findByPidAndIsDeletedFalse(next.getId())).isEmpty();
    }

    @Test
    void departmentOverrideAppliesOnNextSyncAndRequiresExactTypeAndName() {
        PatientRecord patient = createPatientInNewDepartment(310L, "nursing-rules-override");
        PatientRecord other = createPatient(311L);
        MedicalOrder defaultOrder = medicalOrder(patient, "rules-default", START, FREQUENCY);
        MedicalOrder custom = medicalOrder(patient, "rules-custom", START, FREQUENCY);
        custom.setOrderName("护嘱规则测试项目");
        medOrderRepo.saveAll(List.of(defaultOrder, custom));

        assertThat(listStatus(patient.getId())).isEqualTo(StatusCode.OK_VALUE);
        assertThat(orderRepo.findByMedicalOrderId(defaultOrder.getOrderId())).isPresent();
        assertThat(orderRepo.findByMedicalOrderId(custom.getOrderId())).isEmpty();

        saveRules(patient.getDeptId(), rulesFor(custom));
        MedicalOrder wrongType = medicalOrder(patient, "rules-wrong-type", START, FREQUENCY);
        wrongType.setOrderType("文本");
        wrongType.setOrderName(custom.getOrderName());
        MedicalOrder partialName = medicalOrder(patient, "rules-partial-name", START, FREQUENCY);
        partialName.setOrderName(custom.getOrderName() + "（附加）");
        MedicalOrder newDefault = medicalOrder(patient, "rules-new-default", START, FREQUENCY);
        MedicalOrder otherDefault = medicalOrder(other, "rules-other-dept", START, FREQUENCY);
        medOrderRepo.saveAll(List.of(wrongType, partialName, newDefault, otherDefault));

        assertThat(listStatus(patient.getId())).isEqualTo(StatusCode.OK_VALUE);
        assertThat(orderRepo.findByPidAndIsDeletedFalse(patient.getId()))
            .extracting(NursingOrder::getMedicalOrderId)
            .containsExactlyInAnyOrder(defaultOrder.getOrderId(), custom.getOrderId());
        assertThat(listStatus(other.getId())).isEqualTo(StatusCode.OK_VALUE);
        assertThat(orderRepo.findByMedicalOrderId(otherDefault.getOrderId())).isPresent();

        custom.setMedicationNote("仍匹配的护嘱继续同步内容");
        medOrderRepo.save(custom);
        assertThat(listStatus(patient.getId())).isEqualTo(StatusCode.OK_VALUE);
        assertThat(orderRepo.findByMedicalOrderId(custom.getOrderId()).orElseThrow().getName())
            .isEqualTo("护嘱规则测试项目 - 仍匹配的护嘱继续同步内容");
    }

    @Test
    void emptyDepartmentRulesStopNewImportsButKeepStopAndCancelSync() {
        PatientRecord patient = createPatientInNewDepartment(312L, "nursing-rules-empty");
        MedicalOrder stopped = medicalOrder(patient, "rules-stopped", START, FREQUENCY);
        MedicalOrder canceled = medicalOrder(patient, "rules-canceled", START, FREQUENCY);
        MedicalOrder statusOnly = medicalOrder(patient, "rules-status-only", START, FREQUENCY);
        medOrderRepo.saveAll(List.of(stopped, canceled, statusOnly));
        assertThat(listStatus(patient.getId())).isEqualTo(StatusCode.OK_VALUE);

        NursingOrder previous = orderRepo.findByMedicalOrderId(stopped.getOrderId()).orElseThrow();
        LocalDateTime completedAt = START.plusMinutes(5);
        NursingExecutionRecord execution = createExecution(previous, completedAt, false);
        saveRules(patient.getDeptId(), NursingOrderConfigPB.getDefaultInstance());

        LocalDateTime stopAt = START.plusHours(1);
        LocalDateTime cancelAt = START.plusHours(2);
        stopped.setStopTime(stopAt);
        stopped.setOrderingDoctor("停止医生");
        stopped.setMedicationNote("只更新停嘱信息");
        stopped.setFreqCode(createUnsupportedFrequency("nursing_rules_unsupported"));
        canceled.setStopTime(stopAt);
        canceled.setCancelTime(cancelAt);
        canceled.setFreqCode(null);
        statusOnly.setStatus("已取消");
        MedicalOrder newOrder = medicalOrder(patient, "rules-empty-new", START, FREQUENCY);
        medOrderRepo.saveAll(List.of(stopped, canceled, statusOnly, newOrder));

        LocalDateTime beforeSync = TimeUtils.getNowUtc().withSecond(0).withNano(0);
        assertThat(listStatus(patient.getId())).isEqualTo(StatusCode.OK_VALUE);
        LocalDateTime afterSync = TimeUtils.getNowUtc().withSecond(0).withNano(0);

        NursingOrder stored = orderRepo.findByMedicalOrderId(stopped.getOrderId()).orElseThrow();
        assertThat(stored.getId()).isEqualTo(previous.getId());
        assertThat(stored.getStopTime()).isEqualTo(stopAt);
        assertThat(stored.getStopBy()).isEqualTo("停止医生");
        assertThat(stored.getName()).isEqualTo(previous.getName());
        assertThat(stored.getNote()).isEqualTo(previous.getNote());
        assertThat(stored.getMedicationFreqCode()).isEqualTo(FREQUENCY);
        NursingOrder canceledOrder =
            orderRepo.findByMedicalOrderId(canceled.getOrderId()).orElseThrow();
        assertThat(canceledOrder.getStopTime()).isEqualTo(cancelAt);
        assertThat(orderRepo.findByMedicalOrderId(statusOnly.getOrderId()).orElseThrow()
            .getStopTime()).isBetween(beforeSync, afterSync);
        assertThat(orderRepo.findByMedicalOrderId(newOrder.getOrderId())).isEmpty();
        assertThat(recordRepo.findById(execution.getId()).orElseThrow())
            .usingRecursiveComparison().isEqualTo(execution);

        stopped.setStopTime(null);
        medOrderRepo.save(stopped);
        assertThat(listStatus(patient.getId())).isEqualTo(StatusCode.OK_VALUE);
        assertThat(orderRepo.findByMedicalOrderId(stopped.getOrderId()).orElseThrow().getStopTime())
            .isEqualTo(stopAt);

        stopped.setStatus("已取消");
        medOrderRepo.save(stopped);
        assertThat(listStatus(patient.getId())).isEqualTo(StatusCode.OK_VALUE);
        assertThat(orderRepo.findByMedicalOrderId(stopped.getOrderId()).orElseThrow().getStopTime())
            .isEqualTo(stopAt);
    }

    @Test
    void fullHisSyncKeepsTheEarlierStatusOnlyCancellationCutoff() {
        PatientRecord patient = createPatient(319L);
        MedicalOrder source = medicalOrder(patient, "full-sync-canceled", START, "test_bid");
        LocalDateTime morning = START.plusHours(2);
        LocalDateTime cutoff = START.plusHours(8);
        LocalDateTime dayEnd = START.plusDays(1);
        source.setStatus("已取消");
        source.setStopTime(cutoff);
        medOrderRepo.save(source);

        List<NursingExecutionRecordPB> before = plannedExecutions(patient.getId(), START, dayEnd);
        assertThat(before).extracting(NursingOrderTransactionTests::plannedAt)
            .containsExactly(morning);
        NursingOrder order = orderRepo.findByMedicalOrderId(source.getOrderId()).orElseThrow();
        assertThat(order.getStopTime()).isEqualTo(cutoff);

        source.setStopTime(null);
        medOrderRepo.save(source);
        assertThat(plannedExecutions(patient.getId(), START, dayEnd))
            .containsExactlyElementsOf(before);
        assertThat(orderRepo.findById(order.getId()).orElseThrow().getStopTime())
            .isEqualTo(cutoff);

        source.setCancelTime(cutoff.plusMinutes(1));
        medOrderRepo.save(source);
        assertThat(plannedExecutions(patient.getId(), START, dayEnd))
            .extracting(NursingOrderTransactionTests::plannedAt).containsExactly(morning, cutoff);
        assertThat(orderRepo.findById(order.getId()).orElseThrow().getStopTime())
            .isEqualTo(cutoff.plusMinutes(1));
    }

    @Test
    void invalidMatchingOrderLeavesExcludedStopUnchanged() {
        PatientRecord patient = createPatientInNewDepartment(313L, "nursing-rules-atomic");
        MedicalOrder stopped = medicalOrder(patient, "rules-atomic-stop", START, FREQUENCY);
        medOrderRepo.save(stopped);
        assertThat(listStatus(patient.getId())).isEqualTo(StatusCode.OK_VALUE);

        String unsupported = createUnsupportedFrequency("nursing_rules_atomic_unsupported");
        MedicalOrder invalid = medicalOrder(patient, "rules-atomic-invalid",
            START.plusMinutes(1), unsupported);
        invalid.setOrderName("独立规则项目");
        saveRules(patient.getDeptId(), rulesFor(invalid));
        stopped.setStopTime(START.plusHours(1));
        medOrderRepo.saveAll(List.of(stopped, invalid));

        assertThat(listStatus(patient.getId()))
            .isEqualTo(StatusCode.NURSING_ORDER_FREQUENCY_NOT_EXISTS_VALUE);
        assertThat(orderRepo.findByMedicalOrderId(stopped.getOrderId()).orElseThrow().getStopTime())
            .isNull();
        assertThat(orderRepo.findByMedicalOrderId(invalid.getOrderId())).isEmpty();
    }

    @Test
    void saveWaitsForThePatientLockAndRechecksConcurrentSoftDeletion() throws Exception {
        long pid = createPatient(305L).getId();
        long otherPid = createPatient(306L).getId();
        NursingOrder order = createOrder(pid, false);
        long recordId = createExecution(order, null, false).getId();
        String key = LockKeys.nursingOrder(pid);
        assertThat(key).isEqualTo("nursingorder:" + pid);

        CountDownLatch acquired = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger lockHolder = new AtomicInteger();
        ExecutorService workers = Executors.newFixedThreadPool(3);
        try {
            Future<?> holder = workers.submit(() -> lockExecutor.execute(List.of(key), () -> {
                lockHolder.set(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                acquired.countDown();
                awaitRelease(release);
                NursingExecutionRecord record = recordRepo.findById(recordId).orElseThrow();
                record.setIsDeleted(true);
                recordRepo.save(record);
                return null;
            }));

            assertThat(acquired.await(10, TimeUnit.SECONDS)).isTrue();
            Future<Integer> save = workers.submit(() -> asAdmin(
                () -> completionStatus(recordId, iso(START.plusMinutes(5)), "应被拒绝")));
            awaitWaitingRequest(lockHolder.get());

            Future<Integer> otherPatient =
                workers.submit(() -> asAdmin(() -> listStatus(otherPid)));
            assertThat(otherPatient.get(10, TimeUnit.SECONDS)).isEqualTo(StatusCode.OK_VALUE);
            assertThat(save).isNotDone();

            release.countDown();
            holder.get(10, TimeUnit.SECONDS);
            assertThat(save.get(10, TimeUnit.SECONDS)).isEqualTo(
                StatusCode.NURSING_EXE_RECORD_NOT_EXISTS_VALUE);
            assertThat(recordRepo.findById(recordId).orElseThrow().getCompletedTime()).isNull();
        } finally {
            release.countDown();
            workers.shutdownNow();
            assertThat(workers.awaitTermination(12, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void frequencyDeletionWaitsForSigningAndRejectsTheNewReference() throws Exception {
        long pid = createPatient(314L).getId();
        String frequencyCode = "nursing_frequency_concurrent_signing";
        MedicationFrequencySpec spec = MedicationFrequencySpec.newBuilder()
            .setCode(frequencyCode).setName("签发锁测试频次").setSupportNursingOrder(1)
            .setByInterval(MedicationFrequencySpec.ByInterval.getDefaultInstance())
            .addTime(MedicationFrequencySpec.Time.newBuilder().setHour(8)).build();
        Pair<StatusCode, Integer> created = frequencyCommand.addFrequency(spec, "admin");
        assertThat(created.getFirst()).isEqualTo(StatusCode.OK);
        NursingOrderIssueInputPB order = orderFromTemplate(createTemplate("频次签发锁测试组")).toBuilder()
            .setMedicationFreqCode(frequencyCode).build();

        CountDownLatch acquired = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger lockHolder = new AtomicInteger();
        ExecutorService workers = Executors.newFixedThreadPool(3);
        try {
            Future<?> holder = workers.submit(() -> lockExecutor.execute(
                List.of(LockKeys.nursingOrder(pid)), () -> {
                    lockHolder.set(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                    acquired.countDown();
                    awaitRelease(release);
                    return null;
                }));

            assertThat(acquired.await(10, TimeUnit.SECONDS)).isTrue();
            // 签发先取得频次锁，再等待患者锁。
            Future<Integer> sign = workers.submit(() -> asAdmin(() -> sign(pid, order)));
            int signingBackendPid = awaitWaitingRequest(lockHolder.get());
            Future<StatusCode> delete = workers.submit(() ->
                frequencyCommand.deleteFrequency(created.getSecond(), "admin"));
            awaitWaitingRequest(signingBackendPid);
            assertThat(delete).isNotDone();

            release.countDown();
            holder.get(10, TimeUnit.SECONDS);
            assertThat(sign.get(10, TimeUnit.SECONDS)).isEqualTo(StatusCode.OK_VALUE);
            assertThat(delete.get(10, TimeUnit.SECONDS))
                .isEqualTo(StatusCode.NURSING_ORDER_FREQUENCY_IN_USE);
            assertThat(orderRepo.findByPidAndIsDeletedFalse(pid))
                .extracting(NursingOrder::getMedicationFreqCode).containsExactly(frequencyCode);
            assertThat(frequencyRepo.findByIdAndIsDeletedFalse(created.getSecond())).isPresent();
        } finally {
            release.countDown();
            workers.shutdownNow();
            assertThat(workers.awaitTermination(12, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void rejectsAnInvalidCompletionTimeAndExecutionUnderADeletedOrder() {
        long pid = createPatient(307L).getId();
        LocalDateTime completed = START.plusMinutes(5);
        NursingOrder order = createOrder(pid, false);
        long recordId = createExecution(order, completed, false).getId();

        assertThat(completionStatus(recordId, "invalid-time", "不能覆盖"))
            .isEqualTo(StatusCode.INVALID_TIME_FORMAT_VALUE);
        NursingExecutionRecord stored = recordRepo.findById(recordId).orElseThrow();
        assertThat(stored.getCompletedTime()).isEqualTo(completed);
        assertThat(stored.getNote()).isEqualTo("原备注");

        order.setIsDeleted(true);
        orderRepo.save(order);
        assertThat(completionStatus(recordId, iso(completed.plusMinutes(1)), "不能覆盖"))
            .isEqualTo(StatusCode.NURSING_EXE_RECORD_NOT_EXISTS_VALUE);
        assertThat(recordRepo.findById(recordId).orElseThrow().getCompletedTime())
            .isEqualTo(completed);
    }

    @Test
    void completedReaderFiltersDeletedAndPlannedRowsAndSortsByCompletionThenId() {
        long pid = createPatient(308L).getId();
        NursingOrder order = createOrder(pid, false);
        NursingOrder deletedOrder = createOrder(pid, true);
        NursingExecutionRecord later = createExecution(order, START.plusMinutes(1), false);
        NursingExecutionRecord first = createExecution(order, START, false);
        NursingExecutionRecord tied = createExecution(order, START, false);
        createExecution(order, null, false);
        createExecution(order, START.minusNanos(1000), false);
        createExecution(order, START.plusHours(1), false);
        createExecution(order, START, true);
        createExecution(deletedOrder, START, false);

        assertThat(reader.readCompleted(pid, START, START.plusHours(1)))
            .extracting(NursingOrderReader.CompletedExecution::executionId)
            .containsExactly(first.getId(), tied.getId(), later.getId());
    }

    @Test
    void snapshotUsesMonitoringDayAndIncludesAnAlreadyRecordedFutureCompletion() {
        long pid = createPatient(323L).getId();
        LocalDate day = START.toLocalDate();
        LocalDate previousDay = day.minusDays(1);
        LocalDateTime configurationTime = START.minusDays(2);
        long shiftId = jdbc.queryForObject("""
            INSERT INTO balance_stats_shifts
                (dept_id, start_hour, mon_start_hour, effective_time, is_deleted, modified_at)
            VALUES (?, 10, 8, ?, FALSE, ?) RETURNING id
            """, Long.class, DEPT_ID, configurationTime, configurationTime);
        try {
            NursingOrder order = createOrder(pid, false);
            NursingExecutionRecord previous = createExecution(
                order, START.minusSeconds(1), false);
            NursingExecutionRecord future = createExecution(order, null, false);
            createExecution(order, START.plusHours(1), true);
            createExecution(order, null, false);
            createExecution(createOrder(pid, true), START.plusHours(1), false);

            try (MockedStatic<TimeUtils> clock = mockStatic(TimeUtils.class, CALLS_REAL_METHODS)) {
                clock.when(TimeUtils::getNowUtc).thenReturn(START.plusMinutes(15));
                List<PatientSnapshotPB> initial = readSnapshots(pid, previousDay, day);
                assertThat(initial.get(0).getNursingOrderCompletionsList())
                    .extracting(NursingOrderCompletionPB::getExecutionId)
                    .containsExactly(previous.getId());
                assertThat(initial.get(1).getNursingOrderCompletionsList()).isEmpty();
                String previousPayload = storedSnapshot(pid, previousDay).getPayload();

                // 09:00 属于当天的监测统计日，且在本次读取时点 08:30 之后。
                clock.when(TimeUtils::getNowUtc).thenReturn(START.plusMinutes(30));
                LocalDateTime completed = START.plusHours(1);
                assertThat(completionStatus(future.getId(), iso(completed), "按计划登记"))
                    .isEqualTo(StatusCode.OK_VALUE);
                assertThat(storedSnapshot(pid, previousDay).getPayload())
                    .isEqualTo(previousPayload);

                List<PatientSnapshotPB> refreshed = readSnapshots(pid, previousDay, day);
                assertThat(refreshed.get(0).getNursingOrderCompletionsList())
                    .containsExactlyElementsOf(initial.get(0).getNursingOrderCompletionsList());
                assertThat(refreshed.get(1).getNursingOrderCompletionsCount()).isEqualTo(1);
                NursingOrderCompletionPB completion =
                    refreshed.get(1).getNursingOrderCompletions(0);
                assertThat(completion.getExecutionId()).isEqualTo(future.getId());
                assertThat(completion.getNursingOrderId()).isEqualTo(order.getId());
                assertThat(completion.getNursingOrderName()).isEqualTo(order.getName());
                assertThat(TimeUtils.fromIso8601String(
                    completion.getPlanTimeIso8601(), "UTC")).isEqualTo(future.getPlanTime());
                assertThat(TimeUtils.fromIso8601String(
                    completion.getCompletedTimeIso8601(), "UTC")).isEqualTo(completed);
                assertThat(completion.getCompletedBy()).isNotBlank();
                assertThat(completion.getNote()).isEqualTo("按计划登记");
            }
        } finally {
            jdbc.update("DELETE FROM balance_stats_shifts WHERE id = ?", shiftId);
        }
    }

    @Test
    void completionUsesPersistedPrecisionAtMonitoringDayStart() {
        long pid = createPatient(330L).getId();
        LocalDate day = START.toLocalDate();
        LocalDate previousDay = day.minusDays(1);
        NursingExecutionRecord record = createExecution(createOrder(pid, false), null, false);
        readSnapshots(pid, previousDay, day);
        String previousPayload = storedSnapshot(pid, previousDay).getPayload();

        String justBeforeShift = TimeUtils.toIso8601StringWithNanos(START.minusNanos(400), "UTC");
        assertThat(completionStatus(record.getId(), justBeforeShift, "切点测试"))
            .isEqualTo(StatusCode.OK_VALUE);

        assertThat(storedSnapshot(pid, previousDay).getPayload()).isEqualTo(previousPayload);
        assertThat(recordRepo.findById(record.getId()).orElseThrow().getCompletedTime())
            .isEqualTo(START);
        PatientSnapshotPB currentDay = readSnapshots(pid, day).getFirst();
        assertThat(currentDay.getNursingOrderCompletionsList())
            .extracting(NursingOrderCompletionPB::getExecutionId).containsExactly(record.getId());
        assertThat(TimeUtils.fromIso8601String(
            currentDay.getNursingOrderCompletions(0).getCompletedTimeIso8601(), "UTC"))
            .isEqualTo(START);
    }

    @Test
    void olderSnapshotFillsNursingCompletionsAndKeepsOtherModules() {
        long pid = createPatient(324L).getId();
        LocalDate day = START.toLocalDate();
        LocalDateTime snapshotAt = START.plusDays(2);
        NursingRecordPB nursingRecord = NursingRecordPB.newBuilder()
            .setEffectiveTimeIso8601(TimeUtils.toIso8601StringWithSeconds(START, "UTC"))
            .setContent("原护理记录").build();
        ScoreGroupPB score = ScoreGroupPB.newBuilder().setCode("gcs").build();
        PatientSnapshotPB oldPayload;
        try (MockedStatic<TimeUtils> clock = mockStatic(TimeUtils.class, CALLS_REAL_METHODS)) {
            clock.when(TimeUtils::getNowUtc).thenReturn(snapshotAt);
            oldPayload = readSnapshots(pid, day).getFirst().toBuilder()
                .clearNursingOrderCompletions()
                .clearNursingOrderCompletionLmaIso8601()
                .clearNursingOrderCompletionSaIso8601()
                .addNursingRecords(nursingRecord).addScoreGroups(score)
                .addScoreRecordFacts(ScoreRecordFactPB.newBuilder().setCode("gcs")
                    .setEffectiveTimeUtcIso8601(TimeUtils.toIso8601StringWithSeconds(START, "UTC")))
                .build();
        }
        PatientSnapshot stored = storedSnapshot(pid, day);
        stored.setPayload(ProtoUtils.encodePatientSnapshot(oldPayload));
        snapshotRepo.save(stored);
        NursingExecutionRecord completion = createExecution(
            createOrder(pid, false), START.plusHours(2), false);

        PatientSnapshotPB refreshed;
        try (MockedStatic<TimeUtils> clock = mockStatic(TimeUtils.class, CALLS_REAL_METHODS)) {
            clock.when(TimeUtils::getNowUtc).thenReturn(snapshotAt.plusSeconds(1));
            refreshed = readSnapshots(pid, day).getFirst();
        }
        assertThat(refreshed.getNursingOrderCompletionsList())
            .extracting(NursingOrderCompletionPB::getExecutionId)
            .containsExactly(completion.getId());
        assertThat(refreshed.getNursingOrderCompletionSaIso8601()).isNotBlank();
        assertThat(refreshed.toBuilder().clearNursingOrderCompletions()
            .clearNursingOrderCompletionSaIso8601().build()).isEqualTo(oldPayload);
        assertThat(ProtoUtils.decodePatientSnapshot(storedSnapshot(pid, day).getPayload()))
            .isEqualTo(refreshed);
    }

    @Test
    void snapshotReflectsCrossDayChangeRevocationAndExecutionDeletion() {
        try (MockedStatic<TimeUtils> clock = mockStatic(TimeUtils.class, CALLS_REAL_METHODS)) {
            advanceSnapshotClock(clock);
            long pid = createPatient(325L).getId();
            LocalDate day = START.toLocalDate();
            LocalDate nextDay = day.plusDays(1);
            NursingExecutionRecord record = createExecution(createOrder(pid, false), null, false);
            readSnapshots(pid, day, nextDay);

            assertThat(completionStatus(record.getId(), iso(START.plusHours(2)), "执行"))
                .isEqualTo(StatusCode.OK_VALUE);
            List<PatientSnapshotPB> completed = readSnapshots(pid, day, nextDay);
            assertThat(completed.get(0).getNursingOrderCompletionsList())
                .extracting(NursingOrderCompletionPB::getExecutionId)
                .containsExactly(record.getId());
            assertThat(completed.get(1).getNursingOrderCompletionsList()).isEmpty();

            assertThat(completionStatus(record.getId(), iso(START.plusHours(26)), "跨日更正"))
                .isEqualTo(StatusCode.OK_VALUE);
            List<PatientSnapshotPB> moved = readSnapshots(pid, day, nextDay);
            assertThat(moved.get(0).getNursingOrderCompletionsList()).isEmpty();
            assertThat(moved.get(1).getNursingOrderCompletionsList())
                .extracting(NursingOrderCompletionPB::getNote).containsExactly("跨日更正");

            assertThat(completionStatus(record.getId(), "", "")).isEqualTo(StatusCode.OK_VALUE);
            assertThat(readSnapshots(pid, nextDay).getFirst().getNursingOrderCompletionsList())
                .isEmpty();

            assertThat(completionStatus(record.getId(), iso(START.plusHours(26)), "重新执行"))
                .isEqualTo(StatusCode.OK_VALUE);
            assertThat(readSnapshots(pid, nextDay).getFirst().getNursingOrderCompletionsCount())
                .isEqualTo(1);
            String request = ProtoUtils.protoToJson(
                DeleteNursingExeRecordReq.newBuilder().setId(record.getId()).build());
            assertThat(service.deleteNursingExeRecord(request).getRt().getCode())
                .isEqualTo(StatusCode.OK_VALUE);
            assertThat(readSnapshots(pid, nextDay).getFirst().getNursingOrderCompletionsList())
                .isEmpty();
        }
    }

    @Test
    void batchOrderDeletionInvalidatesCompletedDatesForEveryPatient() {
        long firstPid = createPatient(326L).getId();
        long secondPid = createPatient(327L).getId();
        LocalDate day = START.toLocalDate();
        LocalDate nextDay = day.plusDays(1);
        NursingOrder firstOrder = createOrder(firstPid, false);
        NursingOrder secondOrder = createOrder(secondPid, false);
        createExecution(firstOrder, START.plusHours(2), false);
        createExecution(firstOrder, START.plusHours(26), false);
        createExecution(secondOrder, START.plusHours(2), false);

        assertThat(readSnapshots(firstPid, day, nextDay))
            .extracting(PatientSnapshotPB::getNursingOrderCompletionsCount).containsExactly(1, 1);
        assertThat(readSnapshots(secondPid, day))
            .extracting(PatientSnapshotPB::getNursingOrderCompletionsCount).containsExactly(1);

        String request = ProtoUtils.protoToJson(DeleteNursingOrderReq.newBuilder()
            .addId(firstOrder.getId()).addId(secondOrder.getId()).build());
        assertThat(service.deleteNursingOrder(request).getRt().getCode())
            .isEqualTo(StatusCode.OK_VALUE);
        assertThat(readSnapshots(firstPid, day, nextDay))
            .extracting(PatientSnapshotPB::getNursingOrderCompletionsCount).containsExactly(0, 0);
        assertThat(readSnapshots(secondPid, day))
            .extracting(PatientSnapshotPB::getNursingOrderCompletionsCount).containsExactly(0);
    }

    @Test
    void listAndDetailHisSyncRefreshNamesInExistingCompletionSnapshots() {
        try (MockedStatic<TimeUtils> clock = mockStatic(TimeUtils.class, CALLS_REAL_METHODS)) {
            advanceSnapshotClock(clock);
            PatientRecord patient = createPatient(328L);
            long pid = patient.getId();
            LocalDate day = START.toLocalDate();
            MedicalOrder source = medOrderRepo.save(
                medicalOrder(patient, "his-snapshot-name", START, FREQUENCY));
            assertThat(listStatus(pid)).isEqualTo(StatusCode.OK_VALUE);
            NursingOrder order = orderRepo.findByPidAndIsDeletedFalse(pid).getFirst();
            createExecution(order, START.plusHours(2), false);
            assertThat(readSnapshots(pid, day).getFirst().getNursingOrderCompletionsList())
                .extracting(NursingOrderCompletionPB::getNursingOrderName)
                .containsExactly("机械深度排痰");

            source.setMedicationNote("列表更新");
            source = medOrderRepo.save(source);
            assertThat(listStatus(pid)).isEqualTo(StatusCode.OK_VALUE);
            assertThat(readSnapshots(pid, day).getFirst().getNursingOrderCompletionsList())
                .extracting(NursingOrderCompletionPB::getNursingOrderName)
                .containsExactly("机械深度排痰 - 列表更新");

            source.setMedicationNote("详情更新");
            medOrderRepo.save(source);
            assertThat(detail(pid).getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
            assertThat(readSnapshots(pid, day).getFirst().getNursingOrderCompletionsList())
                .extracting(NursingOrderCompletionPB::getNursingOrderName)
                .containsExactly("机械深度排痰 - 详情更新");
        }
    }

    @Test
    void snapshotInvalidationFailureRollsBackCompletionAndBothDays() {
        long pid = createPatient(329L).getId();
        LocalDate day = START.toLocalDate();
        LocalDate nextDay = day.plusDays(1);
        LocalDateTime completedAt = START.plusHours(2);
        NursingExecutionRecord record = createExecution(
            createOrder(pid, false), completedAt, false);
        readSnapshots(pid, day, nextDay);
        String originalDayPayload = storedSnapshot(pid, day).getPayload();
        String nextDayPayload = storedSnapshot(pid, nextDay).getPayload();

        jdbc.execute("""
            ALTER TABLE patient_snapshots ADD CONSTRAINT reject_nursing_order_snapshot_change
            CHECK (pid <> %d OR statistics_date <> DATE '%s' OR last_modified_at IS NULL)
            """.formatted(pid, nextDay));
        try {
            assertThatThrownBy(
                () -> completionStatus(record.getId(), iso(START.plusHours(26)), "写入失败"))
                .isInstanceOf(DataIntegrityViolationException.class);
            NursingExecutionRecord stored = recordRepo.findById(record.getId()).orElseThrow();
            assertThat(stored.getCompletedTime()).isEqualTo(completedAt);
            assertThat(stored.getNote()).isEqualTo("原备注");
            assertThat(storedSnapshot(pid, day).getPayload()).isEqualTo(originalDayPayload);
            assertThat(storedSnapshot(pid, nextDay).getPayload()).isEqualTo(nextDayPayload);
        } finally {
            jdbc.execute("""
                ALTER TABLE patient_snapshots DROP CONSTRAINT reject_nursing_order_snapshot_change
                """);
        }
    }

    @Test
    void hisDetailJsonHasExplicitZeroesAndOmitsTemplateAndSourceFlag() {
        PatientRecord patient = createPatient(322L);
        MedicalOrder source = medicalOrder(patient, "his-detail-json", START, FREQUENCY);
        source.setOrderDurationType(MedicationOrderEnums.DURATION_ONE_TIME);
        medOrderRepo.save(source);

        GetNursingOrderDetailsResp response = detail(patient.getId());
        assertThat(response.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        JsonObject group = JsonParser.parseString(ProtoUtils.protoToJson(response))
            .getAsJsonObject().getAsJsonArray("group").get(0).getAsJsonObject();
        assertThat(group.get("id").getAsInt()).isZero();
        assertThat(group.get("displayOrder").getAsInt()).isZero();
        assertThat(group.get("name").getAsString()).isEqualTo("His护嘱");
        assertThat(group.has("nursingOrderTemplate")).isFalse();

        JsonObject order = group.getAsJsonArray("nursingOrder").get(0).getAsJsonObject();
        assertThat(order.get("durationType").getAsInt()).isZero();
        assertThat(order.has("orderTemplateId")).isFalse();
        assertThat(order.has("fromHis")).isFalse();
        assertThat(order.getAsJsonArray("exeRecord").size()).isEqualTo(1);
    }

    @Test
    void patientDetailRetainsTheDeletedTemplateAndGroupForHistoricalExecutions() {
        long pid = createPatient(309L).getId();
        String groupName = "历史护嘱测试组";
        NursingOrderTemplate template = createTemplate(groupName);
        template.setDurationType(NursingOrderEnums.DURATION_ONE_TIME);
        templateRepo.save(template);
        GetNursingOrderTemplatesResp templates = templateService.getNursingOrderTemplates(
            ProtoUtils.protoToJson(GetNursingOrderTemplatesReq.newBuilder()
                .setDeptId(DEPT_ID).build()));
        NursingOrderTemplatePB templateView = templates.getGroupList().stream()
            .flatMap(group -> group.getNursingOrderTemplateList().stream())
            .filter(item -> item.getId() == template.getId()).findFirst().orElseThrow();
        JsonObject templateJson = JsonParser.parseString(ProtoUtils.protoToJson(templateView))
            .getAsJsonObject();
        assertThat(templateJson.get("durationType").getAsInt()).isZero();

        String legacyRequest = """
            {
              "pid": "%d",
              "order": [{
                "orderTemplateId": %d,
                "name": "旧格式签发",
                "durationType": 0,
                "medicationFreqCode": "test_qd",
                "orderTimeIso8601": "%s",
                "stopTimeIso8601": "%s",
                "note": "旧格式备注"
              }]
            }
            """.formatted(pid, template.getId(), iso(START), iso(START.plusHours(2)));
        assertThat(service.addNursingOrders(legacyRequest).getRt().getCode())
            .isEqualTo(StatusCode.OK_VALUE);
        GetNursingOrderDetailsResp initial = detail(pid);
        assertThat(initial.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        assertThat(initial.getGroupList()).hasSize(1);
        NursingOrderViewPB order = initial.getGroup(0).getNursingOrder(0);
        assertThat(order.getExeRecordList()).hasSize(1);
        assertThat(order.getName()).isEqualTo("旧格式签发");
        assertThat(order.getNote()).isEqualTo("旧格式备注");

        String deleteTemplate = ProtoUtils.protoToJson(DeleteNursingOrderTemplateReq.newBuilder()
            .setId(template.getId()).build());
        assertThat(templateService.deleteNursingOrderTemplate(deleteTemplate).getRt().getCode())
            .isEqualTo(StatusCode.OK_VALUE);
        String deleteGroup = ProtoUtils.protoToJson(DeleteNursingOrderTemplateGroupReq.newBuilder()
            .setId(template.getGroupId()).build());
        assertThat(templateService.deleteNursingOrderTemplateGroup(deleteGroup).getRt().getCode())
            .isEqualTo(StatusCode.OK_VALUE);

        GetNursingOrderDetailsResp historical = detail(pid);
        assertThat(historical.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        assertThat(historical.getGroupList()).extracting(NursingOrderGroupViewPB::getName)
            .containsExactly(groupName);
        assertThat(historical.getGroup(0).getNursingOrderList()).containsExactly(order);
        JsonObject group = JsonParser.parseString(ProtoUtils.protoToJson(historical))
            .getAsJsonObject().getAsJsonArray("group").get(0).getAsJsonObject();
        assertThat(group.get("id").getAsInt()).isEqualTo(template.getGroupId());
        assertThat(group.get("displayOrder").getAsInt()).isEqualTo(1);
        JsonObject historicalOrder = group.getAsJsonArray("nursingOrder").get(0).getAsJsonObject();
        assertThat(historicalOrder.get("orderTemplateId").getAsInt()).isEqualTo(template.getId());
        assertThat(historicalOrder.get("durationType").getAsInt()).isZero();
    }

    @Test
    void afternoonQueryFillsTheMissingTemporaryPlanAndPreservesMorningCompletion() {
        long pid = createPatient(315L).getId();
        NursingOrderIssueInputPB order =
            twoPlanOrder("临时护嘱按班补排", NursingOrderEnums.DURATION_ONE_TIME);
        assertThat(sign(pid, order)).isEqualTo(StatusCode.OK_VALUE);
        LocalDateTime morning = START.plusHours(2);
        LocalDateTime afternoon = START.plusHours(8);
        LocalDateTime completed = morning.plusMinutes(5);
        List<NursingExecutionRecordPB> aShift = plannedExecutions(pid, START, afternoon);
        assertThat(aShift).extracting(NursingOrderTransactionTests::plannedAt)
            .containsExactly(morning);
        assertThat(executionCount(aShift.getFirst().getNursingOrderId())).isEqualTo(1);
        long morningId = aShift.getFirst().getId();
        assertThat(completionStatus(morningId, iso(completed), "上午已完成"))
            .isEqualTo(StatusCode.OK_VALUE);

        LocalDateTime dayEnd = START.plusDays(1);
        assertThat(plannedExecutions(pid, afternoon, afternoon.plusHours(6)))
            .extracting(NursingOrderTransactionTests::plannedAt).containsExactly(afternoon);
        List<NursingExecutionRecordPB> wholeDay = plannedExecutions(pid, START, dayEnd);
        assertThat(wholeDay).extracting(NursingOrderTransactionTests::plannedAt)
            .containsExactly(morning, afternoon);
        assertThat(wholeDay.getFirst().getId()).isEqualTo(morningId);
        assertThat(TimeUtils.fromIso8601String(
            wholeDay.getFirst().getCompletedTimeIso8601(), "UTC")).isEqualTo(completed);
        assertThat(wholeDay.getFirst().getNote()).isEqualTo("上午已完成");
        assertThat(wholeDay.getLast().getCompletedTimeIso8601()).isEmpty();
        assertThat(plannedExecutions(pid, START, dayEnd)).containsExactlyElementsOf(wholeDay);
        assertThat(executionCount(aShift.getFirst().getNursingOrderId())).isEqualTo(2);
    }

    @Test
    void softDeletedPlanOccupiesItsTimeWithoutPreventingOtherPlans() {
        long pid = createPatient(316L).getId();
        NursingOrderIssueInputPB order =
            twoPlanOrder("软删时点占位", NursingOrderEnums.DURATION_ONE_TIME);
        assertThat(sign(pid, order)).isEqualTo(StatusCode.OK_VALUE);
        LocalDateTime afternoon = START.plusHours(8);
        NursingExecutionRecordPB morning = plannedExecutions(pid, START, afternoon).getFirst();
        String delete = ProtoUtils.protoToJson(
            DeleteNursingExeRecordReq.newBuilder().setId(morning.getId()).build());
        assertThat(service.deleteNursingExeRecord(delete).getRt().getCode())
            .isEqualTo(StatusCode.OK_VALUE);

        List<NursingExecutionRecordPB> wholeDay = plannedExecutions(pid, START, START.plusDays(1));
        assertThat(wholeDay).extracting(NursingOrderTransactionTests::plannedAt)
            .containsExactly(afternoon);
        assertThat(recordRepo.findById(morning.getId()).orElseThrow().getIsDeleted()).isTrue();
        assertThat(executionCount(morning.getNursingOrderId())).isEqualTo(2);
    }

    @Test
    void dailyOrderFillsEveryDayBetweenInclusiveStartAndExclusiveStop() {
        long pid = createPatient(317L).getId();
        LocalDateTime orderStart = START.plusHours(8);
        NursingOrderIssueInputPB order =
            twoPlanOrder("长期护嘱多日补排", NursingOrderEnums.DURATION_LONG_TERM)
                .toBuilder().setOrderTimeIso8601(iso(orderStart))
                .setStopTimeIso8601(iso(orderStart.plusDays(1))).build();
        assertThat(sign(pid, order)).isEqualTo(StatusCode.OK_VALUE);

        assertThat(plannedExecutions(pid, START, START.plusDays(2)))
            .extracting(NursingOrderTransactionTests::plannedAt)
            .containsExactly(orderStart, START.plusDays(1).plusHours(2));
    }

    @Test
    void fixedIntervalOrderIgnoresQueryOrderAndPreservesEarlierPlans() {
        long pid = createPatient(320L).getId();
        LocalDateTime monday = START.plusDays(6);
        LocalDateTime mondayPlan = monday.plusHours(2);
        LocalDateTime friday = monday.plusDays(4);
        String code = createIntervalFrequency("nursing-fixed-interval");
        NursingOrderIssueInputPB order = orderFromTemplate(createTemplate("长期护嘱固定周期"))
            .toBuilder().setDurationType(NursingOrderEnums.DURATION_LONG_TERM)
            .setOrderTimeIso8601(iso(monday.plusHours(1))).setMedicationFreqCode(code).build();
        assertThat(sign(pid, order)).isEqualTo(StatusCode.OK_VALUE);

        NursingOrder stored = orderRepo.findByPidAndIsDeletedFalse(pid).getFirst();
        LocalDateTime tuesdayPlan = mondayPlan.plusDays(1);
        LocalDateTime thursdayPlan = mondayPlan.plusDays(3);
        NursingExecutionRecord pending = saveExecutionAt(stored, tuesdayPlan, null, false);
        NursingExecutionRecord completed =
            saveExecutionAt(stored, thursdayPlan, thursdayPlan.plusMinutes(5), false);

        assertThat(plannedExecutions(pid, friday, friday.plusDays(1)))
            .extracting(NursingOrderTransactionTests::plannedAt)
            .containsExactly(mondayPlan.plusDays(4));
        List<NursingExecutionRecordPB> week = plannedExecutions(pid, monday, friday.plusDays(1));
        assertThat(week).extracting(NursingOrderTransactionTests::plannedAt).containsExactly(
            mondayPlan, tuesdayPlan, mondayPlan.plusDays(2), thursdayPlan, mondayPlan.plusDays(4));
        assertThat(plannedExecutions(pid, monday, friday.plusDays(1)))
            .containsExactlyElementsOf(week);
        assertThat(executionCount(stored.getId())).isEqualTo(5);
        assertThat(recordRepo.findById(pending.getId())).contains(pending);
        assertThat(recordRepo.findById(completed.getId())).contains(completed);
    }

    @Test
    void fixedIntervalStartsOnTheNextEligibleShiftDayAndHonorsDeletedAndStopTimes() {
        long pid = createPatient(321L).getId();
        LocalDateTime monday = START.plusDays(6);
        LocalDateTime tuesdayPlan = monday.plusDays(1).plusHours(2);
        String code = createIntervalFrequency("nursing-fixed-interval-after-last");
        NursingOrderIssueInputPB order = orderFromTemplate(createTemplate("错过首班时点的固定周期"))
            .toBuilder().setDurationType(NursingOrderEnums.DURATION_LONG_TERM)
            .setOrderTimeIso8601(iso(monday.plusHours(3)))
            .setStopTimeIso8601(iso(tuesdayPlan.plusDays(4))).setMedicationFreqCode(code)
            .build();
        assertThat(sign(pid, order)).isEqualTo(StatusCode.OK_VALUE);

        NursingOrder stored = orderRepo.findByPidAndIsDeletedFalse(pid).getFirst();
        NursingExecutionRecord deleted = saveExecutionAt(stored, tuesdayPlan, null, true);
        assertThat(plannedExecutions(pid, monday, monday.plusDays(7)))
            .extracting(NursingOrderTransactionTests::plannedAt)
            .containsExactly(tuesdayPlan.plusDays(2));
        assertThat(executionCount(stored.getId())).isEqualTo(2);
        assertThat(recordRepo.findById(deleted.getId())).contains(deleted);
    }

    @Test
    void queryUsesItsExactExclusiveEndWhenFillingPlans() {
        long pid = createPatient(318L).getId();
        NursingOrderIssueInputPB order =
            twoPlanOrder("请求截止时点", NursingOrderEnums.DURATION_ONE_TIME);
        assertThat(sign(pid, order)).isEqualTo(StatusCode.OK_VALUE);
        LocalDateTime afternoon = START.plusHours(8);
        assertThat(plannedExecutions(pid, START, afternoon))
            .extracting(NursingOrderTransactionTests::plannedAt)
            .containsExactly(START.plusHours(2));
        LocalDateTime endExclusive = afternoon.plusSeconds(30);
        List<NursingExecutionRecordPB> records = plannedExecutions(pid, afternoon, endExclusive);
        assertThat(records)
            .extracting(NursingOrderTransactionTests::plannedAt).containsExactly(afternoon);

        GetNursingOrderReq request = GetNursingOrderReq.newBuilder()
            .setId(records.getFirst().getNursingOrderId())
            .setQueryStartIso8601(iso(afternoon))
            .setQueryEndIso8601(TimeUtils.toIso8601StringWithSeconds(endExclusive, "UTC"))
            .build();
        GetNursingOrderResp response = service.getNursingOrder(ProtoUtils.protoToJson(request));
        assertThat(response.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        assertThat(response.getOrder().getExeRecordList()).containsExactlyElementsOf(records);
    }

    private NursingOrderIssueInputPB twoPlanOrder(String groupName, int durationType) {
        return orderFromTemplate(createTemplate(groupName)).toBuilder()
            .setMedicationFreqCode("test_bid").setDurationType(durationType).build();
    }

    private String createIntervalFrequency(String code) {
        MedicationFrequencySpec spec = MedicationFrequencySpec.newBuilder()
            .setCode(code).setName("隔日十点").setSupportNursingOrder(1)
            .setByInterval(MedicationFrequencySpec.ByInterval.newBuilder().setIntervalDays(1))
            .addTime(MedicationFrequencySpec.Time.newBuilder().setHour(10)).build();
        assertThat(frequencyCommand.addFrequency(spec, "admin").getFirst())
            .isEqualTo(StatusCode.OK);
        return code;
    }

    private List<NursingExecutionRecordPB> plannedExecutions(
        long pid, LocalDateTime start, LocalDateTime endExclusive
    ) {
        GetNursingOrderDetailsResp response = detail(pid, start, endExclusive);
        assertThat(response.getRt().getCode()).isEqualTo(StatusCode.OK_VALUE);
        return response.getGroupList().stream()
            .flatMap(group -> group.getNursingOrderList().stream())
            .flatMap(order -> order.getExeRecordList().stream()).toList();
    }

    private static LocalDateTime plannedAt(NursingExecutionRecordPB record) {
        return TimeUtils.fromIso8601String(record.getPlanTimeIso8601(), "UTC");
    }

    private int executionCount(long orderId) {
        return jdbc.queryForObject(
            "SELECT COUNT(*) FROM nursing_execution_records WHERE nursing_order_id = ?",
            Integer.class, orderId);
    }

    private NursingOrderTemplate createTemplate(String groupName) {
        NursingOrderTemplateGroup group = groupRepo.save(NursingOrderTemplateGroup.builder()
            .deptId(DEPT_ID).name(groupName).displayOrder(1).isDeleted(false).build());
        return templateRepo.save(NursingOrderTemplate.builder()
            .deptId(DEPT_ID).groupId(group.getId()).name("测试模板").durationType(1)
            .medicationFreqCode(FREQUENCY).displayOrder(1).isDeleted(false).build());
    }

    private static NursingOrderIssueInputPB orderFromTemplate(NursingOrderTemplate template) {
        return NursingOrderIssueInputPB.newBuilder()
            .setOrderTemplateId(template.getId()).setName(template.getName())
            .setDurationType(template.getDurationType())
            .setMedicationFreqCode(template.getMedicationFreqCode())
            .setOrderTimeIso8601(iso(START)).build();
    }

    private PatientRecord createPatient(long testId) {
        return createPatient(testId, DEPT_ID);
    }

    private PatientRecord createPatientInNewDepartment(long testId, String deptId) {
        rbacDepartmentRepo.save(new RbacDepartment(deptId, deptId));
        return createPatient(testId, deptId);
    }

    private PatientRecord createPatient(long testId, String deptId) {
        PatientRecord patient = PatientTestUtils.newPatientRecord(
            testId, PatientEnums.ADMISSION_STATUS_ADMITTED, deptId);
        patient.setAdmissionTime(START.minusDays(1));
        return patientRepo.save(patient);
    }

    private static NursingOrderConfigPB rulesFor(MedicalOrder order) {
        return NursingOrderConfigPB.newBuilder().addAllowedOrderType(
            MedicalOrderTypeNamePB.newBuilder().setType(order.getOrderType())
                .addName(order.getOrderName())).build();
    }

    private void saveRules(String deptId, NursingOrderConfigPB rules) {
        lockExecutor.execute(List.of(LockKeys.deptSystemSettings(
            deptId, SettingsStore.GET_NURSING_ORDER_SETTINGS)), () -> {
                settingsStore.saveNursingOrderSettingsPB(deptId, rules, "admin");
                return null;
            });
    }

    private String createUnsupportedFrequency(String code) {
        MedicationFrequencySpec spec = MedicationFrequencySpec.newBuilder()
            .setCode(code).setName("不支持护嘱").build();
        frequencyRepo.save(MedicationFrequency.builder()
            .code(code).name(spec.getName())
            .freqSpec(Base64.getEncoder().encodeToString(spec.toByteArray()))
            .supportNursingOrder(false).isDeleted(false).build());
        return code;
    }

    private NursingOrder createOrder(long pid, boolean deleted) {
        return orderRepo.save(NursingOrder.builder().pid(pid).deptId(DEPT_ID)
            .name("测试护嘱").durationType(1).medicationFreqCode(FREQUENCY)
            .orderTime(START).isDeleted(deleted).build());
    }

    private NursingExecutionRecord createExecution(
        NursingOrder order, LocalDateTime completed, boolean deleted
    ) {
        // 排程表按护嘱及计划时点唯一，完成时点可以相同。
        return saveExecutionAt(order, START.plusMinutes(nextPlanMinute++), completed, deleted);
    }

    private NursingExecutionRecord saveExecutionAt(
        NursingOrder order, LocalDateTime planTime, LocalDateTime completed, boolean deleted
    ) {
        return recordRepo.save(NursingExecutionRecord.builder().pid(order.getPid())
            .nursingOrderId(order.getId()).planTime(planTime)
            .completedTime(completed).note("原备注").isDeleted(deleted).build());
    }

    private MedicalOrder medicalOrder(
        PatientRecord patient, String orderId, LocalDateTime orderTime, String code
    ) {
        return MedicalOrder.builder().orderId(orderId).groupId("group-" + orderId)
            .hisPatientId(patient.getHisPatientId()).hisMrn(patient.getHisMrn())
            .patientName(patient.getIcuName()).orderingDoctor("医师").orderingDoctorId("doctor")
            .deptId(patient.getDeptId()).orderType("诊疗").status("已开立")
            .orderTime(orderTime)
            .orderCode(orderId).orderName("机械深度排痰")
            .orderDurationType(MedicationOrderEnums.DURATION_LONG_TERM)
            .freqCode(code).planTime(orderTime).createdAt(orderTime).build();
    }

    private int sign(long pid, NursingOrderIssueInputPB... orders) {
        return service.addNursingOrders(ProtoUtils.protoToJson(AddNursingOrdersReq.newBuilder()
            .setPid(pid).addAllOrder(List.of(orders)).build())).getRt().getCode();
    }

    private int listStatus(long pid) {
        return service.getNursingOrders(ProtoUtils.protoToJson(GetNursingOrdersReq.newBuilder()
            .setPid(pid).build())).getRt().getCode();
    }

    private GetNursingOrderDetailsResp detail(long pid) {
        return detail(pid, START, START.plusDays(1));
    }

    private GetNursingOrderDetailsResp detail(
        long pid, LocalDateTime start, LocalDateTime endExclusive
    ) {
        return service.getNursingOrderDetails(ProtoUtils.protoToJson(
            GetNursingOrderDetailsReq.newBuilder().setPid(pid)
                .setQueryStartIso8601(TimeUtils.toIso8601StringWithNanos(start, "UTC"))
                .setQueryEndIso8601(TimeUtils.toIso8601StringWithNanos(endExclusive, "UTC"))
                .build()));
    }

    private int completionStatus(long recordId, String time, String note) {
        return service.updateNursingExeRecord(ProtoUtils.protoToJson(
            UpdateNursingExeRecordReq.newBuilder().setId(recordId).setCompletedTimeIso8601(time)
                .setNote(note).build())).getRt().getCode();
    }

    private void advanceSnapshotClock(MockedStatic<TimeUtils> clock) {
        AtomicInteger elapsedSeconds = new AtomicInteger();
        LocalDateTime baseTime = START.plusDays(10);
        // 每次读取和写入跨过秒边界，避免 LMA 与 SA 相等时的保守刷新掩盖漏标。
        clock.when(TimeUtils::getNowUtc)
            .thenAnswer(ignored -> baseTime.plusSeconds(elapsedSeconds.getAndIncrement()));
    }

    private List<PatientSnapshotPB> readSnapshots(long pid, LocalDate... dates) {
        Pair<ReturnCode, List<PatientSnapshotPB>> response =
            snapshotService.get(pid, List.of(dates), false);
        assertThat(response.getFirst().getCode()).isEqualTo(StatusCode.OK_VALUE);
        return response.getSecond();
    }

    private PatientSnapshot storedSnapshot(long pid, LocalDate date) {
        return snapshotRepo.findByPidAndStatisticsDateIn(pid, List.of(date)).getFirst();
    }

    private int asAdmin(IntSupplier call) {
        login();
        try {
            return call.getAsInt();
        } finally {
            logout();
        }
    }

    private int awaitWaitingRequest(int backendPid) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            List<Integer> waiting = jdbc.queryForList("""
                SELECT pid FROM pg_stat_activity
                WHERE datname = current_database() AND wait_event_type = 'Lock'
                  AND query LIKE '%app_transaction_locks%'
                  AND ? = ANY(pg_blocking_pids(pid))
                """, Integer.class, backendPid);
            if (!waiting.isEmpty()) return waiting.getFirst();
            Thread.sleep(30);
        }
        throw new AssertionError("请求未等待预期的业务锁，锁持有方 PID=" + backendPid);
    }

    private static void awaitRelease(CountDownLatch release) {
        try {
            if (!release.await(30, TimeUnit.SECONDS)) {
                throw new IllegalStateException("等待释放患者护嘱锁超时");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("等待释放患者护嘱锁中断", e);
        }
    }

    private static String iso(LocalDateTime utc) {
        return TimeUtils.toIso8601String(utc, "UTC");
    }

    private static final String DEPT_ID = "99999";
    private static final String FREQUENCY = "test_qd";
    private static final LocalDateTime START = LocalDateTime.of(2024, 12, 24, 0, 0);

    private int nextPlanMinute;

    @Autowired private NursingOrderService service;
    @Autowired private NursingOrderTemplateMetaService templateService;
    @Autowired private NursingOrderReader reader;
    @Autowired private SnapshotService snapshotService;
    @Autowired private LockExecutor lockExecutor;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private NursingOrderRepository orderRepo;
    @Autowired private NursingExecutionRecordRepository recordRepo;
    @Autowired private NursingOrderTemplateGroupRepository groupRepo;
    @Autowired private NursingOrderTemplateRepository templateRepo;
    @Autowired private PatientSnapshotRepository snapshotRepo;
    @Autowired private MedicalOrderRepository medOrderRepo;
    @Autowired private MedicationFrequencyRepository frequencyRepo;
    @Autowired private MedicationFrequencyCommand frequencyCommand;
    @Autowired private PatientRecordRepository patientRepo;
    @Autowired private RbacDepartmentRepository rbacDepartmentRepo;
    @Autowired private SettingsStore settingsStore;
}
