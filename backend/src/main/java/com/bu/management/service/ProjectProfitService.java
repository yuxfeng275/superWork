package com.bu.management.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.bu.management.dto.ProjectProfitAllocationBatchRequest;
import com.bu.management.entity.BizLineProfitReport;
import com.bu.management.entity.BusinessLine;
import com.bu.management.entity.Project;
import com.bu.management.entity.ProjectProfitAllocation;
import com.bu.management.entity.RevenueContractEntry;
import com.bu.management.entity.RevenueCostEntry;
import com.bu.management.entity.RevenueMonthClose;
import com.bu.management.entity.WorktimeSyncLog;
import com.bu.management.mapper.BizLineProfitReportMapper;
import com.bu.management.mapper.BusinessLineMapper;
import com.bu.management.mapper.ProjectMapper;
import com.bu.management.mapper.ProjectProfitAllocationMapper;
import com.bu.management.mapper.RevenueContractEntryMapper;
import com.bu.management.mapper.RevenueCostEntryMapper;
import com.bu.management.mapper.RevenueMonthCloseMapper;
import com.bu.management.vo.ProjectProfitDetailVO;
import com.bu.management.vo.ProjectProfitMonthSyncVO;
import com.bu.management.vo.ProjectProfitReportVO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 项目利润表（月份 × 业务线 × 分类 × 项目），表头固定 15 列。
 * <p>口径：</p>
 * <ul>
 *   <li>报表月份轴只由工时系统业务线利润镜像（biz_line_profit_report）已同步月份驱动；
 *       合计行整行取镜像值（未税），与《业务线营收利润月度汇总表》天然对齐。</li>
 *   <li>full 线（云鹿Saas/定制）项目行营收 = OA 合同已交付金额（含税，receivable_amount 按 delivery_date 落月、
 *       交付日期不超过今天）÷(1+业务线 taxRate/100) 换算为未税，
 *       与镜像合计（财报未税）同口径可比；差额所有项（9 列：营收/6 成本列/工时/人工成本）支持按
 *       月×目标（项目/销售/其他事项行，project_profit_allocation）手动分配，分配后差额归零即自动消行。</li>
 *   <li>aggregate 线（会员通）「项目集」行、simple 线（精准）单行：营收与 6 成本列直接取镜像线级值（该行即整线）。</li>
 *   <li>销售分类下两行：「销售」= 该线全部 work_type=sales 工时成本（营收为 0）；「其他事项」= work_type=project 且
 *       project_id 为空的工时成本；aggregate 线无「其他事项」行（并入项目集），simple 线无销售行。</li>
 *   <li>差额行 = 合计 − Σ全部明细行（固定口径，不随筛选变化；筛选只影响显示哪些行）。</li>
 *   <li>块级汇总行（SUMMARY）= Σ 块内各业务线合计行（镜像值求和），毛利/率按公式重算，
 *       随 businessLineIds 过滤联动；月度、H1/H2、全年块均提供。</li>
 *   <li>考核毛利 = 营业收入 − 短信成本 − 直接成本 − 平台佣金 − 赔付 − 协力外包 − 软件赠送 − 成本(人工)，
 *       每行按公式重算；率 = 毛利/营收×100（HALF_UP 2 位，营收为 0/null 时率为 null）。</li>
 * </ul>
 * <p>项目别名归并（佳贝艾特/海普诺凯 → 澳优）与 rootIdOf 归并逻辑与营收侧（RevenueContractAssignment /
 * 明细归属）保持一致，本类内自持实现，不依赖已下线的交付与利润模块。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ProjectProfitService {

    /** 可分配的全部列（差额所有项）：6 成本列 + 营收 / 工时 / 人工成本 */
    public static final Set<String> ALLOCATABLE_FIELDS = Set.of(
            "revenue", "sms", "direct", "platform_fee", "compensation", "outsourcing", "software_gift",
            "hours", "cost");

    /** 分配目标类型：project=项目行/项目集/精准单行；sales=销售行；line_other=full 线「其他事项」行。
     *  非项目目标（sales/line_other/项目集/精准单行）的 project_id 一律为 0 */
    public static final String TARGET_PROJECT = "project";
    public static final String TARGET_SALES = "sales";
    public static final String TARGET_LINE_OTHER = "line_other";

    /** 营收侧别名口径（RevenueContractAssignment 同款）：别名项目（源）并入同业务线目标主项目行 */
    private static final Map<String, String> PROJECT_ALIASES = Map.of(
            "佳贝艾特", "澳优",
            "海普诺凯", "澳优");
    private static final DateTimeFormatter MONTH_FMT = DateTimeFormatter.ofPattern("yyyy-MM");
    private static final Pattern YM_PATTERN = Pattern.compile("\\d{4}-\\d{2}");
    private static final String MODE_FULL = "full";
    private static final String MODE_AGGREGATE = "aggregate";
    private static final String MODE_SIMPLE = "simple";
    private static final String ROW_PROJECT = "PROJECT";
    private static final String ROW_SALES = "SALES";
    private static final String ROW_LINE_OTHER = "LINE_OTHER";
    /** full 线「其他事项」行的展示名（无项目的项目工时） */
    private static final String NAME_LINE_OTHER = "其他事项";
    private static final String ROW_TOTAL = "TOTAL";
    private static final String ROW_RESIDUAL = "RESIDUAL";
    private static final String ROW_SUMMARY = "SUMMARY";
    private static final List<String> PERIOD_ORDER = List.of("H1", "H2", "YEAR");

    private final BizLineProfitReportMapper reportMapper;
    private final BusinessLineMapper businessLineMapper;
    private final RevenueCostEntryMapper costEntryMapper;
    private final RevenueContractEntryMapper contractEntryMapper;
    private final ProjectProfitAllocationMapper allocationMapper;
    private final ProjectMapper projectMapper;
    private final WorktimeMonthlySyncService worktimeMonthlySyncService;
    private final BusinessLineProfitService businessLineProfitService;
    private final RevenueMonthCloseMapper monthCloseMapper;
    private final PendingDeliveryService pendingDeliveryService;

    // ==================== 报表查询 ====================

    public ProjectProfitReportVO query(int year, List<Integer> months, List<String> periods,
                                       List<Long> businessLineIds, List<String> categories, List<Long> projectIds) {
        Dataset ds = loadDataset(year);
        Filters filters = new Filters(
                businessLineIds == null ? Set.of() : Set.copyOf(businessLineIds),
                categories == null ? Set.of() : Set.copyOf(categories),
                projectIds == null ? Set.of() : Set.copyOf(projectIds));

        // 未出报月份：工时系统对未确认月份返回全零镜像行（同步日志可见 bl_profit success 但全 0）。
        // 任意月份镜像全零（不限当月——已过去但工时系统尚未出报的月份同样命中，如锁定销售交付后
        // 财报月报未确认的 9 月）都视为「未出报」：从正式月份轴剔除，改按预估块展示（项目行取 OA 合同
        // 已交付），避免「合计全 0、项目行有数、差额巨额负数」的矛盾展示；工时系统出报并同步后镜像覆盖，预估块自动消失
        YearMonth current = YearMonth.now();
        String currentYm = current.format(MONTH_FMT);
        List<String> unreportedMonths = ds.availableMonths.stream()
                .filter(m -> mirrorAllZero(ds, m))
                .toList();
        if (!unreportedMonths.isEmpty()) {
            Set<String> unreported = Set.copyOf(unreportedMonths);
            ds.availableMonths = ds.availableMonths.stream()
                    .filter(m -> !unreported.contains(m)).collect(Collectors.toList());
        }

        ProjectProfitReportVO vo = new ProjectProfitReportVO();
        vo.setYear(year);
        vo.setAvailableMonths(ds.availableMonths);
        vo.setLastSyncedAt(ds.lastSyncedAt);
        vo.setLineOptions(buildLineOptions(ds));

        List<ProjectProfitReportVO.Block> blocks = new ArrayList<>();
        List<String> requestedPeriods = normalizePeriods(periods);
        if (!requestedPeriods.isEmpty()) {
            for (String period : requestedPeriods) {
                List<String> periodMonths = periodMonths(year, period).stream()
                        .filter(ds.availableMonths::contains)
                        .toList();
                if (periodMonths.isEmpty()) {
                    continue;
                }
                blocks.add(buildPeriodBlock(period, periodMonths, ds, filters));
            }
        } else if (months != null && !months.isEmpty()) {
            for (Integer month : months.stream().filter(Objects::nonNull).distinct().sorted().toList()) {
                String yearMonth = String.format("%d-%02d", year, month);
                if (ds.availableMonths.contains(yearMonth)) {
                    blocks.add(buildMonthBlock(yearMonth, ds, filters));
                }
            }
        } else {
            for (String yearMonth : ds.availableMonths) {
                blocks.add(buildMonthBlock(yearMonth, ds, filters));
            }
        }
        // 预估块：未出报月份（镜像全零，含当月及已过去月份、任意年份）+ 当月未同步 + 当年未来月份
        // （有待交付合同）。与正式块按月份排序混排，月份轴补回这些月份保证筛选器可选；
        // 工时系统出报并同步后镜像覆盖，预估块自动消失
        if (requestedPeriods.isEmpty()) {
            List<String> axis = null;
            List<String> provisionalMonths = new ArrayList<>();
            for (String unreported : unreportedMonths) {
                int monthValue = Integer.parseInt(unreported.substring(5));
                if (months != null && !months.isEmpty() && !months.contains(monthValue)) {
                    continue;
                }
                provisionalMonths.add(unreported);
            }
            if (year == current.getYear() && !ds.availableMonths.contains(currentYm)
                    && !provisionalMonths.contains(currentYm)
                    && (months == null || months.isEmpty() || months.contains(current.getMonthValue()))) {
                provisionalMonths.add(currentYm);
            }
            for (String yearMonth : provisionalMonths) {
                ProjectProfitReportVO.Block provisional = buildProvisionalBlock(yearMonth, ds, filters);
                if (provisional != null) {
                    blocks.add(provisional);
                    if (axis == null) {
                        axis = new ArrayList<>(vo.getAvailableMonths());
                    }
                    if (!axis.contains(yearMonth)) {
                        axis.add(yearMonth);
                    }
                }
            }
            // 未来月份（当年未发生，含当月之后的月份）：有待交付合同的月份各生成一个预估块
            if (year == current.getYear()) {
                for (int m = current.getMonthValue() + 1; m <= 12; m++) {
                    if (months != null && !months.isEmpty() && !months.contains(m)) {
                        continue;
                    }
                    String yearMonth = String.format("%d-%02d", year, m);
                    if (ds.pendingByMonth.getOrDefault(yearMonth, List.of()).isEmpty()) {
                        continue;
                    }
                    ProjectProfitReportVO.Block provisional = buildProvisionalBlock(yearMonth, ds, filters);
                    if (provisional != null) {
                        blocks.add(provisional);
                        if (axis == null) {
                            axis = new ArrayList<>(vo.getAvailableMonths());
                        }
                        axis.add(yearMonth);
                    }
                }
            }
            if (axis != null) {
                axis.sort(null);
                vo.setAvailableMonths(axis);
            }
            // 预估块可能落在正式块之前（如已过去的未出报月份），统一按月份键排序
            blocks.sort(Comparator.comparing(ProjectProfitReportVO.Block::getKey));
        }
        vo.setBlocks(blocks);
        return vo;
    }

    /** 镜像是否全零占位（工时系统对未出报月份返回全零行）：所有 managed 线的全部指标均为 0/null */
    private boolean mirrorAllZero(Dataset ds, String yearMonth) {
        for (BusinessLine line : ds.managedLines) {
            MirrorAcc mirror = ds.mirror(yearMonth, line.getId());
            if (mirror == null) {
                continue;
            }
            for (BigDecimal v : List.of(nz(mirror.revenue), nz(mirror.smsCost), nz(mirror.directCost),
                    nz(mirror.platformFee), nz(mirror.compensation), nz(mirror.outsourcing),
                    nz(mirror.softwareGift), nz(mirror.totalHours), nz(mirror.laborCost1))) {
                if (v.signum() != 0) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * 预估块（当月 + 未来月份）：
     * <ul>
     *   <li>营收 = 当月已交付（delivery_date 落月）+ 已确认待交付合同（delivery_date 为空，按服务结束月归月，
     *       逾期计入当月；含税转未税：item_desc/合同名含「软件」按 13%，其余按 6%）；</li>
     *   <li>未确认待交付合同仅以 unconfirmedRevenue 展示（前端「+xx 待确认」），不计入成本与利润；</li>
     *   <li>成本 = 近 3 个已完结月份镜像均值（含 6 成本列 + 人工），仅业务线合计维度，不分配到项目行；</li>
     *   <li>项目行、销售行、其他事项行按已完结月份的结构完整列出，没有营收的行也保留；
     *       已同步的工时成本记到对应项目/销售/其他事项行；</li>
     *   <li>差额行仅保留营收维度（未归桶合同的金额），工时/成本差额恒为 0（成本本就是线级估计）。</li>
     * </ul>
     */
    private ProjectProfitReportVO.Block buildProvisionalBlock(String yearMonth, Dataset ds, Filters filters) {
        YearMonth ym = YearMonth.parse(yearMonth);

        ProjectProfitReportVO.Block block = new ProjectProfitReportVO.Block();
        block.setKey(yearMonth);
        block.setLabel(ym.getMonthValue() + "月");
        block.setProvisional(true);
        block.setProvisionalNote("预估：营收 = 当月已交付 + 已确认待交付合同（按服务结束月归月，逾期计入当月；"
                + "含税转未税，软件产品 13%、其余 6%）；未确认待交付仅以「+xx 待确认」展示，不计入成本与利润；"
                + "成本 = 近 3 个已完结月份均值（业务线级，含全部成本项）；"
                + "工时系统该月财报确认出报后，点「同步月度数据」即覆盖为真实数据");

        List<ProjectProfitReportVO.Line> lines = new ArrayList<>();
        for (BusinessLine line : ds.managedLines) {
            if (!filters.businessLineIds.isEmpty() && !filters.businessLineIds.contains(line.getId())) {
                continue;
            }
            // 营收：已交付（booked）+ 已确认待交付；项目行按根项目归集，未归桶部分留差额
            List<RevenueContractEntry> booked = ds.contractsRaw(yearMonth).stream()
                    .filter(e -> Objects.equals(e.getBizLineId(), line.getId()))
                    .toList();
            List<RevenueContractEntry> pendings = ds.pendingByMonth(yearMonth).stream()
                    .filter(e -> Objects.equals(e.getBizLineId(), line.getId()))
                    .toList();
            MirrorAcc avgCost = ds.avgCostByLine.get(line.getId());

            Map<Long, BigDecimal> revenueByRoot = new LinkedHashMap<>();
            Map<Long, BigDecimal> unconfirmedByRoot = new LinkedHashMap<>();
            BigDecimal lineRevenue = BigDecimal.ZERO;
            BigDecimal lineUnconfirmed = BigDecimal.ZERO;
            for (RevenueContractEntry entry : booked) {
                BigDecimal exTax = provisionalExTax(entry);
                lineRevenue = lineRevenue.add(exTax);
                Long root = ds.rootOf(entry.getProjectId());
                if (root != null) {
                    revenueByRoot.merge(root, exTax, BigDecimal::add);
                }
            }
            for (RevenueContractEntry entry : pendings) {
                BigDecimal exTax = provisionalExTax(entry);
                boolean confirmed = ds.confirmedEntryIds.contains(entry.getId());
                Long root = ds.rootOf(entry.getProjectId());
                if (confirmed) {
                    lineRevenue = lineRevenue.add(exTax);
                    if (root != null) {
                        revenueByRoot.merge(root, exTax, BigDecimal::add);
                    }
                } else {
                    lineUnconfirmed = lineUnconfirmed.add(exTax);
                    if (root != null) {
                        unconfirmedByRoot.merge(root, exTax, BigDecimal::add);
                    }
                }
            }

            List<ProjectProfitReportVO.Row> rows = provisionalDetailRows(
                    line, yearMonth, ds, revenueByRoot, unconfirmedByRoot, lineRevenue, lineUnconfirmed);
            rows.forEach(this::finalizeRow);

            ProjectProfitReportVO.Row total = newRow(ROW_TOTAL, null, null, "合计", false);
            total.setRevenue(lineRevenue);
            total.setUnconfirmedRevenue(lineUnconfirmed);
            total.setHours(null);   // 预估月无工时数据
            // 成本 = 近 3 个已完结月均值（业务线级）：6 成本列 + 人工成本
            if (avgCost != null) {
                total.setSmsCost(nz(avgCost.smsCost));
                total.setDirectCost(nz(avgCost.directCost));
                total.setPlatformFee(nz(avgCost.platformFee));
                total.setCompensation(nz(avgCost.compensation));
                total.setOutsourcing(nz(avgCost.outsourcing));
                total.setSoftwareGift(nz(avgCost.softwareGift));
                total.setCost(nz(avgCost.laborCost1));
            }
            finalizeRow(total);

            ProjectProfitReportVO.Line out = assembleLine(line, rows, total, filters);
            // 预估月差额仅保留营收维度（人工成本是线级估计，不进差额）
            out.getResidual().setHours(BigDecimal.ZERO);
            out.getResidual().setCost(BigDecimal.ZERO);
            finalizeRow(out.getResidual());
            lines.add(out);
        }
        if (lines.isEmpty()) {
            return null;
        }
        block.setLines(lines);
        block.setSummary(buildSummary(lines));
        return block;
    }

    /**
     * 预估月明细行：结构与已完结月份一致（full = 全部根项目 + 销售 + 其他事项，
     * aggregate = 项目集 + 销售，simple = 单行）。营收取本月已交付/已确认待交付，没有营收的项目行保留为 0；
     * 工时成本取该月已同步的 cost entry，没有则行上为 0。
     */
    private List<ProjectProfitReportVO.Row> provisionalDetailRows(
            BusinessLine line, String yearMonth, Dataset ds,
            Map<Long, BigDecimal> revenueByRoot, Map<Long, BigDecimal> unconfirmedByRoot,
            BigDecimal lineRevenue, BigDecimal lineUnconfirmed) {
        String mode = modeOf(line);
        List<RevenueCostEntry> costs = ds.costs(yearMonth, line.getId());
        List<ProjectProfitReportVO.Row> rows = new ArrayList<>();
        if (MODE_SIMPLE.equals(mode)) {
            ProjectProfitReportVO.Row row = newRow(ROW_PROJECT, "项目", null, line.getName(), false);
            row.setRevenue(lineRevenue);
            row.setUnconfirmedRevenue(lineUnconfirmed);
            for (RevenueCostEntry entry : costs) {
                addLabor(row, entry);
            }
            rows.add(row);
            return rows;
        }
        if (MODE_AGGREGATE.equals(mode)) {
            ProjectProfitReportVO.Row agg = newRow(ROW_PROJECT, "项目", null, "项目集", false);
            agg.setRevenue(lineRevenue);
            agg.setUnconfirmedRevenue(lineUnconfirmed);
            ProjectProfitReportVO.Row sales = salesRow(BigDecimal.ZERO, BigDecimal.ZERO);
            for (RevenueCostEntry entry : costs) {
                if (isSales(entry.getWorkType())) {
                    addLabor(sales, entry);
                } else {
                    addLabor(agg, entry);
                }
            }
            rows.add(agg);
            rows.add(sales);
            return rows;
        }
        Map<Long, ProjectProfitReportVO.Row> projectRows = new LinkedHashMap<>();
        for (Project root : ds.rootProjects(line.getId())) {
            ProjectProfitReportVO.Row row = newRow(ROW_PROJECT, "项目", root.getId(), root.getName(), false);
            row.setRevenue(nz(revenueByRoot.get(root.getId())));
            row.setUnconfirmedRevenue(nz(unconfirmedByRoot.get(root.getId())));
            projectRows.put(root.getId(), row);
        }
        ProjectProfitReportVO.Row sales = salesRow(BigDecimal.ZERO, BigDecimal.ZERO);
        ProjectProfitReportVO.Row lineOther = newRow(ROW_LINE_OTHER, "销售", null, NAME_LINE_OTHER, false);
        for (RevenueCostEntry entry : costs) {
            if (isSales(entry.getWorkType())) {
                addLabor(sales, entry);
                continue;
            }
            if (entry.getProjectId() == null) {
                addLabor(lineOther, entry);
                continue;
            }
            Long root = ds.rootOf(entry.getProjectId());
            ProjectProfitReportVO.Row row = root == null ? null : projectRows.get(root);
            if (row != null) {
                addLabor(row, entry);
            }
        }
        rows.addAll(projectRows.values());
        rows.add(sales);
        rows.add(lineOther);
        return rows;
    }

    /** 在途月含税→未税：item_desc 或合同名含「软件」按 13%，其余按 6%（用户拍板的预估口径） */
    private BigDecimal provisionalExTax(RevenueContractEntry entry) {
        String text = (entry.getItemDesc() == null ? "" : entry.getItemDesc())
                + (entry.getContractName() == null ? "" : entry.getContractName());
        BigDecimal divisor = text.contains("软件") ? new BigDecimal("1.13") : new BigDecimal("1.06");
        return nz(entry.getReceivableAmount()).divide(divisor, 2, RoundingMode.HALF_UP);
    }

    /**
     * 仅纳入当月存在镜像行的业务线；镜像缺失的月份返回空 lines。
     */
    private ProjectProfitReportVO.Block buildMonthBlock(String yearMonth, Dataset ds, Filters filters) {
        ProjectProfitReportVO.Block block = new ProjectProfitReportVO.Block();
        block.setKey(yearMonth);
        block.setLabel(Integer.parseInt(yearMonth.substring(5)) + "月");
        List<ProjectProfitReportVO.Line> lines = new ArrayList<>();
        for (BusinessLine line : ds.managedLines) {
            if (!filters.businessLineIds.isEmpty() && !filters.businessLineIds.contains(line.getId())) {
                continue;
            }
            MirrorAcc mirror = ds.mirror(yearMonth, line.getId());
            if (mirror == null) {
                continue;
            }
            List<ProjectProfitReportVO.Row> rows = buildMonthRows(line, yearMonth, ds, mirror);
            lines.add(assembleLine(line, rows, mirrorTotal(mirror), filters));
        }
        block.setLines(lines);
        block.setSummary(buildSummary(lines));
        return block;
    }

    /** 期间聚合块（H1/H2/全年）：行按 (rowType, projectId) 跨月求和后重算毛利/率；合计 = 镜像跨月求和 */
    private ProjectProfitReportVO.Block buildPeriodBlock(String period, List<String> periodMonths,
                                                         Dataset ds, Filters filters) {
        ProjectProfitReportVO.Block block = new ProjectProfitReportVO.Block();
        block.setKey(period);
        block.setLabel("YEAR".equals(period) ? "全年" : period);
        List<ProjectProfitReportVO.Line> lines = new ArrayList<>();
        for (BusinessLine line : ds.managedLines) {
            if (!filters.businessLineIds.isEmpty() && !filters.businessLineIds.contains(line.getId())) {
                continue;
            }
            MirrorAcc mirrorSum = null;
            Map<String, ProjectProfitReportVO.Row> merged = new LinkedHashMap<>();
            for (String yearMonth : periodMonths) {
                MirrorAcc mirror = ds.mirror(yearMonth, line.getId());
                if (mirror == null) {
                    continue;
                }
                if (mirrorSum == null) {
                    mirrorSum = new MirrorAcc();
                }
                mirrorSum.add(mirror);
                for (ProjectProfitReportVO.Row row : buildMonthRows(line, yearMonth, ds, mirror)) {
                    mergeRow(merged, row);
                }
            }
            if (mirrorSum == null) {
                continue;
            }
            List<ProjectProfitReportVO.Row> rows = new ArrayList<>(merged.values());
            rows.forEach(this::finalizeRow);
            lines.add(assembleLine(line, rows, mirrorTotal(mirrorSum), filters));
        }
        block.setLines(lines);
        block.setSummary(buildSummary(lines));
        return block;
    }

    /** 单线单月明细行（项目行… → 销售行 → 其他事项行），未过滤、未算差额 */
    private List<ProjectProfitReportVO.Row> buildMonthRows(BusinessLine line, String yearMonth,
                                                           Dataset ds, MirrorAcc mirror) {
        String mode = modeOf(line);
        List<RevenueCostEntry> costs = ds.costs(yearMonth, line.getId());
        List<ProjectProfitReportVO.Row> rows = new ArrayList<>();
        if (MODE_SIMPLE.equals(mode)) {
            // 精准：单行合并 project+sales 工时成本；营收与 6 成本列取镜像线级值；差额各项可手动分配（目标 project:0）
            ProjectProfitReportVO.Row row = newRow(ROW_PROJECT, "项目", null, line.getName(), false);
            for (RevenueCostEntry entry : costs) {
                addLabor(row, entry);
            }
            applyMirror(row, mirror);
            applyAllocations(row, ds.allocations(yearMonth, line.getId(), TARGET_PROJECT, 0L));
            finalizeRow(row);
            rows.add(row);
            return rows;
        }
        if (MODE_AGGREGATE.equals(mode)) {
            // 会员通：「项目集」行即整线（含 project_id 为空的 project 行）；营收与 6 成本列取镜像；差额各项可分配（project:0 / sales:0）
            ProjectProfitReportVO.Row agg = newRow(ROW_PROJECT, "项目", null, "项目集", false);
            BigDecimal salesHours = BigDecimal.ZERO;
            BigDecimal salesCost = BigDecimal.ZERO;
            for (RevenueCostEntry entry : costs) {
                if (isSales(entry.getWorkType())) {
                    salesHours = salesHours.add(nz(entry.getHours()));
                    salesCost = salesCost.add(nz(entry.getCostAmount()));
                } else {
                    addLabor(agg, entry);
                }
            }
            applyMirror(agg, mirror);
            applyAllocations(agg, ds.allocations(yearMonth, line.getId(), TARGET_PROJECT, 0L));
            finalizeRow(agg);
            rows.add(agg);
            ProjectProfitReportVO.Row sales = salesRow(salesHours, salesCost);
            applyAllocations(sales, ds.allocations(yearMonth, line.getId(), TARGET_SALES, 0L));
            finalizeRow(sales);
            rows.add(sales);
            return rows;
        }
        // full：每个根项目一行（别名归并），工时/成本取 revenue_cost_entry，营收取 OA 合同（含税→未税），差额各项可手动分配
        Map<Long, ProjectProfitReportVO.Row> projectRows = new LinkedHashMap<>();
        for (Project root : ds.rootProjects(line.getId())) {
            ProjectProfitReportVO.Row row = newRow(ROW_PROJECT, "项目", root.getId(), root.getName(), true);
            row.setRevenue(exTax(ds.contractInclTax(yearMonth, root.getId()), ds.taxDivisor(line.getId())));
            applyAllocations(row, ds.allocations(yearMonth, line.getId(), TARGET_PROJECT, root.getId()));
            projectRows.put(root.getId(), row);
        }
        ProjectProfitReportVO.Row sales = salesRow(BigDecimal.ZERO, BigDecimal.ZERO);
        ProjectProfitReportVO.Row lineOther = newRow(ROW_LINE_OTHER, "销售", null, NAME_LINE_OTHER, false);
        for (RevenueCostEntry entry : costs) {
            if (isSales(entry.getWorkType())) {
                addLabor(sales, entry);
                continue;
            }
            if (entry.getProjectId() == null) {
                // 无项目的项目工时 →「其他事项」行
                addLabor(lineOther, entry);
                continue;
            }
            Long root = ds.rootOf(entry.getProjectId());
            ProjectProfitReportVO.Row row = root == null ? null : projectRows.get(root);
            if (row != null) {
                addLabor(row, entry);
            }
            // 项目缺失/跨线等无法归桶的行落入差额行（合计 − Σ明细）暴露
        }
        applyAllocations(sales, ds.allocations(yearMonth, line.getId(), TARGET_SALES, 0L));
        applyAllocations(lineOther, ds.allocations(yearMonth, line.getId(), TARGET_LINE_OTHER, 0L));
        projectRows.values().forEach(this::finalizeRow);
        finalizeRow(sales);
        finalizeRow(lineOther);
        rows.addAll(projectRows.values());
        rows.add(sales);
        rows.add(lineOther);
        return rows;
    }

    /** 跨业务线汇总行 = Σ 块内各业务线合计行（镜像口径求和），毛利/率按公式重算；块内无业务线返回 null */
    private ProjectProfitReportVO.Row buildSummary(List<ProjectProfitReportVO.Line> lines) {
        if (lines.isEmpty()) {
            return null;
        }
        ProjectProfitReportVO.Row summary = newRow(ROW_SUMMARY, null, null, "汇总", false);
        for (ProjectProfitReportVO.Line line : lines) {
            addInto(summary, line.getTotal());
        }
        finalizeRow(summary);
        return summary;
    }

    /** 组装 Line：应用行过滤；差额行 = 合计 − Σ全部明细行（固定口径，不随 categories/projectIds 筛选变化——
     *  筛选只影响显示哪些行，不应把被过滤的行变成差额） */
    private ProjectProfitReportVO.Line assembleLine(BusinessLine line, List<ProjectProfitReportVO.Row> rows,
                                                    ProjectProfitReportVO.Row total, Filters filters) {
        List<ProjectProfitReportVO.Row> displayed = rows.stream()
                .filter(row -> keepRow(row, filters))
                .toList();
        ProjectProfitReportVO.Line out = new ProjectProfitReportVO.Line();
        out.setBusinessLineId(line.getId());
        out.setBusinessLineName(line.getName());
        out.setRevenueMode(modeOf(line));
        out.setRows(displayed);
        out.setTotal(total);
        ProjectProfitReportVO.Row residual = newRow(ROW_RESIDUAL, "差额", null, "未分配", false);
        addInto(residual, total);
        for (ProjectProfitReportVO.Row row : rows) {
            subtract(residual, row);
        }
        finalizeRow(residual);
        out.setResidual(residual);
        return out;
    }

    private boolean keepRow(ProjectProfitReportVO.Row row, Filters filters) {
        if (!filters.categories.isEmpty()) {
            if (ROW_PROJECT.equals(row.getRowType()) && !filters.categories.contains("项目")) {
                return false;
            }
            if ((ROW_SALES.equals(row.getRowType()) || ROW_LINE_OTHER.equals(row.getRowType()))
                    && !filters.categories.contains("销售")) {
                return false;
            }
        }
        // projectIds 仅过滤 PROJECT 行（销售/合计/差额保留）
        return filters.projectIds.isEmpty() || !ROW_PROJECT.equals(row.getRowType())
                || (row.getProjectId() != null && filters.projectIds.contains(row.getProjectId()));
    }

    // ==================== 月度一键同步（决策4） ====================

    /**
     * 月度一键同步：工时明细+成本分析重拉（同一管道，含销售工时）→ 业务线利润镜像刷新 → 当月逐业务线对齐。
     * 任一步失败仅体现在对应 log.status='failed'，方法本身不抛业务异常（仅参数校验抛 IllegalArgumentException）。
     */
    public ProjectProfitMonthSyncVO syncMonth(String yearMonth) {
        if (!StringUtils.hasText(yearMonth) || !YM_PATTERN.matcher(yearMonth.trim()).matches()) {
            throw new IllegalArgumentException("月份格式必须是 YYYY-MM");
        }
        final YearMonth target;
        try {
            target = YearMonth.parse(yearMonth.trim());
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("月份无效: " + yearMonth);
        }
        if (target.isAfter(YearMonth.now())) {
            throw new IllegalArgumentException("不能同步未来月份: " + yearMonth);
        }
        String normalized = target.format(MONTH_FMT);

        boolean monthClosed = monthCloseMapper.selectCount(new LambdaQueryWrapper<RevenueMonthClose>()
                .eq(RevenueMonthClose::getYearMonth, normalized)
                .isNotNull(RevenueMonthClose::getClosedAt)) > 0;

        // 1) 工时明细 + 成本分析（含销售工时）整月重拉；已完结月在内部被跳过（返回空 logs）。
        //    syncConfirmedMonths 入口的 available-months 拉取未捕获异常（如工时系统不可达），
        //    此处兜底为 failed 日志，保证编排继续、方法不抛业务异常。
        List<WorktimeSyncLog> logs = new ArrayList<>();
        try {
            logs.addAll(worktimeMonthlySyncService.syncConfirmedMonths(normalized, "manual"));
        } catch (RuntimeException ex) {
            log.error("月度一键同步：工时/成本重拉失败 {}", normalized, ex);
            WorktimeSyncLog failed = new WorktimeSyncLog();
            failed.setSyncType("worklog+cost");
            failed.setScope(normalized);
            failed.setStatus("failed");
            failed.setMessage(ex.getMessage() == null ? "工时系统同步失败" : ex.getMessage());
            failed.setTriggeredBy("manual");
            logs.add(failed);
        }
        // 2) 业务线利润镜像刷新（合计行权威来源），必须在第 1 步之后：镜像与明细同源同月刷新，差额才是当期真实对齐状态
        logs.add(businessLineProfitService.syncMonth(normalized, "manual"));

        // 3) 对齐计算：复用单月块构建；镜像无该月数据时 lines 为空列表，不报错。
        //    full 线（云鹿Saas/定制）跨线分配、共享一个差额：合并为一条对齐结果，按共享差额判定，
        //    避免单线互斥差额（分给 SAAS 项目导致定制出现相反差额）造成误报。
        Dataset ds = loadDataset(target.getYear());
        // 工时系统未出报识别：镜像行存在但全零 → 合计行为 0，对齐差额仅供参考，提示先在工时系统确认出报
        boolean mirrorZero = ds.availableMonths.contains(normalized) && mirrorAllZero(ds, normalized);
        ProjectProfitReportVO.Block block = buildMonthBlock(normalized, ds, Filters.NONE);
        List<ProjectProfitMonthSyncVO.LineAlignment> lines = new ArrayList<>();
        List<ProjectProfitReportVO.Line> fullLines = block.getLines().stream()
                .filter(l -> MODE_FULL.equals(l.getRevenueMode()))
                .toList();
        if (fullLines.size() >= 2) {
            ProjectProfitMonthSyncVO.LineAlignment shared = new ProjectProfitMonthSyncVO.LineAlignment();
            shared.setBusinessLineId(null); // null = full 线共享差额（非单线）
            shared.setBusinessLineName(fullLines.stream()
                    .map(ProjectProfitReportVO.Line::getBusinessLineName)
                    .collect(Collectors.joining(" + ")) + "（共享差额）");
            BigDecimal revenueSum = fullLines.stream()
                    .map(l -> nz(l.getResidual().getRevenue())).reduce(BigDecimal.ZERO, BigDecimal::add);
            BigDecimal costSum = fullLines.stream()
                    .map(l -> nz(l.getResidual().getCost())).reduce(BigDecimal.ZERO, BigDecimal::add);
            BigDecimal hoursSum = fullLines.stream()
                    .map(l -> nz(l.getResidual().getHours())).reduce(BigDecimal.ZERO, BigDecimal::add);
            shared.setRevenueResidual(revenueSum);
            shared.setCostResidual(costSum);
            shared.setHoursResidual(hoursSum);
            shared.setAligned(isAligned(revenueSum, costSum, hoursSum));
            lines.add(shared);
        }
        for (ProjectProfitReportVO.Line line : block.getLines()) {
            if (fullLines.size() >= 2 && fullLines.contains(line)) {
                continue; // full 线已并入共享差额条目
            }
            ProjectProfitReportVO.Row residual = line.getResidual();
            ProjectProfitMonthSyncVO.LineAlignment alignment = new ProjectProfitMonthSyncVO.LineAlignment();
            alignment.setBusinessLineId(line.getBusinessLineId());
            alignment.setBusinessLineName(line.getBusinessLineName());
            BigDecimal revenueResidual = nz(residual.getRevenue());
            BigDecimal costResidual = nz(residual.getCost());
            BigDecimal hoursResidual = nz(residual.getHours());
            alignment.setRevenueResidual(revenueResidual);
            alignment.setCostResidual(costResidual);
            alignment.setHoursResidual(hoursResidual);
            alignment.setAligned(isAligned(revenueResidual, costResidual, hoursResidual));
            lines.add(alignment);
        }

        ProjectProfitMonthSyncVO vo = new ProjectProfitMonthSyncVO();
        vo.setYearMonth(normalized);
        vo.setMonthClosed(monthClosed);
        vo.setMirrorZero(mirrorZero);
        vo.setLogs(logs);
        vo.setLines(lines);
        return vo;
    }

    /** 对齐判定：金额差额 <1 元视为换算尾差（÷(1+税率) 逐笔四舍五入），与前端差额行渲染阈值一致 */
    private boolean isAligned(BigDecimal revenueResidual, BigDecimal costResidual, BigDecimal hoursResidual) {
        return revenueResidual.abs().compareTo(BigDecimal.ONE) < 0
                && costResidual.abs().compareTo(BigDecimal.ONE) < 0
                && hoursResidual.abs().compareTo(new BigDecimal("0.0001")) < 0;
    }

    // ==================== 差额明细（待分配下钻） ====================

    /** 营收差额明细：镜像营收（财报未税） vs OA 已交付合同逐条（含税→未税），含记到别线/无法归桶的线索行 */
    public ProjectProfitDetailVO revenueDetail(String yearMonth, Long businessLineId) {
        String ym = validateDetailParams(yearMonth, businessLineId);
        BusinessLine line = businessLineMapper.selectById(businessLineId);
        Dataset ds = loadDataset(Integer.parseInt(ym.substring(0, 4)));
        Map<Long, String> lineNames = ds.managedLines.stream()
                .collect(Collectors.toMap(BusinessLine::getId, BusinessLine::getName, (a, b) -> a));

        ProjectProfitDetailVO vo = detailHead(ym, line, "revenue");
        MirrorAcc mirror = ds.mirror(ym, businessLineId);
        vo.setMirrorRevenue(mirror == null ? null : nz(mirror.revenue));

        Set<Long> ownRoots = ds.rootProjects(businessLineId).stream()
                .map(Project::getId).collect(Collectors.toSet());
        BigDecimal oaSum = BigDecimal.ZERO;
        List<ProjectProfitDetailVO.RevenueRow> rows = new ArrayList<>();
        for (RevenueContractEntry entry : ds.contractsRaw(ym)) {
            Long root = ds.rootOf(entry.getProjectId());
            boolean counted = root != null && ownRoots.contains(root);
            boolean bookedHere = Objects.equals(entry.getBizLineId(), businessLineId);
            if (!counted && !bookedHere) {
                continue; // 与本线无关的合同
            }
            Project rootProject = root == null ? null : ds.projectsById.get(root);
            Long rootLineId = rootProject == null ? null : rootProject.getBusinessLineId();
            // 折算未税用「计入行所在线」的税率（与项目行营收口径一致）；无法归桶的用合同业务线税率
            BigDecimal divisor = ds.taxDivisor(rootLineId != null ? rootLineId : entry.getBizLineId());
            ProjectProfitDetailVO.RevenueRow row = new ProjectProfitDetailVO.RevenueRow();
            row.setContractNo(entry.getContractNo());
            row.setContractName(entry.getContractName());
            row.setCustomer(entry.getCustomer());
            row.setDeliveryDate(entry.getDeliveryDate());
            row.setReceivableAmount(entry.getReceivableAmount());
            row.setExTaxAmount(exTax(entry.getReceivableAmount(), divisor));
            row.setContractBizLineId(entry.getBizLineId());
            row.setContractBizLineName(lineNames.get(entry.getBizLineId()));
            row.setRootProjectId(root);
            row.setRootProjectName(rootProject == null ? null : rootProject.getName());
            row.setRootLineId(rootLineId);
            row.setRootLineName(lineNames.get(rootLineId));
            row.setCounted(counted);
            if (counted) {
                oaSum = oaSum.add(row.getExTaxAmount());
            }
            rows.add(row);
        }
        rows.sort(Comparator.comparing(ProjectProfitDetailVO.RevenueRow::getDeliveryDate,
                        Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(ProjectProfitDetailVO.RevenueRow::getContractNo,
                        Comparator.nullsLast(Comparator.naturalOrder())));
        BigDecimal allocated = sumAllocation(ds, ym, businessLineId, "revenue");
        vo.setRevenueRows(rows);
        vo.setOaDeliveredExTax(oaSum);
        vo.setRevenueAllocated(allocated);
        vo.setRevenueGap(mirror == null ? null : nz(mirror.revenue).subtract(oaSum).subtract(allocated));
        vo.setReasons(revenueReasons(ds, ym, line, mirror, rows, oaSum, allocated));
        return vo;
    }

    /** 工时/人工成本差额明细：镜像 total_hours/labor_cost_1 vs 工时系统成本分析逐条 */
    public ProjectProfitDetailVO laborDetail(String yearMonth, Long businessLineId) {
        String ym = validateDetailParams(yearMonth, businessLineId);
        BusinessLine line = businessLineMapper.selectById(businessLineId);
        Dataset ds = loadDataset(Integer.parseInt(ym.substring(0, 4)));

        ProjectProfitDetailVO vo = detailHead(ym, line, "labor");
        MirrorAcc mirror = ds.mirror(ym, businessLineId);
        vo.setMirrorHours(mirror == null ? null : nz(mirror.totalHours));
        vo.setMirrorLaborCost(mirror == null ? null : nz(mirror.laborCost1));

        List<ProjectProfitDetailVO.LaborRow> rows = new ArrayList<>();
        for (RevenueCostEntry entry : ds.costs(ym, businessLineId)) {
            ProjectProfitDetailVO.LaborRow row = new ProjectProfitDetailVO.LaborRow();
            row.setWorkType(entry.getWorkType());
            row.setSalesKind(entry.getSalesKind());
            row.setProjectNameRaw(entry.getProjectNameRaw());
            row.setProjectId(entry.getProjectId());
            if (entry.getProjectId() == null) {
                row.setRootProjectName(isSales(entry.getWorkType()) ? "销售" : NAME_LINE_OTHER);
            } else {
                Long root = ds.rootOf(entry.getProjectId());
                Project rootProject = root == null ? null : ds.projectsById.get(root);
                row.setRootProjectName(rootProject == null ? "未匹配项目" : rootProject.getName());
            }
            row.setEmployeeCount(entry.getEmployeeCount());
            row.setHours(nz(entry.getHours()));
            row.setCostAmount(nz(entry.getCostAmount()));
            rows.add(row);
        }
        rows.sort(Comparator.comparing(ProjectProfitDetailVO.LaborRow::getWorkType,
                        Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(ProjectProfitDetailVO.LaborRow::getRootProjectName,
                        Comparator.nullsLast(Comparator.naturalOrder())));
        vo.setLaborRows(rows);
        vo.setHoursAllocated(sumAllocation(ds, ym, businessLineId, "hours"));
        vo.setCostAllocated(sumAllocation(ds, ym, businessLineId, "cost"));
        vo.setReasons(laborReasons(ym, businessLineId, mirror, rows, vo.getHoursAllocated(), vo.getCostAllocated()));
        return vo;
    }

    private String validateDetailParams(String yearMonth, Long businessLineId) {
        if (!StringUtils.hasText(yearMonth) || !YM_PATTERN.matcher(yearMonth.trim()).matches()) {
            throw new IllegalArgumentException("月份格式必须是 YYYY-MM");
        }
        if (businessLineId == null) {
            throw new IllegalArgumentException("业务线不能为空");
        }
        if (businessLineMapper.selectById(businessLineId) == null) {
            throw new IllegalArgumentException("业务线不存在");
        }
        return yearMonth.trim();
    }

    private ProjectProfitDetailVO detailHead(String yearMonth, BusinessLine line, String type) {
        ProjectProfitDetailVO vo = new ProjectProfitDetailVO();
        vo.setYearMonth(yearMonth);
        vo.setBusinessLineId(line.getId());
        vo.setBusinessLineName(line.getName());
        vo.setType(type);
        return vo;
    }

    /** 本线全部目标某列的手动分配合计 */
    private BigDecimal sumAllocation(Dataset ds, String yearMonth, Long lineId, String costType) {
        return ds.allocationsOfLine(yearMonth, lineId).values().stream()
                .map(byType -> byType.get(costType))
                .filter(Objects::nonNull)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private ProjectProfitDetailVO.Reason reason(String costType, String level, String text) {
        ProjectProfitDetailVO.Reason reason = new ProjectProfitDetailVO.Reason();
        reason.setCostType(costType);
        reason.setLevel(level);
        reason.setText(text);
        return reason;
    }

    private String money(BigDecimal value) {
        return value == null ? "0" : value.setScale(2, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
    }

    private String hoursText(BigDecimal value) {
        return value == null ? "0" : value.stripTrailingZeros().toPlainString();
    }

    /** 某线当月营收差额（与报表差额行同口径：镜像 − OA已交付未税 − 手动分配）；无镜像返回 null */
    private BigDecimal revenueResidualOf(Dataset ds, String yearMonth, BusinessLine line) {
        MirrorAcc mirror = ds.mirror(yearMonth, line.getId());
        if (mirror == null) {
            return null;
        }
        BigDecimal oa = BigDecimal.ZERO;
        for (Project root : ds.rootProjects(line.getId())) {
            oa = oa.add(exTax(ds.contractInclTax(yearMonth, root.getId()), ds.taxDivisor(line.getId())));
        }
        return nz(mirror.revenue).subtract(oa)
                .subtract(sumAllocation(ds, yearMonth, line.getId(), "revenue"));
    }

    /** 营收差额原因诊断：税率口径 / OA 漏录 / 未计入线索 / 跨线互斥 */
    private List<ProjectProfitDetailVO.Reason> revenueReasons(Dataset ds, String yearMonth, BusinessLine line,
                                                              MirrorAcc mirror,
                                                              List<ProjectProfitDetailVO.RevenueRow> rows,
                                                              BigDecimal oaExTaxSum, BigDecimal allocated) {
        List<ProjectProfitDetailVO.Reason> reasons = new ArrayList<>();
        if (mirror == null) {
            reasons.add(reason("revenue", "warning",
                    "本月无财报镜像数据：营收差额以镜像为基准，请先用右上角「同步月度数据」拉取该月业务线利润镜像"));
            return reasons;
        }
        BigDecimal mirrorRevenue = nz(mirror.revenue);
        BigDecimal gap = mirrorRevenue.subtract(oaExTaxSum).subtract(allocated);
        BigDecimal oaIncl = rows.stream()
                .filter(row -> Boolean.TRUE.equals(row.getCounted()))
                .map(row -> nz(row.getReceivableAmount()))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal targetRevenue = mirrorRevenue.subtract(allocated);
        BigDecimal lineRate = line.getTaxRate() == null ? BigDecimal.ZERO : line.getTaxRate();
        if (oaIncl.signum() > 0 && targetRevenue.signum() > 0) {
            // 隐含税率 = OA含税 ÷ 财报侧 − 1：与配置税率不一致说明是换算口径问题而非真实差额
            BigDecimal implied = oaIncl.divide(targetRevenue, 6, RoundingMode.HALF_UP)
                    .subtract(BigDecimal.ONE).multiply(BigDecimal.valueOf(100));
            if (implied.subtract(lineRate).abs().compareTo(new BigDecimal("0.3")) > 0) {
                if (implied.subtract(BigDecimal.valueOf(6)).abs().compareTo(new BigDecimal("0.2")) <= 0) {
                    BigDecimal oaAt6 = oaIncl.divide(new BigDecimal("1.06"), 2, RoundingMode.HALF_UP);
                    BigDecimal gapAt6 = mirrorRevenue.subtract(oaAt6).subtract(allocated);
                    reasons.add(reason("revenue", "warning",
                            "税率口径差异：本线税率配置 " + hoursText(lineRate) + "%，财报实际按约 6% 换算。"
                                    + "按 6% 重算后差额 = " + money(gapAt6) + " 元（当前 " + money(gap) + " 元）"
                                    + (gapAt6.abs().compareTo(BigDecimal.ONE) < 0
                                            ? "，仅为换算尾差，可忽略" : "，剩余部分为真实差额，见其他原因")));
                } else {
                    reasons.add(reason("revenue", "warning",
                            "按 OA 含税与财报未税推算的隐含税率为 " + money(implied)
                                    + "%（非常规税率）——不是单纯税率问题，请结合下方合同明细逐笔排查"));
                }
            }
        }
        if (oaIncl.signum() == 0 && targetRevenue.signum() != 0) {
            reasons.add(reason("revenue", "warning",
                    "本月财报有营收，但 OA 没有任何已交付合同记录——可能合同漏录、未录交付日期或交付月份错位"));
        }
        List<ProjectProfitDetailVO.RevenueRow> uncounted = rows.stream()
                .filter(row -> !Boolean.TRUE.equals(row.getCounted())).toList();
        if (!uncounted.isEmpty()) {
            BigDecimal clueSum = uncounted.stream()
                    .map(row -> nz(row.getExTaxAmount()))
                    .reduce(BigDecimal.ZERO, BigDecimal::add);
            reasons.add(reason("revenue", "info",
                    uncounted.size() + " 笔 OA 合同（未税合计 " + money(clueSum)
                            + " 元）记入本线但项目归属别线或无法归桶，未计入项目行（见下表橙色行），是差额来源线索"));
        }
        // 跨线互斥检测：其他业务线同月营收差额与本线互为相反数 → 疑似财报记错线
        for (BusinessLine other : ds.managedLines) {
            if (other.getId().equals(line.getId())) {
                continue;
            }
            BigDecimal otherResidual = revenueResidualOf(ds, yearMonth, other);
            if (otherResidual == null || otherResidual.signum() == 0 || gap.signum() == 0) {
                continue;
            }
            BigDecimal tolerance = gap.abs().multiply(new BigDecimal("0.01")).max(BigDecimal.ONE);
            if (gap.add(otherResidual).abs().compareTo(tolerance) <= 0) {
                reasons.add(reason("revenue", "info",
                        "疑似跨线记账：「" + other.getName() + "」同月营收差额 " + money(otherResidual)
                                + " 元与本线互为相反数——可在「分配」抽屉中跨线调整（云鹿Saas/定制互通）"));
            }
        }
        if (gap.abs().compareTo(new BigDecimal("0.01")) < 0) {
            reasons.add(reason("revenue", "success", "营收差额为 0：镜像与明细已对齐"));
        }
        return reasons;
    }

    /** 工时/成本差额原因诊断：未匹配项目 / pending 未确认 / 明细与镜像差异 */
    private List<ProjectProfitDetailVO.Reason> laborReasons(String yearMonth, Long businessLineId,
                                                            MirrorAcc mirror,
                                                            List<ProjectProfitDetailVO.LaborRow> rows,
                                                            BigDecimal hoursAllocated, BigDecimal costAllocated) {
        List<ProjectProfitDetailVO.Reason> reasons = new ArrayList<>();
        if (mirror == null) {
            reasons.add(reason("hours", "warning",
                    "本月无财报镜像数据：工时/成本差额以镜像为基准，请先用右上角「同步月度数据」拉取该月业务线利润镜像"));
            return reasons;
        }
        BigDecimal detailHours = rows.stream().map(row -> nz(row.getHours()))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal detailCost = rows.stream().map(row -> nz(row.getCostAmount()))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal gapHours = nz(mirror.totalHours).subtract(detailHours).subtract(nz(hoursAllocated));
        BigDecimal gapCost = nz(mirror.laborCost1).subtract(detailCost).subtract(nz(costAllocated));

        List<ProjectProfitDetailVO.LaborRow> unmatched = rows.stream()
                .filter(row -> row.getProjectId() != null && "未匹配项目".equals(row.getRootProjectName()))
                .toList();
        if (!unmatched.isEmpty()) {
            BigDecimal unmatchedHours = unmatched.stream().map(row -> nz(row.getHours()))
                    .reduce(BigDecimal.ZERO, BigDecimal::add);
            BigDecimal unmatchedCost = unmatched.stream().map(row -> nz(row.getCostAmount()))
                    .reduce(BigDecimal.ZERO, BigDecimal::add);
            reasons.add(reason("hours", "warning",
                    unmatched.size() + " 条成本记录的项目未匹配到本系统项目（合计 " + hoursText(unmatchedHours)
                            + " 人月 / " + money(unmatchedCost) + " 元），未进项目行、全部落入差额"
                            + "——请先在项目管理中建立/维护项目映射"));
        }
        Long pending = costEntryMapper.selectCount(new LambdaQueryWrapper<RevenueCostEntry>()
                .eq(RevenueCostEntry::getYearMonth, yearMonth)
                .eq(RevenueCostEntry::getBusinessLineId, businessLineId)
                .eq(RevenueCostEntry::getPending, 1));
        if (pending != null && pending > 0) {
            reasons.add(reason("hours", "info",
                    "另有 " + pending + " 条工时成本记录处于 pending（工时系统未确认），未计入明细合计"));
        }
        if (gapHours.abs().compareTo(new BigDecimal("0.0001")) < 0
                && gapCost.abs().compareTo(new BigDecimal("0.01")) < 0) {
            reasons.add(reason("hours", "success", "工时与成本明细已对齐镜像，无差额"));
        } else {
            reasons.add(reason("hours", "info",
                    "明细与镜像差异 = 工时 " + hoursText(gapHours) + " 人月 / 成本 " + money(gapCost)
                            + " 元：常见于财报口径含未入工时系统的成本（如外包直接计入）、项目映射差异或销售工时归类不同，"
                            + "可在「分配」抽屉摊到具体项目/销售行"));
        }
        return reasons;
    }

    // ==================== 成本手动分配 ====================

    public List<ProjectProfitAllocation> listAllocations(String yearMonth, Long businessLineId) {
        return allocationMapper.selectList(new LambdaQueryWrapper<ProjectProfitAllocation>()
                .eq(StringUtils.hasText(yearMonth), ProjectProfitAllocation::getYearMonth, yearMonth)
                .eq(businessLineId != null, ProjectProfitAllocation::getBusinessLineId, businessLineId)
                .orderByAsc(ProjectProfitAllocation::getProjectId)
                .orderByAsc(ProjectProfitAllocation::getCostType));
    }

    /** 按 (year_month, target_type, project_id, cost_type) 唯一键 upsert：存在则 update amount/note，不存在 insert */
    @Transactional(rollbackFor = Exception.class)
    public List<ProjectProfitAllocation> saveAllocations(ProjectProfitAllocationBatchRequest request) {
        if (request == null || !StringUtils.hasText(request.getYearMonth())
                || !YM_PATTERN.matcher(request.getYearMonth().trim()).matches()) {
            throw new IllegalArgumentException("月份格式必须是 YYYY-MM");
        }
        if (request.getBusinessLineId() == null) {
            throw new IllegalArgumentException("业务线不能为空");
        }
        BusinessLine line = businessLineMapper.selectById(request.getBusinessLineId());
        if (line == null) {
            throw new IllegalArgumentException("业务线不存在");
        }
        if (request.getTargets() == null || request.getTargets().isEmpty()) {
            throw new IllegalArgumentException("分配目标不能为空");
        }
        String mode = modeOf(line);
        // 可分配的业务线域：full 线（云鹿Saas/定制）之间允许互相跨线分配；aggregate/simple 仅本线
        List<BusinessLine> managedLines = businessLineMapper.selectList(new LambdaQueryWrapper<BusinessLine>()
                .eq(BusinessLine::getStatus, 1)
                .isNotNull(BusinessLine::getKpiReportGroup));
        Map<Long, BusinessLine> linesById = managedLines.stream()
                .collect(Collectors.toMap(BusinessLine::getId, l -> l, (a, b) -> a));
        Set<Long> allowedLineIds = MODE_FULL.equals(mode)
                ? managedLines.stream()
                        .filter(l -> MODE_FULL.equals(modeOf(l)))
                        .map(BusinessLine::getId)
                        .collect(Collectors.toSet())
                : Set.of(line.getId());
        String yearMonth = request.getYearMonth().trim();

        // 1) 全量校验前置：任意 target 或 item 非法时零写库
        for (ProjectProfitAllocationBatchRequest.Target target : request.getTargets()) {
            long targetLineId = target == null || target.getBusinessLineId() == null
                    ? request.getBusinessLineId() : target.getBusinessLineId();
            BusinessLine targetLine = linesById.get(targetLineId);
            validateTarget(target, targetLine, targetLineId, allowedLineIds, mode);
            for (ProjectProfitAllocationBatchRequest.Item item : target.getItems()) {
                if (item == null || !ALLOCATABLE_FIELDS.contains(item.getCostType())) {
                    throw new IllegalArgumentException("非法分配列: " + (item == null ? null : item.getCostType()));
                }
                if (item.getAmount() == null) {
                    throw new IllegalArgumentException("分配数量不能为空");
                }
            }
        }

        // 2) 批量查出当月允许业务线已有分摊记录，内存映射避免 N+1 查库
        List<ProjectProfitAllocation> existingRows = allocationMapper.selectList(
                new LambdaQueryWrapper<ProjectProfitAllocation>()
                        .eq(ProjectProfitAllocation::getYearMonth, yearMonth)
                        .in(ProjectProfitAllocation::getBusinessLineId, allowedLineIds));
        Map<String, ProjectProfitAllocation> existingByKey = new HashMap<>();
        if (existingRows != null) {
            for (ProjectProfitAllocation row : existingRows) {
                String rowTargetType = StringUtils.hasText(row.getTargetType())
                        ? row.getTargetType().trim() : TARGET_PROJECT;
                long rowProjectId = row.getProjectId() == null ? 0L : row.getProjectId();
                existingByKey.putIfAbsent(
                        allocationKey(row.getBusinessLineId(), rowTargetType, rowProjectId, row.getCostType()),
                        row);
            }
        }

        List<ProjectProfitAllocation> saved = new ArrayList<>();
        for (ProjectProfitAllocationBatchRequest.Target target : request.getTargets()) {
            long targetLineId = target.getBusinessLineId() == null
                    ? request.getBusinessLineId() : target.getBusinessLineId();
            String targetType = target.getTargetType().trim();
            long projectId = target.getProjectId() == null ? 0L : target.getProjectId();
            for (ProjectProfitAllocationBatchRequest.Item item : target.getItems()) {
                String key = allocationKey(targetLineId, targetType, projectId, item.getCostType());
                ProjectProfitAllocation existing = existingByKey.get(key);
                if (existing != null) {
                    existing.setAmount(item.getAmount());
                    existing.setNote(item.getNote());
                    allocationMapper.updateById(existing);
                    saved.add(existing);
                } else {
                    ProjectProfitAllocation created = new ProjectProfitAllocation();
                    created.setYearMonth(yearMonth);
                    created.setBusinessLineId(targetLineId);
                    created.setTargetType(targetType);
                    created.setProjectId(projectId);
                    created.setCostType(item.getCostType());
                    created.setAmount(item.getAmount());
                    created.setNote(item.getNote());
                    allocationMapper.insert(created);
                    existingByKey.put(key, created);
                    saved.add(created);
                }
            }
        }
        return saved;
    }

    private static String allocationKey(Long businessLineId, String targetType, long projectId, String costType) {
        return businessLineId + ":" + targetType + ":" + projectId + ":" + costType;
    }

    /** 目标合法性：目标业务线必须在允许域内（full 线互跨，其余仅本线）；目标类型与目标线 revenueMode 匹配；
     *  project+projectId>0 要求目标线为 full 且项目属于目标线。
     *  目标与行对应关系：full=根项目×N+销售+业务线；aggregate=项目集(project:0)+销售；simple=单行(project:0) */
    private void validateTarget(ProjectProfitAllocationBatchRequest.Target target, BusinessLine targetLine,
                                long targetLineId, Set<Long> allowedLineIds, String requestMode) {
        if (target == null || !StringUtils.hasText(target.getTargetType())
                || !Set.of(TARGET_PROJECT, TARGET_SALES, TARGET_LINE_OTHER).contains(target.getTargetType().trim())) {
            throw new IllegalArgumentException("非法分配目标: " + (target == null ? null : target.getTargetType()));
        }
        if (!allowedLineIds.contains(targetLineId) || targetLine == null) {
            throw new IllegalArgumentException(MODE_FULL.equals(requestMode)
                    ? "跨线分配仅支持 full 模式业务线之间（云鹿Saas/定制）"
                    : "仅支持分配到本业务线");
        }
        String mode = modeOf(targetLine);
        Long projectId = target.getProjectId();
        switch (target.getTargetType().trim()) {
            case TARGET_PROJECT -> {
                if (projectId != null && projectId > 0) {
                    if (!MODE_FULL.equals(mode)) {
                        throw new IllegalArgumentException("aggregate/simple 模式业务线请分配到项目集/单行（projectId=0）");
                    }
                    Project project = projectMapper.selectById(projectId);
                    if (project == null) {
                        throw new IllegalArgumentException("项目不存在");
                    }
                    if (!targetLine.getId().equals(project.getBusinessLineId())) {
                        throw new IllegalArgumentException("项目不属于目标业务线");
                    }
                } else if (MODE_FULL.equals(mode)) {
                    throw new IllegalArgumentException("full 模式业务线（云鹿Saas/定制）请分配到具体项目");
                }
            }
            case TARGET_SALES -> {
                if (MODE_SIMPLE.equals(mode)) {
                    throw new IllegalArgumentException("simple 模式业务线（精准）无销售行，请分配到单行（projectId=0）");
                }
            }
            case TARGET_LINE_OTHER -> {
                if (!MODE_FULL.equals(mode)) {
                    throw new IllegalArgumentException("仅 full 模式业务线（云鹿Saas/定制）有「其他事项」行");
                }
            }
            default -> { /* 上面已校验 */ }
        }
        if (target.getItems() == null || target.getItems().isEmpty()) {
            throw new IllegalArgumentException("分配明细不能为空");
        }
    }

    public void deleteAllocation(Long id) {
        allocationMapper.deleteById(id);
    }

    // ==================== 数据加载 ====================

    private Dataset loadDataset(int year) {
        Dataset ds = new Dataset();
        // 与 BusinessLineProfitService.queryYear 同一过滤：status=1 且配置 KPI 报表分组，保证两页业务线集合一致
        ds.managedLines = businessLineMapper.selectList(new LambdaQueryWrapper<BusinessLine>()
                .eq(BusinessLine::getStatus, 1)
                .isNotNull(BusinessLine::getKpiReportGroup)
                .orderByAsc(BusinessLine::getId));
        if (ds.managedLines.isEmpty()) {
            return ds;
        }
        Set<Long> managedIds = ds.managedLines.stream().map(BusinessLine::getId).collect(Collectors.toSet());

        // 镜像行：可能多条工时系统业务线映射到同一本系统业务线，按 (月, 业务线) 求和
        List<BizLineProfitReport> mirrorRows = reportMapper.selectList(new LambdaQueryWrapper<BizLineProfitReport>()
                .likeRight(BizLineProfitReport::getYearMonth, year + "-")
                .in(BizLineProfitReport::getBusinessLineId, managedIds));
        for (BizLineProfitReport row : mirrorRows) {
            ds.mirror.computeIfAbsent(row.getYearMonth(), k -> new HashMap<>())
                    .computeIfAbsent(row.getBusinessLineId(), k -> new MirrorAcc())
                    .add(row);
            if (row.getSyncedAt() != null && (ds.lastSyncedAt == null || row.getSyncedAt().isAfter(ds.lastSyncedAt))) {
                ds.lastSyncedAt = row.getSyncedAt();
            }
        }
        ds.availableMonths = new ArrayList<>(new TreeSet<>(ds.mirror.keySet()));

        if (!ds.availableMonths.isEmpty()) {
            for (RevenueCostEntry entry : costEntryMapper.selectList(new LambdaQueryWrapper<RevenueCostEntry>()
                    .in(RevenueCostEntry::getYearMonth, ds.availableMonths)
                    .in(RevenueCostEntry::getBusinessLineId, managedIds)
                    .eq(RevenueCostEntry::getPending, 0))) {
                ds.costs.computeIfAbsent(entry.getYearMonth(), k -> new HashMap<>())
                        .computeIfAbsent(entry.getBusinessLineId(), k -> new ArrayList<>())
                        .add(entry);
            }
            for (ProjectProfitAllocation allocation : allocationMapper.selectList(
                    new LambdaQueryWrapper<ProjectProfitAllocation>()
                            .in(ProjectProfitAllocation::getYearMonth, ds.availableMonths))) {
                // 键 = 月 × 业务线 × 目标（targetType:projectId，非项目目标 projectId=0）：
                // 必须带 business_line_id——project:0/sales:0 这类目标键跨业务线相同，不带会互相串线
                String targetKey = (StringUtils.hasText(allocation.getTargetType())
                        ? allocation.getTargetType() : TARGET_PROJECT)
                        + ":" + (allocation.getProjectId() == null ? 0L : allocation.getProjectId());
                ds.allocations.computeIfAbsent(allocation.getYearMonth(), k -> new HashMap<>())
                        .computeIfAbsent(allocation.getBusinessLineId(), k -> new HashMap<>())
                        .computeIfAbsent(targetKey, k -> new HashMap<>())
                        .merge(allocation.getCostType(), nz(allocation.getAmount()), BigDecimal::add);
            }
        }

        // 项目与别名归并（与营收侧 rootIdOf / 别名口径一致）
        ds.projectsById = projectMapper.selectList(null).stream()
                .filter(p -> managedIds.contains(p.getBusinessLineId()))
                .collect(Collectors.toMap(Project::getId, p -> p, (a, b) -> a));
        ds.aliasToRoot = aliasMap(ds.projectsById);
        for (BusinessLine line : ds.managedLines) {
            List<Project> roots = ds.projectsById.values().stream()
                    .filter(p -> Objects.equals(p.getBusinessLineId(), line.getId()) && p.getParentId() == null)
                    .filter(p -> !ds.aliasToRoot.containsKey(p.getId()))
                    .sorted(Comparator.comparing(Project::getId))
                    .toList();
            ds.rootProjects.put(line.getId(), roots);
            BigDecimal rate = line.getTaxRate() == null ? BigDecimal.ZERO : line.getTaxRate();
            ds.taxDivisor.put(line.getId(),
                    BigDecimal.ONE.add(rate.divide(new BigDecimal("100"), 6, RoundingMode.HALF_UP)));
        }

        // OA 合同已交付金额（含税）：delivery_date 落在年内且不超过今天，归并到根项目按月累计
        LocalDate today = LocalDate.now();
        for (RevenueContractEntry entry : contractEntryMapper.selectList(new LambdaQueryWrapper<RevenueContractEntry>()
                .eq(RevenueContractEntry::getPending, 0)
                .in(RevenueContractEntry::getBizLineId, managedIds)
                .isNotNull(RevenueContractEntry::getDeliveryDate)
                .ge(RevenueContractEntry::getDeliveryDate, LocalDate.of(year, 1, 1))
                .lt(RevenueContractEntry::getDeliveryDate, LocalDate.of(year + 1, 1, 1)))) {
            if (entry.getReceivableAmount() == null || entry.getDeliveryDate().isAfter(today)) {
                continue;
            }
            // 原始行保留（含无法归桶的），供营收差额明细下钻
            ds.contractsRaw.computeIfAbsent(entry.getDeliveryDate().format(MONTH_FMT), k -> new ArrayList<>())
                    .add(entry);
            Long root = ds.rootOf(entry.getProjectId());
            if (root == null) {
                continue; // 未指定项目/无法归桶：不进项目行，由差额行暴露
            }
            ds.contractInclTax.computeIfAbsent(entry.getDeliveryDate().format(MONTH_FMT), k -> new HashMap<>())
                    .merge(root, entry.getReceivableAmount(), BigDecimal::add);
        }

        // 待交付合同（仅当年视图）：delivery_date 为空且 service_end_date 落在当年及以前
        // （早于当月的逾期合同归并到当月）；service_end_date 为空的「未定月份」不进月份预估块。
        // 未来年份（如 2027 年服务结束）不归入今年报表。
        YearMonth current = YearMonth.now();
        if (year == current.getYear()) {
            List<RevenueContractEntry> pendings = pendingDeliveryService.forecastEntries(year, managedIds);
            ds.confirmedEntryIds = pendingDeliveryService.activeConfirmations(
                    pendings.stream().map(RevenueContractEntry::getId).toList()).keySet();
            for (RevenueContractEntry entry : pendings) {
                ds.pendingByMonth.computeIfAbsent(
                        PendingDeliveryService.effectiveMonth(entry, current), k -> new ArrayList<>()).add(entry);
            }
            ds.avgCostByLine = loadAverageCosts(managedIds, current.format(MONTH_FMT));
        }
        return ds;
    }

    /**
     * 预估成本口径：每业务线取当前月之前最近 3 个「已完结」（镜像非全零）月份的镜像均值，
     * 允许跨年（如 1 月取上年 10~12 月）；不足 3 个月按实际月数平均；一个都没有则无预估成本。
     * 仅成本字段（6 成本列 + labor_cost_1），营收/工时不估。
     */
    private Map<Long, MirrorAcc> loadAverageCosts(Set<Long> managedIds, String currentYm) {
        List<BizLineProfitReport> rows = reportMapper.selectList(new LambdaQueryWrapper<BizLineProfitReport>()
                .lt(BizLineProfitReport::getYearMonth, currentYm)
                .in(BizLineProfitReport::getBusinessLineId, managedIds));
        // 聚合成 (月, 线) 镜像（同一本系统线可能对应多条工时系统线行）
        Map<String, Map<Long, MirrorAcc>> byMonthLine = new HashMap<>();
        for (BizLineProfitReport row : rows) {
            byMonthLine.computeIfAbsent(row.getYearMonth(), k -> new HashMap<>())
                    .computeIfAbsent(row.getBusinessLineId(), k -> new MirrorAcc())
                    .add(row);
        }
        List<String> monthsDesc = byMonthLine.keySet().stream()
                .sorted(Comparator.reverseOrder()).toList();
        Map<Long, MirrorAcc> result = new HashMap<>();
        for (Long lineId : managedIds) {
            List<MirrorAcc> latest = new ArrayList<>();
            for (String month : monthsDesc) {
                MirrorAcc acc = byMonthLine.get(month).get(lineId);
                if (acc == null || acc.allZero()) {
                    continue;
                }
                latest.add(acc);
                if (latest.size() == 3) {
                    break;
                }
            }
            if (!latest.isEmpty()) {
                result.put(lineId, MirrorAcc.average(latest));
            }
        }
        return result;
    }

    private List<ProjectProfitReportVO.LineOption> buildLineOptions(Dataset ds) {
        List<ProjectProfitReportVO.LineOption> options = new ArrayList<>();
        for (BusinessLine line : ds.managedLines) {
            ProjectProfitReportVO.LineOption option = new ProjectProfitReportVO.LineOption();
            option.setBusinessLineId(line.getId());
            option.setBusinessLineName(line.getName());
            List<ProjectProfitReportVO.ProjectOption> projects = new ArrayList<>();
            if (MODE_FULL.equals(modeOf(line))) {
                for (Project root : ds.rootProjects(line.getId())) {
                    ProjectProfitReportVO.ProjectOption p = new ProjectProfitReportVO.ProjectOption();
                    p.setProjectId(root.getId());
                    p.setProjectName(root.getName());
                    projects.add(p);
                }
            }
            option.setProjects(projects);
            options.add(option);
        }
        return options;
    }

    // ==================== 行计算小工具 ====================

    private ProjectProfitReportVO.Row newRow(String rowType, String category, Long projectId,
                                             String projectName, boolean editable) {
        ProjectProfitReportVO.Row row = new ProjectProfitReportVO.Row();
        row.setRowType(rowType);
        row.setCategory(category);
        row.setProjectId(projectId);
        row.setProjectName(projectName);
        row.setEditable(editable);
        row.setRevenue(BigDecimal.ZERO);
        row.setSmsCost(BigDecimal.ZERO);
        row.setDirectCost(BigDecimal.ZERO);
        row.setPlatformFee(BigDecimal.ZERO);
        row.setCompensation(BigDecimal.ZERO);
        row.setOutsourcing(BigDecimal.ZERO);
        row.setSoftwareGift(BigDecimal.ZERO);
        row.setHours(BigDecimal.ZERO);
        row.setCost(BigDecimal.ZERO);
        return row;
    }

    private ProjectProfitReportVO.Row salesRow(BigDecimal hours, BigDecimal cost) {
        ProjectProfitReportVO.Row row = newRow(ROW_SALES, "销售", null, "销售", false);
        row.setHours(hours);
        row.setCost(cost);
        finalizeRow(row);
        return row;
    }

    /** 合计行：整行取镜像值（hours ← total_hours，cost ← labor_cost_1），毛利/率按公式重算 */
    private ProjectProfitReportVO.Row mirrorTotal(MirrorAcc mirror) {
        ProjectProfitReportVO.Row total = newRow(ROW_TOTAL, null, null, "合计", false);
        total.setRevenue(nz(mirror.revenue));
        total.setSmsCost(nz(mirror.smsCost));
        total.setDirectCost(nz(mirror.directCost));
        total.setPlatformFee(nz(mirror.platformFee));
        total.setCompensation(nz(mirror.compensation));
        total.setOutsourcing(nz(mirror.outsourcing));
        total.setSoftwareGift(nz(mirror.softwareGift));
        total.setHours(nz(mirror.totalHours));
        total.setCost(nz(mirror.laborCost1));
        finalizeRow(total);
        return total;
    }

    /** aggregate/simple 行：营收与 6 成本列继承镜像线级值（工时/成本仍来自明细） */
    private void applyMirror(ProjectProfitReportVO.Row row, MirrorAcc mirror) {
        row.setRevenue(nz(mirror.revenue));
        row.setSmsCost(nz(mirror.smsCost));
        row.setDirectCost(nz(mirror.directCost));
        row.setPlatformFee(nz(mirror.platformFee));
        row.setCompensation(nz(mirror.compensation));
        row.setOutsourcing(nz(mirror.outsourcing));
        row.setSoftwareGift(nz(mirror.softwareGift));
    }

    private void applyAllocations(ProjectProfitReportVO.Row row, Map<String, BigDecimal> byType) {
        byType.forEach((costType, amount) -> {
            switch (costType) {
                case "revenue" -> row.setRevenue(row.getRevenue().add(amount));
                case "sms" -> row.setSmsCost(row.getSmsCost().add(amount));
                case "direct" -> row.setDirectCost(row.getDirectCost().add(amount));
                case "platform_fee" -> row.setPlatformFee(row.getPlatformFee().add(amount));
                case "compensation" -> row.setCompensation(row.getCompensation().add(amount));
                case "outsourcing" -> row.setOutsourcing(row.getOutsourcing().add(amount));
                case "software_gift" -> row.setSoftwareGift(row.getSoftwareGift().add(amount));
                case "hours" -> row.setHours(row.getHours().add(amount));
                case "cost" -> row.setCost(row.getCost().add(amount));
                default -> { /* ALLOCATABLE_FIELDS 之外忽略 */ }
            }
        });
    }

    private void addLabor(ProjectProfitReportVO.Row row, RevenueCostEntry entry) {
        row.setHours(row.getHours().add(nz(entry.getHours())));
        row.setCost(row.getCost().add(nz(entry.getCostAmount())));
    }

    /** 考核毛利 = 营收 − 6 成本列 − 人工成本；率 = 毛利/营收×100（营收为 0 → null） */
    private void finalizeRow(ProjectProfitReportVO.Row row) {
        BigDecimal gross = nz(row.getRevenue())
                .subtract(nz(row.getSmsCost()))
                .subtract(nz(row.getDirectCost()))
                .subtract(nz(row.getPlatformFee()))
                .subtract(nz(row.getCompensation()))
                .subtract(nz(row.getOutsourcing()))
                .subtract(nz(row.getSoftwareGift()))
                .subtract(nz(row.getCost()));
        row.setGrossProfit(gross);
        row.setGrossProfitRate(rate(gross, row.getRevenue()));
    }

    private void mergeRow(Map<String, ProjectProfitReportVO.Row> merged, ProjectProfitReportVO.Row row) {
        String key = row.getRowType() + ":" + (row.getProjectId() == null ? row.getProjectName() : row.getProjectId());
        merged.computeIfAbsent(key, k -> newRow(row.getRowType(), row.getCategory(), row.getProjectId(),
                row.getProjectName(), Boolean.TRUE.equals(row.getEditable())));
        ProjectProfitReportVO.Row acc = merged.get(key);
        acc.setRevenue(acc.getRevenue().add(nz(row.getRevenue())));
        acc.setSmsCost(acc.getSmsCost().add(nz(row.getSmsCost())));
        acc.setDirectCost(acc.getDirectCost().add(nz(row.getDirectCost())));
        acc.setPlatformFee(acc.getPlatformFee().add(nz(row.getPlatformFee())));
        acc.setCompensation(acc.getCompensation().add(nz(row.getCompensation())));
        acc.setOutsourcing(acc.getOutsourcing().add(nz(row.getOutsourcing())));
        acc.setSoftwareGift(acc.getSoftwareGift().add(nz(row.getSoftwareGift())));
        acc.setHours(acc.getHours().add(nz(row.getHours())));
        acc.setCost(acc.getCost().add(nz(row.getCost())));
    }

    private void addInto(ProjectProfitReportVO.Row acc, ProjectProfitReportVO.Row row) {
        acc.setRevenue(acc.getRevenue().add(nz(row.getRevenue())));
        acc.setUnconfirmedRevenue(nz(acc.getUnconfirmedRevenue()).add(nz(row.getUnconfirmedRevenue())));
        acc.setSmsCost(acc.getSmsCost().add(nz(row.getSmsCost())));
        acc.setDirectCost(acc.getDirectCost().add(nz(row.getDirectCost())));
        acc.setPlatformFee(acc.getPlatformFee().add(nz(row.getPlatformFee())));
        acc.setCompensation(acc.getCompensation().add(nz(row.getCompensation())));
        acc.setOutsourcing(acc.getOutsourcing().add(nz(row.getOutsourcing())));
        acc.setSoftwareGift(acc.getSoftwareGift().add(nz(row.getSoftwareGift())));
        acc.setHours(acc.getHours().add(nz(row.getHours())));
        acc.setCost(acc.getCost().add(nz(row.getCost())));
    }

    /** acc -= row（数值列） */
    private void subtract(ProjectProfitReportVO.Row acc, ProjectProfitReportVO.Row row) {
        acc.setRevenue(acc.getRevenue().subtract(nz(row.getRevenue())));
        acc.setUnconfirmedRevenue(nz(acc.getUnconfirmedRevenue()).subtract(nz(row.getUnconfirmedRevenue())));
        acc.setSmsCost(acc.getSmsCost().subtract(nz(row.getSmsCost())));
        acc.setDirectCost(acc.getDirectCost().subtract(nz(row.getDirectCost())));
        acc.setPlatformFee(acc.getPlatformFee().subtract(nz(row.getPlatformFee())));
        acc.setCompensation(acc.getCompensation().subtract(nz(row.getCompensation())));
        acc.setOutsourcing(acc.getOutsourcing().subtract(nz(row.getOutsourcing())));
        acc.setSoftwareGift(acc.getSoftwareGift().subtract(nz(row.getSoftwareGift())));
        acc.setHours(acc.getHours().subtract(nz(row.getHours())));
        acc.setCost(acc.getCost().subtract(nz(row.getCost())));
    }

    /** 含税 → 未税：÷(1+taxRate/100)，保留 2 位 HALF_UP（与营收侧 excludeTax 换算口径一致） */
    private BigDecimal exTax(BigDecimal inclTaxAmount, BigDecimal divisor) {
        if (inclTaxAmount == null) {
            return BigDecimal.ZERO;
        }
        return inclTaxAmount.divide(divisor, 2, RoundingMode.HALF_UP);
    }

    private BigDecimal rate(BigDecimal part, BigDecimal total) {
        if (part == null || total == null || total.compareTo(BigDecimal.ZERO) == 0) {
            return null;
        }
        return part.multiply(BigDecimal.valueOf(100)).divide(total, 2, RoundingMode.HALF_UP);
    }

    private static BigDecimal nz(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    private boolean isSales(String workType) {
        return "sales".equals(workType);
    }

    private String modeOf(BusinessLine line) {
        return StringUtils.hasText(line.getRevenueMode()) ? line.getRevenueMode() : MODE_FULL;
    }

    private List<String> normalizePeriods(List<String> periods) {
        if (periods == null || periods.isEmpty()) {
            return List.of();
        }
        Set<String> requested = periods.stream()
                .filter(Objects::nonNull)
                .map(p -> p.trim().toUpperCase())
                .collect(Collectors.toSet());
        return PERIOD_ORDER.stream().filter(requested::contains).toList();
    }

    private List<String> periodMonths(int year, String period) {
        int from = "H2".equals(period) ? 7 : 1;
        int to = "H1".equals(period) ? 6 : 12;
        List<String> months = new ArrayList<>();
        for (int m = from; m <= to; m++) {
            months.add(String.format("%d-%02d", year, m));
        }
        return months;
    }

    /** 沿 parentId 走到根项目（与营收侧 rootIdOf 同口径） */
    private Long rootIdOf(Long projectId, Map<Long, Project> projectsById) {
        Project project = projectsById.get(projectId);
        while (project != null && project.getParentId() != null) {
            project = projectsById.get(project.getParentId());
        }
        return project == null ? null : project.getId();
    }

    /** 别名源项目 → 同业务线目标主项目（与营收侧别名口径一致） */
    private Map<Long, Long> aliasMap(Map<Long, Project> projectsById) {
        Map<Long, Long> aliasToRoot = new HashMap<>();
        PROJECT_ALIASES.forEach((sourceName, targetName) -> {
            List<Project> sources = projectsById.values().stream()
                    .filter(p -> sourceName.equals(p.getName())).toList();
            for (Project source : sources) {
                projectsById.values().stream()
                        .filter(p -> targetName.equals(p.getName())
                                && Objects.equals(p.getBusinessLineId(), source.getBusinessLineId()))
                        .findFirst()
                        .ifPresent(target -> aliasToRoot.put(source.getId(), target.getId()));
            }
        });
        return aliasToRoot;
    }

    // ==================== 内部结构 ====================

    private static final class Filters {
        static final Filters NONE = new Filters(Set.of(), Set.of(), Set.of());
        final Set<Long> businessLineIds;
        final Set<String> categories;
        final Set<Long> projectIds;

        Filters(Set<Long> businessLineIds, Set<String> categories, Set<Long> projectIds) {
            this.businessLineIds = businessLineIds;
            this.categories = categories;
            this.projectIds = projectIds;
        }
    }

    /** 镜像累计器：同 (月, 本系统业务线) 多条工时系统行求和 */
    private static final class MirrorAcc {
        BigDecimal revenue, smsCost, directCost, platformFee, compensation, outsourcing, softwareGift;
        BigDecimal totalHours, laborCost1;

        void add(BizLineProfitReport row) {
            revenue = plus(revenue, row.getRevenue());
            smsCost = plus(smsCost, row.getSmsCost());
            directCost = plus(directCost, row.getDirectCost());
            platformFee = plus(platformFee, row.getPlatformFee());
            compensation = plus(compensation, row.getCompensation());
            outsourcing = plus(outsourcing, row.getOutsourcing());
            softwareGift = plus(softwareGift, row.getSoftwareGift());
            totalHours = plus(totalHours, row.getTotalHours());
            laborCost1 = plus(laborCost1, row.getLaborCost1());
        }

        void add(MirrorAcc other) {
            revenue = plus(revenue, other.revenue);
            smsCost = plus(smsCost, other.smsCost);
            directCost = plus(directCost, other.directCost);
            platformFee = plus(platformFee, other.platformFee);
            compensation = plus(compensation, other.compensation);
            outsourcing = plus(outsourcing, other.outsourcing);
            softwareGift = plus(softwareGift, other.softwareGift);
            totalHours = plus(totalHours, other.totalHours);
            laborCost1 = plus(laborCost1, other.laborCost1);
        }

        private BigDecimal plus(BigDecimal a, BigDecimal b) {
            if (a == null) return b;
            if (b == null) return a;
            return a.add(b);
        }

        /** 全部指标为 0/null（工时系统未出报月份的全零占位行） */
        boolean allZero() {
            return List.of(nz(revenue), nz(smsCost), nz(directCost), nz(platformFee), nz(compensation),
                    nz(outsourcing), nz(softwareGift), nz(totalHours), nz(laborCost1)).stream()
                    .allMatch(v -> v.signum() == 0);
        }

        /** 成本字段均值（6 成本列 + labor_cost_1，scale=2）；营收/工时不参与预估 */
        static MirrorAcc average(List<MirrorAcc> accs) {
            MirrorAcc sum = new MirrorAcc();
            for (MirrorAcc acc : accs) {
                sum.smsCost = sum.plus(sum.smsCost, acc.smsCost);
                sum.directCost = sum.plus(sum.directCost, acc.directCost);
                sum.platformFee = sum.plus(sum.platformFee, acc.platformFee);
                sum.compensation = sum.plus(sum.compensation, acc.compensation);
                sum.outsourcing = sum.plus(sum.outsourcing, acc.outsourcing);
                sum.softwareGift = sum.plus(sum.softwareGift, acc.softwareGift);
                sum.laborCost1 = sum.plus(sum.laborCost1, acc.laborCost1);
            }
            BigDecimal n = BigDecimal.valueOf(accs.size());
            MirrorAcc avg = new MirrorAcc();
            avg.smsCost = divide(sum.smsCost, n);
            avg.directCost = divide(sum.directCost, n);
            avg.platformFee = divide(sum.platformFee, n);
            avg.compensation = divide(sum.compensation, n);
            avg.outsourcing = divide(sum.outsourcing, n);
            avg.softwareGift = divide(sum.softwareGift, n);
            avg.laborCost1 = divide(sum.laborCost1, n);
            return avg;
        }

        private static BigDecimal divide(BigDecimal value, BigDecimal n) {
            return value == null ? null : value.divide(n, 2, RoundingMode.HALF_UP);
        }
    }

    private final class Dataset {
        List<BusinessLine> managedLines = List.of();
        /** 月 → 业务线ID → 镜像累计 */
        Map<String, Map<Long, MirrorAcc>> mirror = new HashMap<>();
        List<String> availableMonths = List.of();
        LocalDateTime lastSyncedAt;
        /** 月 → 业务线ID → 成本明细行 */
        Map<String, Map<Long, List<RevenueCostEntry>>> costs = new HashMap<>();
        /** 月 → 根项目ID → OA 已交付含税金额 */
        Map<String, Map<Long, BigDecimal>> contractInclTax = new HashMap<>();
        /** 月 → OA 已交付合同原始行（含无法归桶的，供差额明细下钻） */
        Map<String, List<RevenueContractEntry>> contractsRaw = new HashMap<>();
        /** 月 → 待交付合同（delivery_date 为空，按服务结束月归月，逾期并入当月；仅当年视图加载） */
        Map<String, List<RevenueContractEntry>> pendingByMonth = new HashMap<>();
        /** 已确认待交付的合同明细ID（revoked_at IS NULL） */
        Set<Long> confirmedEntryIds = Set.of();
        /** 业务线ID → 近 3 个已完结月份成本均值（预估成本口径） */
        Map<Long, MirrorAcc> avgCostByLine = Map.of();
        /** 月 → 业务线ID → 目标键（targetType:projectId） → (列 → 数量) */
        Map<String, Map<Long, Map<String, Map<String, BigDecimal>>>> allocations = new HashMap<>();
        Map<Long, Project> projectsById = Map.of();
        Map<Long, Long> aliasToRoot = Map.of();
        /** 业务线ID → 根项目（别名源已排除，按 ID 升序） */
        Map<Long, List<Project>> rootProjects = new HashMap<>();
        Map<Long, BigDecimal> taxDivisor = new HashMap<>();


        MirrorAcc mirror(String yearMonth, Long lineId) {
            return mirror.getOrDefault(yearMonth, Map.of()).get(lineId);
        }

        List<RevenueCostEntry> costs(String yearMonth, Long lineId) {
            return costs.getOrDefault(yearMonth, Map.of()).getOrDefault(lineId, List.of());
        }

        BigDecimal contractInclTax(String yearMonth, Long rootProjectId) {
            return contractInclTax.getOrDefault(yearMonth, Map.of()).get(rootProjectId);
        }

        Map<String, BigDecimal> allocations(String yearMonth, Long lineId, String targetType, Long projectId) {
            return allocations.getOrDefault(yearMonth, Map.of()).getOrDefault(lineId, Map.of())
                    .getOrDefault(targetType + ":" + (projectId == null ? 0L : projectId), Map.of());
        }

        /** 月 × 业务线 → 全部目标的分配（目标键 → 列 → 数量） */
        Map<String, Map<String, BigDecimal>> allocationsOfLine(String yearMonth, Long lineId) {
            return allocations.getOrDefault(yearMonth, Map.of()).getOrDefault(lineId, Map.of());
        }

        List<RevenueContractEntry> contractsRaw(String yearMonth) {
            return contractsRaw.getOrDefault(yearMonth, List.of());
        }

        List<RevenueContractEntry> pendingByMonth(String yearMonth) {
            return pendingByMonth.getOrDefault(yearMonth, List.of());
        }

        List<Project> rootProjects(Long lineId) {
            return rootProjects.getOrDefault(lineId, List.of());
        }

        BigDecimal taxDivisor(Long lineId) {
            return taxDivisor.getOrDefault(lineId, BigDecimal.ONE);
        }

        /** 归并到根项目（含别名归并）；项目缺失/不属 managed 线返回 null */
        Long rootOf(Long projectId) {
            if (projectId == null) {
                return null;
            }
            Long root = rootIdOf(projectId, projectsById);
            return root == null ? null : aliasToRoot.getOrDefault(root, root);
        }
    }
}
