package com.jingyicare.jingyi_icis_engine.service.medications;

import java.time.LocalDateTime;
import java.util.*;
import java.util.regex.*;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import lombok.*;
import lombok.extern.slf4j.Slf4j;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.*;

import com.jingyicare.jingyi_icis_engine.entity.medications.*;
import com.jingyicare.jingyi_icis_engine.repository.medications.*;
import com.jingyicare.jingyi_icis_engine.service.locks.LockExecutor;
import com.jingyicare.jingyi_icis_engine.service.locks.LockKeys;
import com.jingyicare.jingyi_icis_engine.service.orders.meta.administration.AdministrationCommand;
import com.jingyicare.jingyi_icis_engine.utils.*;

@Service
@Slf4j
public class MedicationDictionary {
    public static Double calculateLiquidVolume(String spec, Double dose, String doseUnit) {
        if (spec == null || dose == null || doseUnit == null) return 0.0;

        if (doseUnit.equals("ml")) return dose;

        // spec: 0.5g/支
        Pattern pattern1 = Pattern.compile("(\\d+(\\.\\d+)?)ml(:|/)(支|瓶|支/盒)");
        Matcher matcher = pattern1.matcher(spec);
        if (matcher.matches()) {
            if (!doseUnit.equals(matcher.group(4))) return 0.0;
            return dose * Double.parseDouble(matcher.group(1));
        }

        // spec: 1ml:2g
        Pattern pattern2 = Pattern.compile("(\\d+(\\.\\d+)?)ml(:|/)(\\d+(\\.\\d+)?)?(g|mg)");
        matcher = pattern2.matcher(spec);
        if (matcher.matches()) {
            if (!doseUnit.equals("g") && !doseUnit.equals("mg")) return 0.0;
            return dose * getWeightMultiplier(matcher.group(1), matcher.group(4), matcher.group(6), doseUnit);
        }

        // spec: 10ml:1g(10%)/支
        Pattern pattern3_1 = Pattern.compile("(\\d+(\\.\\d+)?)ml(:|/)(\\d+(\\.\\d+)?)?(g|mg)(\\(\\d+(\\.\\d+)?\\%\\))?(\\*|/|:)(\\d+)?(支|瓶|支/盒|袋)");
        matcher = pattern3_1.matcher(spec);
        if (!matcher.matches()) {
            // spec: 10ml:50mg * 1支
            Pattern pattern3_2 = Pattern.compile("(\\d+(\\.\\d+)?)ml(:|/)(\\d+(\\.\\d+)?)?(g|mg)(\\(\\d+(\\.\\d+)?\\%\\))?\\s*(\\*)\\s*(\\d+)?\\s*(支|瓶|支/盒|袋)");
            matcher = pattern3_2.matcher(spec);
        }
        if (matcher.matches()) {
            if (doseUnit.equals(matcher.group(11))) {
                return dose * Double.parseDouble(matcher.group(1)) /* xx ml */;
            } else if (doseUnit.equals("g") || doseUnit.equals("mg")) {
                return dose * getWeightMultiplier(matcher.group(1), matcher.group(4), matcher.group(6), doseUnit);
            }
        }

        // spec: 0.2g:20ml(10%)/支
        Pattern pattern4 = Pattern.compile("(\\d+(\\.\\d+)?)?(g|mg)(:|/)(\\d+(\\.\\d+)?)ml(\\(\\d+(\\.\\d+)?\\%\\))?(\\*|/|:)(\\d+)?(支|瓶|支/盒)");;
        matcher = pattern4.matcher(spec);
        if (matcher.matches()) {
            if (doseUnit.equals(matcher.group(11))) {
                return dose * Double.parseDouble(matcher.group(5)) /* xx ml */;
            } else if (doseUnit.equals("g") || doseUnit.equals("mg")) {
                return dose * getWeightMultiplier(matcher.group(5), matcher.group(1), matcher.group(3), doseUnit);
            } else {
                return 0.0;
            }
        }

        return 0.0;
    }

    public static Double getWeightMultiplier(
        String specMl, String specWeight, String specWeightUnit, String doseUnit
    ) {
        final Double ml = Double.parseDouble(specMl);
        final Double divisor = (specWeight == null || specWeight.isEmpty()) ? 1.0
            : Double.parseDouble(specWeight);
        final Double multiplier = specWeightUnit.equals(doseUnit) ? 1.0 : (doseUnit.equals("g") ? 1000 : 0.001);
        return ml * multiplier / divisor;
    }

