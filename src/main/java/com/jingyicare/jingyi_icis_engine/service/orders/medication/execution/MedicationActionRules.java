package com.jingyicare.jingyi_icis_engine.service.orders.medication.execution;

import static com.jingyicare.jingyi_icis_engine.service.orders.medication.MedicationOrderEnums.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import lombok.extern.slf4j.Slf4j;

import com.jingyicare.jingyi_icis_engine.entity.medications.MedicationExecutionAction;

@Slf4j
public final class MedicationActionRules {
    private MedicationActionRules() {}

    public static List<Integer> getNextActionTypes(
        Boolean isContinuous, List<MedicationExecutionAction> actions
    ) {
        Integer lastActionType = null;
        if (actions != null) {
            for (int i = actions.size() - 1; i >= 0; --i) {
                final Integer actionType = actions.get(i).getActionType();
                if (!Objects.equals(actionType, ACTION_TYPE_FAST_PUSH)) {
                    lastActionType = actionType;
                    break;
                }
            }
        }

        List<Integer> nextActionTypes = new ArrayList<>();
        if (isContinuous) {
            if (lastActionType == null) {
                nextActionTypes.add(ACTION_TYPE_START);
            } else if (lastActionType == ACTION_TYPE_START) {
                nextActionTypes.add(ACTION_TYPE_PAUSE);
                nextActionTypes.add(ACTION_TYPE_ADJUST_SPEED);
                nextActionTypes.add(ACTION_TYPE_FAST_PUSH);
                nextActionTypes.add(ACTION_TYPE_COMPLETE);
            } else if (lastActionType == ACTION_TYPE_PAUSE) {
                nextActionTypes.add(ACTION_TYPE_RESUME);
                nextActionTypes.add(ACTION_TYPE_FAST_PUSH);
                nextActionTypes.add(ACTION_TYPE_COMPLETE);
            } else if (lastActionType == ACTION_TYPE_RESUME) {
                nextActionTypes.add(ACTION_TYPE_PAUSE);
                nextActionTypes.add(ACTION_TYPE_ADJUST_SPEED);
                nextActionTypes.add(ACTION_TYPE_FAST_PUSH);
                nextActionTypes.add(ACTION_TYPE_COMPLETE);
            } else if (lastActionType == ACTION_TYPE_ADJUST_SPEED) {
                nextActionTypes.add(ACTION_TYPE_PAUSE);
                nextActionTypes.add(ACTION_TYPE_ADJUST_SPEED);
                nextActionTypes.add(ACTION_TYPE_FAST_PUSH);
                nextActionTypes.add(ACTION_TYPE_COMPLETE);
            } else if (lastActionType != ACTION_TYPE_COMPLETE) {
                log.error("Unexpected action type: ", lastActionType);
            }
        } else if (!Objects.equals(lastActionType, ACTION_TYPE_COMPLETE)) {
            nextActionTypes.add(ACTION_TYPE_FAST_PUSH);
            nextActionTypes.add(ACTION_TYPE_COMPLETE);
        }

        return nextActionTypes;
    }
}
