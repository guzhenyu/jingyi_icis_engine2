package com.jingyicare.jingyi_icis_engine.service.bga.meta;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;

import lombok.extern.slf4j.Slf4j;

import com.jingyicare.jingyi_icis_engine.entity.monitorings.BgaCategoryMapping;
import com.jingyicare.jingyi_icis_engine.entity.monitorings.BgaParam;
import com.jingyicare.jingyi_icis_engine.entity.users.CurrentAccount;
import com.jingyicare.jingyi_icis_engine.proto.IcisConfig.Config;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.BgaParamPB;
import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.proto.config.IcisMonitoring.MonitoringParamPB;
import com.jingyicare.jingyi_icis_engine.proto.shared.Shared.EnumValue;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.BgaCategoryMappingRepository;
import com.jingyicare.jingyi_icis_engine.repository.monitorings.BgaParamRepository;
import com.jingyicare.jingyi_icis_engine.service.monitorings.meta.DeptMonMetaReader;
import com.jingyicare.jingyi_icis_engine.service.users.UserQuery;
import com.jingyicare.jingyi_icis_engine.utils.StrUtils;

/** 配置与同步共用的查询，不补建参数或恢复已删除映射。 */
@Service
@Slf4j
public class BgaMetaReader {
    public BgaMetaReader(
        Config config, UserQuery userQuery, DeptMonMetaReader monitoring,
        BgaParamRepository params, BgaCategoryMappingRepository mappings
    ) {
        this.userQuery = userQuery;
        this.monitoring = monitoring;
        this.params = params;
        this.mappings = mappings;
        this.categories = config.getBga().getEnums().getBgaCategoryList().stream()
            .collect(Collectors.toMap(EnumValue::getId, EnumValue::getName,
                (left, right) -> left, LinkedHashMap::new));
        this.categoryIds = List.copyOf(categories.keySet());
    }

    public StatusCode validateDept(String deptId) {
        if (StrUtils.isBlank(deptId)) return StatusCode.DEPT_IS_EMPTY;
        return userQuery.departmentExists(deptId) ? StatusCode.OK : StatusCode.DEPARTMENT_NOT_FOUND;
    }

    public StatusCode validateConfigAccess(String deptId, CurrentAccount account) {
        if (account == null) return StatusCode.ACCOUNT_NOT_FOUND;
        StatusCode status = validateDept(deptId);
        if (status != StatusCode.OK) return status;
        return userQuery.canAccessDept(account, deptId)
            ? StatusCode.OK : StatusCode.NO_PERMISSION_TO_OPERATE;
    }

    public List<Integer> categoryIds() {
        return categoryIds;
    }

    public boolean isValidCategory(int id) {
        return id > 0 && categories.containsKey(id);
    }

    public String categoryName(int id) {
        return categories.getOrDefault(id, "");
    }

    public List<BgaParamPB> readParams(String deptId) {
        List<BgaParam> rows = activeParams(deptId);
        Map<String, MonitoringParamPB> dictionary =
            monitoring.getMonitoringParams(deptId, paramCodes(rows));
        List<BgaParamPB> result = new ArrayList<>();
        for (BgaParam row : rows) {
            MonitoringParamPB meta = dictionary.get(row.getMonitoringParamCode());
            if (meta == null) {
                log.error("缺少血气参数的监护字典项，编码 {}", row.getMonitoringParamCode());
                continue;
            }
            result.add(BgaMetaMapper.toBgaParamPB(row, meta));
        }
        return result;
    }

    // 启用标记只控制显示。观察同步与 LIS 均允许未启用但未删除的参数。
    public Set<String> observationParamCodes(String deptId) {
        return paramCodes(activeParams(deptId));
    }

    private Set<String> paramCodes(List<BgaParam> rows) {
        return rows.stream().map(BgaParam::getMonitoringParamCode)
            .filter(code -> !StrUtils.isBlank(code))
            .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    public List<BgaParam> activeParams(String deptId) {
        return params.findByDeptIdAndIsDeletedFalseOrderByDisplayOrder(deptId);
    }

    public boolean hasLisMapping(String deptId) {
        return !lisItemCodes(deptId).isEmpty() && !lisResultMappings(deptId).isEmpty();
    }

    public Map<Integer, String> lisItemCodes(String deptId) {
        List<BgaCategoryMapping> rows =
            mappings.findByDeptIdAndIsDeletedFalseOrderByBgaCategoryId(deptId);
        return activeItemCodes(preferredMappings(rows));
    }

    // 旧同步需区分从未配置与只剩软删除记录，不能用已删除的项目编码取数。
    public LegacyMappings legacyMappings(String deptId) {
        Map<Integer, BgaCategoryMapping> rows =
            preferredMappings(mappings.findByDeptIdOrderByBgaCategoryId(deptId));
        Set<Integer> retired = rows.values().stream()
            .filter(BgaCategoryMapping::getIsDeleted)
            .map(BgaCategoryMapping::getBgaCategoryId).collect(Collectors.toSet());
        return new LegacyMappings(activeItemCodes(rows), retired);
    }

    public record LegacyMappings(Map<Integer, String> lisItems, Set<Integer> retired) {
        public boolean usesDevice(int categoryId) {
            return !retired.contains(categoryId) && !lisItems.containsKey(categoryId);
        }
    }

    private Map<Integer, String> activeItemCodes(Map<Integer, BgaCategoryMapping> rows) {
        Map<Integer, String> result = new LinkedHashMap<>();
        rows.forEach((id, row) -> {
            if (row.getIsDeleted()) return;
            String code = BgaMetaMapper.normalizeCode(row.getLisItemCode());
            if (code != null) result.put(id, code);
        });
        return result;
    }

    public Map<String, List<String>> lisResultMappings(String deptId) {
        Map<String, List<String>> result = new LinkedHashMap<>();
        for (BgaParam row : activeParams(deptId)) {
            String code = BgaMetaMapper.normalizeCode(row.getLisResultCode());
            if (code == null || StrUtils.isBlank(row.getMonitoringParamCode())) continue;
            result.computeIfAbsent(code, key -> new ArrayList<>())
                .add(row.getMonitoringParamCode());
        }
        return result;
    }

    // 仅用于配置页，调用方已持有科室配置锁。返回可供恢复的历史行，不执行恢复。
    public Map<Integer, BgaCategoryMapping> mappingsForEdit(String deptId) {
        return preferredMappings(mappings.findByDeptIdOrderByBgaCategoryId(deptId));
    }

    private Map<Integer, BgaCategoryMapping> preferredMappings(List<BgaCategoryMapping> rows) {
        Map<Integer, BgaCategoryMapping> result = new LinkedHashMap<>();
        for (BgaCategoryMapping row : rows) {
            int id = row.getBgaCategoryId();
            if (!isValidCategory(id)) continue;
            // 先选活动行，无活动行时沿用修改时间最新的历史映射。
            result.merge(id, row, (left, right) -> {
                if (!left.getIsDeleted().equals(right.getIsDeleted())) {
                    return left.getIsDeleted() ? right : left;
                }
                return right.getModifiedAt().isAfter(left.getModifiedAt()) ? right : left;
            });
        }
        return result;
    }

    private final UserQuery userQuery;
    private final DeptMonMetaReader monitoring;
    private final BgaParamRepository params;
    private final BgaCategoryMappingRepository mappings;
    private final Map<Integer, String> categories;
    private final List<Integer> categoryIds;
}