    public static Double calculateSolidMg(String spec, Double dose, String doseUnit) {
        if (spec == null || dose == null || doseUnit == null) return 0.0;

        // case 1: 如果单位本身就是重量单位，直接返回
        Double solidMg = toMg(dose, doseUnit);
        if (solidMg > 0) return solidMg;

        // 去掉所有空格，提高容错性
        spec = spec.trim().replaceAll("\\s+", "");
        // 转化成小写，提高匹配成功率
        spec = spec.toLowerCase();

        // case 2: 直接剂量，例如 "10mg/片"、"0.25g/粒"、"500μg/胶囊"
        Pattern p1 = Pattern.compile("(\\d+(\\.\\d+)?)(mg|g|μg|ug)(/)(片|粒|胶囊|袋)");
        Matcher m = p1.matcher(spec);
        if (m.matches()) {
            if (!doseUnit.equals(m.group(5))) return 0.0;
            double weight = Double.parseDouble(m.group(1));
            String unit = m.group(3);
            return dose * toMg(weight, unit);
        }

        // case 3: 总量*包装数，例如 "2g*10片"、"500mg*12粒"、"100μg*30片"
        Pattern p2 = Pattern.compile("(\\d+(\\.\\d+)?)(mg|g|μg|ug)(\\*|x)(\\d+)(片|粒|胶囊|袋)");
        m = p2.matcher(spec);
        if (m.matches()) {
            if (!doseUnit.equals(m.group(6))) return 0.0;
            double totalWeight = Double.parseDouble(m.group(1));
            String weightUnit = m.group(3);
            int packCount = Integer.parseInt(m.group(5));
            double perUnit = toMg(totalWeight, weightUnit) / packCount;
            return dose * perUnit;
        }

        return 0.0;
    }

    // 工具方法：统一换算成 mg
    private static double toMg(double val, String unitRaw) {
        String unit = (unitRaw == null) ? "" : unitRaw.trim().toLowerCase();
        if (unit.equalsIgnoreCase("g")) return val * 1000;
        if (unit.equalsIgnoreCase("μg") || unit.equalsIgnoreCase("ug")) return val * 0.001; // 支持 μg / ug
        if (unit.equalsIgnoreCase("mg")) return val;
        return 0.0;
    }

    private static final Pattern MED_RATE_PATTERN1 = Pattern.compile("^(ug|mg|g)/kg/(h|min)$");
    private static final Pattern MED_RATE_PATTERN2 = Pattern.compile("^(ug|mg|g)/(h|min)$");
    private static final Pattern MED_RATE_PATTERN3 = Pattern.compile("^ml/(h|min)$");
    private static final Pattern MED_RATE_PATTERN4 = Pattern.compile("^u/h$"); // 药速和速度一样

