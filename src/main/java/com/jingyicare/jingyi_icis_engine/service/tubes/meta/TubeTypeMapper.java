package com.jingyicare.jingyi_icis_engine.service.tubes.meta;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;

import com.jingyicare.jingyi_icis_engine.entity.tubes.TubeType;
import com.jingyicare.jingyi_icis_engine.entity.tubes.TubeTypeAttribute;
import com.jingyicare.jingyi_icis_engine.entity.tubes.TubeTypeStatus;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisTube.TubeTypeListPB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisTube.TubeTypePB;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisTube.TubeValueSpecPB;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;

final class TubeTypeMapper {
    private TubeTypeMapper() {}

    /** 联查按类型展示顺序和 ID 聚集，每条子项各出现一次。 */
    static TubeTypeListPB toTubeTypeListPB(ResultSet rs) throws SQLException {
        TubeTypeListPB.Builder result = TubeTypeListPB.newBuilder();
        TubeTypePB.Builder type = null;
        while (rs.next()) {
            int id = rs.getInt("id");
            if (type == null || type.getId() != id) {
                type = result.addTubeTypeBuilder().setId(id)
                    .setType(rs.getString("type"))
                    .setName(rs.getString("name"))
                    .setDrainageBalanceOutName(
                        Objects.toString(rs.getString("drainage_balance_out_name"), ""))
                    .setCategory(Objects.toString(rs.getString("category"), ""))
                    .setIsCommon(rs.getBoolean("is_common") ? 1 : 0)
                    .setIsDisabled(rs.getBoolean("is_disabled") ? 1 : 0)
                    .setDisplayOrder(rs.getInt("display_order"));
            }
            Integer specId = rs.getObject("spec_id", Integer.class);
            if (specId == null) continue;
            TubeValueSpecPB.Builder spec = rs.getBoolean("is_status")
                ? type.addStatusBuilder() : type.addAttributeBuilder();
            spec.setId(specId).setCode(rs.getString("code"))
                .setName(rs.getString("spec_name"))
                .setUiType(rs.getInt("ui_type"))
                .addAllOptValue(split(rs.getString("opt_value")))
                .addAllDefaultValue(split(rs.getString("default_value")))
                .setUnit(Objects.toString(rs.getString("unit"), ""))
                .setDisplayOrder(rs.getInt("spec_order"));
        }
        return result.build();
    }

    private static List<String> split(String text) {
        return StrUtils.isBlank(text) ? List.of() : List.of(text.split(","));
    }

    static TubeType toTubeTypeEntity(
        String deptId, TubeTypePB value, String account, LocalDateTime now,
        /* OUT */ TubeType row
    ) {
        row.setDeptId(deptId);
        row.setType(value.getType());
        row.setName(value.getName());
        row.setDrainageBalanceOutName(value.getDrainageBalanceOutName());
        row.setCategory(value.getCategory());
        row.setIsCommon(value.getIsCommon() > 0);
        row.setIsDisabled(value.getIsDisabled() > 0);
        row.setDisplayOrder(value.getDisplayOrder());
        row.setModifiedBy(account);
        row.setModifiedAt(now);
        row.setIsDeleted(false);
        return row;
    }

    static TubeTypeAttribute toTubeTypeAttributeEntity(
        int typeId, TubeValueSpecPB value, String account, LocalDateTime now,
        /* OUT */ TubeTypeAttribute row
    ) {
        row.setTubeTypeId(typeId);
        row.setAttribute(value.getCode());
        row.setName(value.getName());
        row.setUiType(value.getUiType());
        row.setOptValue(String.join(",", value.getOptValueList()));
        row.setDefaultValue(String.join(",", value.getDefaultValueList()));
        row.setUnit(value.getUnit());
        row.setDisplayOrder(value.getDisplayOrder());
        row.setModifiedBy(account);
        row.setModifiedAt(now);
        row.setIsDeleted(false);
        return row;
    }

    static TubeTypeStatus toTubeTypeStatusEntity(
        int typeId, TubeValueSpecPB value, String account, LocalDateTime now,
        /* OUT */ TubeTypeStatus row
    ) {
        row.setTubeTypeId(typeId);
        row.setStatus(value.getCode());
        row.setName(value.getName());
        row.setUiType(value.getUiType());
        row.setOptValue(String.join(",", value.getOptValueList()));
        row.setDefaultValue(String.join(",", value.getDefaultValueList()));
        row.setUnit(value.getUnit());
        row.setDisplayOrder(value.getDisplayOrder());
        row.setModifiedBy(account);
        row.setModifiedAt(now);
        row.setIsDeleted(false);
        return row;
    }
}
