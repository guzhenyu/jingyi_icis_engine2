package com.jingyicare.jingyi_icis_engine.service.doctors.factors;

import java.util.Set;

import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.DosageFormTypeEnum;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationDosageGroupPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationDosagePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMedication.MedicationRateCalculationPB;
import com.jingyicare.jingyi_icis_engine.service.orders.meta.medications.MedicationDoseCalculator;
import com.jingyicare.jingyi_icis_engine.utils.Consts;

/** 药速计算器以整组固体总量计算。只有能归到一个药品的药速才可自动用于评分。 */
record InfusionComposition(boolean attributable, double solidMg) {
    static InfusionComposition check(String code, Set<MedicationDosageGroupPB> groups) {
        double verifiedMg = 0;
        for (MedicationDosageGroupPB group : groups) {
            boolean found = false;
            for (MedicationDosagePB drug : group.getMdList()) {
                if (!Double.isFinite(drug.getDose()) || drug.getDose() < 0
                    || !Double.isFinite(drug.getSolidMg()) || drug.getSolidMg() < 0)
                    return UNKNOWN;
                double calculated;
                try {
                    calculated = MedicationDoseCalculator.calculateSolidMg(
                        drug.getSpec(), drug.getDose(), drug.getDoseUnit());
                } catch (NumberFormatException e) {
                    // 历史药品规格中的包装数超出可解析范围，不能据此排除其他固体成分。
                    return UNKNOWN;
                }
                if (!Double.isFinite(calculated)) return UNKNOWN;
                if (!code.equals(drug.getCode())) {
                    if (calculated > 0 || !liquidOnly(drug)) return UNKNOWN;
                    continue;
                }
                if (found || !consistent(calculated, drug.getSolidMg())) return UNKNOWN;
                found = true;
                double amount = calculated > 0 ? calculated : drug.getSolidMg();
                if (!consistent(verifiedMg, amount)) return UNKNOWN;
                if (amount > 0) verifiedMg = amount;
            }
            if (!found) return UNKNOWN;
        }
        return new InfusionComposition(!groups.isEmpty(), verifiedMg);
    }

    /** 旧单药执行可能只有编码。动作中的固体量可用时，仍须与组内已有剂量一致。 */
    boolean matches(MedicationRateCalculationPB rate) {
        if (!attributable || rate.getSolidChangable()) return false;
        if (solidMg == 0) return true;
        double amount = MedicationDoseCalculator.calculateSolidMg(
            "", rate.getSolidAmount(), rate.getSolidUnit());
        return amount > 0 && consistent(solidMg, amount);
    }

    private static boolean consistent(double left, double right) {
        return left == 0 || right == 0 || Math.abs(left - right) <= Consts.EPS;
    }

    private static boolean liquidOnly(MedicationDosagePB drug) {
        if (drug.getShouldCalculateRate() || drug.getSolidMg() > 0
            || drug.getFormType() == DosageFormTypeEnum.DFT_SOLID
            || !Double.isFinite(drug.getIntakeVolMl()) || drug.getIntakeVolMl() < 0) return false;
        return drug.getFormType() == DosageFormTypeEnum.DFT_LIQUID || drug.getIntakeVolMl() > 0
            || drug.getDose() > 0
                && VOLUME_UNITS.contains(FactorUnits.normalize(drug.getDoseUnit()));
    }

    private static final Set<String> VOLUME_UNITS = Set.of("ml", "l", "毫升", "升");
    private static final InfusionComposition UNKNOWN = new InfusionComposition(false, 0);
}