    public static DosageGroupExtPB calcMedRate(DosageGroupExtPB extInput, boolean useAdminRateAsInput) {
        if (extInput == null) return null;
        double totalMl = extInput.getTotalMl();
        double solidMg = toMg(extInput.getSolidAmount(), extInput.getSolidUnit());
        double weightKg = extInput.getWeightKg();
        String doseRateUnit = normDoseRateUnit(extInput.getDoseRateUnit());

        // 浓度 mg/ml（跨维度换算的关键）
        final double concMgPerMl = (totalMl > 0 && solidMg > 0) ? (solidMg / totalMl) : 0.0;

        // 进行匹配
        Matcher m1 = MED_RATE_PATTERN1.matcher(doseRateUnit);
        Matcher m2 = MED_RATE_PATTERN2.matcher(doseRateUnit);
        Matcher m3 = MED_RATE_PATTERN3.matcher(doseRateUnit);
        Matcher m4 = MED_RATE_PATTERN4.matcher(doseRateUnit);

        double toDoserMultiplier = 0;
        if (m1.matches()) {  // 情况1：从mg/kg/h转化到对应的药速单位
            if (weightKg <= Consts.EPS || concMgPerMl <= Consts.EPS) {
                log.error("calcMedRate: missing weight or concentration info: weightKg={}, concMgPerMl={}",
                    weightKg, concMgPerMl);
                return null;  // 缺体重或浓度信息，无法换算
            }

            /*
             * admin_rate(ml/h) =[* (浓度mg/ml) / (体重kg)]=> dose_rate1(mg/kg/h) =[ / toMg]=> dose_rate2(e.g., ug/kg/h) =[ / (min? 60 : 1)] => dose_rate(e.g., ug/kg/min)
             * 反过来：
             * dose_rate(e.g., ug/kg/min) =[ * (min? 60 : 1)] => dose_rate2(e.g., ug/kg/h) =[ * toMg]=> dose_rate1(mg/kg/h) =[ * (体重kg) / (浓度mg/ml)]=> admin_rate(ml/h)
             **/
            toDoserMultiplier = concMgPerMl / weightKg; // 浓度 / 体重
            toDoserMultiplier /= toMg(1.0, m1.group(1)); // 目标单位的质量部分
            toDoserMultiplier /= (m1.group(2).equals("min") ? 60.0 : 1.0); // 目标单位的时间部分
        } else if (m2.matches()) {  // 情况2：从mg/h转化到对应的药速单位
            if (concMgPerMl <= Consts.EPS) {
                log.error("calcMedRate: missing concentration info: concMgPerMl={}", concMgPerMl);
                return null;  // 缺浓度信息，无法换算
            }
            /*
             * admin_rate(ml/h) =[* (浓度mg/ml)]=> dose_rate1(mg/h) =[ / toMg]=> dose_rate2(e.g., ug/h) =[ / (min? 60 : 1)] => dose_rate(e.g., ug/min)
             * 反过来：
             * dose_rate(e.g., ug/min) =[ * (min? 60 : 1)] => dose_rate2(e.g., ug/h) =[ * toMg]=> dose_rate1(mg/h) =[/ (浓度mg/ml)]=> admin_rate(ml/h)
             **/
            toDoserMultiplier = concMgPerMl; // 浓度
            toDoserMultiplier /= toMg(1.0, m2.group(1)); // 目标单位的质量部分
            toDoserMultiplier /= (m2.group(2).equals("min") ? 60.0 : 1.0); // 目标单位的时间部分
        } else if (m3.matches()) {  // 情况3：从ml/h转化到对应的药速单位
            /*
             * admin_rate(ml/h) =[ / (min? 60 : 1)] => dose_rate(e.g., ml/min)
             * 反过来：
             * dose_rate(e.g., ml/min) =[ * (min? 60 : 1)] => admin_rate(ml/h)
             **/
            toDoserMultiplier = 1.0 / (m3.group(1).equals("min") ? 60.0 : 1.0); // 目标单位的时间部分
        } else if (m4.matches()) {  // 情况4：u/h，单位和药速一样
            toDoserMultiplier = 1.0; 
        }
        if (toDoserMultiplier <= Consts.EPS) {
            log.error("calcMedRate: cannot parse doseRateUnit: {}", doseRateUnit);
            return null;
        }

        if (useAdminRateAsInput) {
            return extInput.toBuilder()
                .setDoseRateAmount(ValueMetaUtils.normalize(
                    extInput.getAdministrationRate() * toDoserMultiplier,
                    3
                ))
                .build();
        } else {
            return extInput.toBuilder()
                .setAdministrationRate(ValueMetaUtils.normalize(
                    extInput.getDoseRateAmount() / toDoserMultiplier,
                    3
                ))
                .build();
        }
    }

    private static String normDoseRateUnit(String dsu) {
        if (dsu == null) return "";
        String x = dsu.trim().toLowerCase().replaceAll("\\s+", "");
        // 单位别名归一
        x = x.replace("μg", "ug").replace("mcg", "ug");
        x = x.replace("hour", "h").replace("hr", "h");
        x = x.replace("minutes", "min").replace("minute", "min");
        return x;
    }

    public MedicationDictionary(
        @Autowired MedicationRepository medRepo,
        @Autowired MedicationHistoryRepository medHisRepo,
        @Autowired LockExecutor lockExecutor,
        @Autowired AdministrationCommand administrationCommand
    ) {
        this.medRepo = medRepo;
        this.medHisRepo = medHisRepo;
        this.lockExecutor = lockExecutor;
        this.administrationCommand = administrationCommand;
    }

    // 更新药品字典
    @Transactional
    public boolean updateIfNecessary(String deptId, MedicalOrder order) {
        if (order == null) return false;

        // Not null fields.
        final String code = order.getOrderCode();
        final String name = order.getOrderName();
        final String spec = order.getSpec();
        final Double dose = order.getDose();
        final String doseUnit = order.getDoseUnit();
        final String medicationType = order.getMedicationType();
        final String orderId = order.getOrderId();
        if (code == null || name == null || spec == null ||
            dose == null || doseUnit == null || orderId == null
        ) {
            log.warn("Invalid order: {}", order);
            return Boolean.TRUE.equals(order.getShouldCalculateRate());
        }

        Medication med = updateMedicationRepository(code, name, spec, dose, doseUnit, medicationType, orderId, null);
        administrationCommand.ensureRouteExists(
            deptId, order.getAdministrationRouteCode(), order.getAdministrationRouteName());
        return Boolean.TRUE.equals(med.getShouldCalculateRate());
    }

    public void updateIfNecessary(
        String deptId, MedicationDosageGroupPB dosageGroup, String routeCode, String routeName
    ) {
        if (dosageGroup == null) return;

        lockExecutor.execute(List.of(LockKeys.medications(), LockKeys.administrationMetadata()),
            () -> {
                for (MedicationDosagePB dosage : dosageGroup.getMdList()) {
                    String code = dosage.getCode();
                    String name = dosage.getName();
                    String spec = dosage.getSpec();
                    Double dose = dosage.getDose();
                    String doseUnit = dosage.getDoseUnit();
                    if (code == null || name == null || spec == null
                        || dose == null || doseUnit == null) {
                        log.warn("Invalid dosage: {}", dosage);
                        continue;
                    }

                    updateMedicationRepository(code, name, spec, dose, doseUnit, dosage.getType(),
                        "from manual entry", dosage.getShouldCalculateRate());
                }
                administrationCommand.ensureRouteExists(deptId, routeCode, routeName);
                return null;
            });
    }

    @Transactional
    public List<Medication> findUnconfirmedMedications() {
        return medRepo.findByConfirmed(false);
    }

    @Transactional
    public List<MedicationPB> getMedicationList() {
        List<MedicationPB> medications = new ArrayList<>();
        for (Medication medication : medRepo.findAll()) {
            String spec = Objects.requireNonNullElse(medication.getSpec(), "");
            double dose = Objects.requireNonNullElse(medication.getDose(), 0.0);
            String doseUnit = Objects.requireNonNullElse(medication.getDoseUnit(), "");
            boolean calculateRate = medication.getShouldCalculateRate();
            MedicationDosagePB dosage = MedicationDosagePB.newBuilder()
                .setCode(medication.getCode())
                .setName(medication.getName())
                .setSpec(spec)
                .setDose(dose)
                .setDoseUnit(doseUnit)
                .setIntakeVolMl(calculateLiquidVolume(
                    medication.getSpec(), medication.getDose(), medication.getDoseUnit()))
                .setShouldCalculateRate(calculateRate)
                .setNameInitials(StrUtils.toPinyinInitials(medication.getName()).toLowerCase())
                .build();
            medications.add(MedicationPB.newBuilder()
                .setCode(medication.getCode())
                .setName(medication.getName())
                .setSpec(spec)
                .setDose(dose)
                .setDoseUnit(doseUnit)
                .setPackageCount(medication.getPackageCount())
                .setPackageUnit(medication.getPackageUnit())
                .setShouldCalculateRate(calculateRate)
                .setMedicationType(medication.getType())
                .setCompany(medication.getCompany())
                .setPrice(medication.getPrice())
                .setDosage(dosage)
                .build());
        }
        return medications;
    }

    public List<MedicationDosagePB> lookupMedication(String query) {
        return lookupMedicationPB(query).stream().map(MedicationPB::getDosage).toList();
    }

    public List<MedicationPB> lookupMedicationPB(String query) {
        String keyword = query == null ? "" : query.toLowerCase();
        return getMedicationList().stream()
            .filter(medication -> keyword.isEmpty()
                || medication.getCode().toLowerCase().contains(keyword)
                || medication.getName().toLowerCase().contains(keyword)
                || medication.getDosage().getNameInitials().contains(keyword))
            .sorted(Comparator.comparing(medication -> medication.getDosage().getNameInitials()))
            .toList();
    }

    @Transactional
    private Medication updateMedicationRepository(
        String code, String name, String spec, Double dose,
        String doseUnit, String medicationType, String medicalOrderId,
        Boolean shouldCalculateRate
    ) {
        Medication med = medRepo.findByCode(code).orElse(null);
        if (med != null) {
            if (Objects.equals(med.getName(), name) &&
                Objects.equals(med.getSpec(), spec) &&
                Objects.equals(med.getDoseUnit(), doseUnit)) return med;
        }

        final LocalDateTime createdAt = TimeUtils.getNowUtc();
        MedicationHistory medHis = new MedicationHistory();
        medHis.setCode(code);
        medHis.setName(name);
        medHis.setSpec(spec);
        medHis.setDose(dose);
        medHis.setDoseUnit(doseUnit);
        // medHis.setType(...medicationType);
        if (shouldCalculateRate != null) {
            medHis.setShouldCalculateRate(shouldCalculateRate);
        }
        medHis.setCreatedAt(createdAt);
        medHis.setSource("medical_orders");
        medHis.setMedicalOrderId(medicalOrderId);
        medHisRepo.save(medHis);

        if (med == null) {
            med = new Medication();
            med.setDose(dose);
        }
        med.setCode(code);
        med.setName(name);
        med.setSpec(spec);
        med.setDoseUnit(doseUnit);
        // med.setType(...medicationType);
        if (shouldCalculateRate != null) {
            med.setShouldCalculateRate(shouldCalculateRate);
        }
        med.setCreatedAt(createdAt);
        med.setConfirmed(false);
        med.setConfirmedBy("");
        medRepo.save(med);
        return med;
    }

    private final MedicationRepository medRepo;
    private final MedicationHistoryRepository medHisRepo;
    private final LockExecutor lockExecutor;
    private final AdministrationCommand administrationCommand;
}
