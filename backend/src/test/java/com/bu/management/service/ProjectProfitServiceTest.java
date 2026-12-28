package com.bu.management.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.bu.management.dto.ProjectProfitAllocationBatchRequest;
import com.bu.management.entity.BizLineProfitReport;
import com.bu.management.entity.BusinessLine;
import com.bu.management.entity.Project;
import com.bu.management.entity.ProjectProfitAllocation;
import com.bu.management.entity.RevenueContractEntry;
import com.bu.management.entity.RevenueCostEntry;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 项目利润表组装口径：镜像驱动月份轴、full/aggregate/simple 行模式、含税→未税换算、
 * 差额行、H1 聚合、过滤、分配 upsert 校验、月度一键同步编排。
 */
@ExtendWith(MockitoExtension.class)
class ProjectProfitServiceTest {

    @Mock
    private BizLineProfitReportMapper reportMapper;
    @Mock
    private BusinessLineMapper businessLineMapper;
    @Mock
    private RevenueCostEntryMapper costEntryMapper;
    @Mock
    private RevenueContractEntryMapper contractEntryMapper;
    @Mock
    private ProjectProfitAllocationMapper allocationMapper;
    @Mock
    private ProjectMapper projectMapper;
    @Mock
    private WorktimeMonthlySyncService worktimeMonthlySyncService;
    @Mock
    private BusinessLineProfitService businessLineProfitService;
    @Mock
    private RevenueMonthCloseMapper monthCloseMapper;
    @Mock
    private PendingDeliveryService pendingDeliveryService;

    private ProjectProfitService service;

    private BusinessLine saas;      // full，税率 6%
    private BusinessLine member;    // aggregate，税率 6%
    private BusinessLine precise;   // simple，税率 6%
    private Project royal;          // id=100 根
    private Project royalPms;       // id=101 子（父=100）
    private Project aoyou;          // id=200 根
    private Project kabrita;        // id=201 根，别名源（佳贝艾特→澳优）

    @BeforeEach
    void setUp() {
        service = new ProjectProfitService(reportMapper, businessLineMapper, costEntryMapper,
                contractEntryMapper, allocationMapper, projectMapper,
                worktimeMonthlySyncService, businessLineProfitService, monthCloseMapper,
                pendingDeliveryService);
        // 默认无待交付合同；需要预估块的用例自行覆盖
        lenient().when(pendingDeliveryService.forecastEntries(anyInt(), any())).thenReturn(List.of());
        lenient().when(pendingDeliveryService.activeConfirmations(any())).thenReturn(java.util.Map.of());
        saas = line(1L, "全域-全渠道-全域云鹿Saas", "full", "6");
        member = line(2L, "全域-全渠道-会员通", "aggregate", "6");
        precise = line(3L, "全域-全渠道-全域私域精准", "simple", "6");
        royal = project(100L, 1L, null, "皇家");
        royalPms = project(101L, 1L, 100L, "皇家/PMS");
        aoyou = project(200L, 1L, null, "澳优");
        kabrita = project(201L, 1L, null, "佳贝艾特");
    }

    private BusinessLine line(Long id, String name, String mode, String taxRate) {
        BusinessLine line = new BusinessLine();
        line.setId(id);
        line.setName(name);
        line.setStatus(1);
        line.setRevenueMode(mode);
        line.setKpiReportGroup("分组" + id);
        line.setTaxRate(new BigDecimal(taxRate));
        return line;
    }

    private Project project(Long id, Long lineId, Long parentId, String name) {
        Project project = new Project();
        project.setId(id);
        project.setBusinessLineId(lineId);
        project.setParentId(parentId);
        project.setName(name);
        return project;
    }

    private BizLineProfitReport mirror(String month, Long lineId, String revenue, String hours, String laborCost) {
        BizLineProfitReport row = new BizLineProfitReport();
        row.setYearMonth(month);
        row.setBusinessLineId(lineId);
        row.setRevenue(revenue == null ? null : new BigDecimal(revenue));
        row.setTotalHours(hours == null ? null : new BigDecimal(hours));
        row.setLaborCost1(laborCost == null ? null : new BigDecimal(laborCost));
        return row;
    }

    private RevenueCostEntry cost(String month, Long lineId, String workType, Long projectId,
                                  String hours, String costAmount) {
        RevenueCostEntry entry = new RevenueCostEntry();
        entry.setYearMonth(month);
        entry.setBusinessLineId(lineId);
        entry.setWorkType(workType);
        entry.setProjectId(projectId);
        entry.setHours(new BigDecimal(hours));
        entry.setCostAmount(new BigDecimal(costAmount));
        entry.setPending(0);
        return entry;
    }

    private RevenueContractEntry contract(Long lineId, Long projectId, String receivable, String deliveryDate) {
        RevenueContractEntry entry = new RevenueContractEntry();
        entry.setBizLineId(lineId);
        entry.setProjectId(projectId);
        entry.setReceivableAmount(new BigDecimal(receivable));
        entry.setDeliveryDate(LocalDate.parse(deliveryDate));
        entry.setPending(0);
        return entry;
    }

    private ProjectProfitAllocation allocation(String month, Long lineId, Long projectId,
                                               String costType, String amount) {
        return allocation(month, lineId, "project", projectId, costType, amount);
    }

    private ProjectProfitAllocation allocation(String month, Long lineId, String targetType, Long projectId,
                                               String costType, String amount) {
        ProjectProfitAllocation allocation = new ProjectProfitAllocation();
        allocation.setYearMonth(month);
        allocation.setBusinessLineId(lineId);
        allocation.setTargetType(targetType);
        allocation.setProjectId(projectId);
        allocation.setCostType(costType);
        allocation.setAmount(new BigDecimal(amount));
        return allocation;
    }

    /** 主数据集：2026-01/02 两月，三条业务线 */
    private void stubFullDataset() {
        stubFullDataset(List.of(
                cost("2026-01", 1L, "project", 101L, "2", "300"),   // 子项目 → 皇家
                cost("2026-01", 1L, "project", 201L, "1", "100"),   // 佳贝艾特 → 澳优
                cost("2026-01", 1L, "sales", null, "0.5", "50"),
                cost("2026-01", 1L, "project", null, "0.3", "30"),  // 无项目工时 → 其他事项
                cost("2026-02", 1L, "project", 100L, "1", "100"),
                cost("2026-01", 2L, "project", null, "5", "290"),
                cost("2026-01", 2L, "sales", null, "0.2", "10"),
                cost("2026-01", 3L, "project", 301L, "1.5", "80"),
                cost("2026-01", 3L, "sales", null, "0.5", "20")));
    }

    private void stubFullDataset(List<RevenueCostEntry> costRows) {
        when(businessLineMapper.selectList(any())).thenReturn(List.of(saas, member, precise));
        BizLineProfitReport saasJan = mirror("2026-01", 1L, "1060", "10", "800");
        saasJan.setSmsCost(new BigDecimal("10"));
        saasJan.setDirectCost(new BigDecimal("20"));
        saasJan.setPlatformFee(new BigDecimal("5"));
        saasJan.setOutsourcing(new BigDecimal("30"));
        when(reportMapper.selectList(any())).thenReturn(List.of(
                saasJan,
                mirror("2026-01", 2L, "2000", "5", "300"),
                mirror("2026-01", 3L, "500", "2", "100"),
                mirror("2026-02", 1L, "1060", "4", "200")));
        when(costEntryMapper.selectList(any())).thenReturn(costRows);
        when(allocationMapper.selectList(any())).thenReturn(List.of(
                allocation("2026-01", 1L, 100L, "direct", "20"),
                allocation("2026-01", 1L, 100L, "outsourcing", "30")));
        when(projectMapper.selectList(any())).thenReturn(List.of(royal, royalPms, aoyou, kabrita));
        when(contractEntryMapper.selectList(any())).thenReturn(List.of(
                contract(1L, 101L, "636", "2026-01-15"),   // ÷1.06 → 600
                contract(1L, 201L, "424", "2026-01-20"),   // ÷1.06 → 400（佳贝艾特归澳优）
                contract(1L, 100L, "212", "2026-02-10"))); // ÷1.06 → 200
    }

    private ProjectProfitReportVO.Line lineOf(ProjectProfitReportVO.Block block, Long lineId) {
        return block.getLines().stream()
                .filter(l -> l.getBusinessLineId().equals(lineId)).findFirst().orElseThrow();
    }

    private ProjectProfitReportVO.Row rowOf(ProjectProfitReportVO.Line line, String rowType, String projectName) {
        return line.getRows().stream()
                .filter(r -> r.getRowType().equals(rowType)
                        && (projectName == null || projectName.equals(r.getProjectName())))
                .findFirst().orElseThrow();
    }

    // ==================== 月份轴 ====================

    @Test
    @DisplayName("月份轴只来自镜像：成本明细有数据但镜像缺失的月份不出块")
    void monthAxisDrivenByMirror() {
        // 含一条镜像未覆盖月份（2026-03）的成本行
        stubFullDataset(List.of(
                cost("2026-01", 1L, "project", 101L, "2", "300"),
                cost("2026-01", 1L, "project", 201L, "1", "100"),
                cost("2026-01", 1L, "sales", null, "0.5", "50"),
                cost("2026-01", 1L, "project", null, "0.3", "30"),
                cost("2026-02", 1L, "project", 100L, "1", "100"),
                cost("2026-03", 1L, "project", 100L, "9", "999"),   // 镜像无 2026-03
                cost("2026-01", 2L, "project", null, "5", "290"),
                cost("2026-01", 2L, "sales", null, "0.2", "10"),
                cost("2026-01", 3L, "project", 301L, "1.5", "80"),
                cost("2026-01", 3L, "sales", null, "0.5", "20")));

        ProjectProfitReportVO vo = service.query(2026, null, null, null, null, null);

        // 镜像月份 + 当年未出报的当前月（完整项目/销售结构）。镜像缺失的 2026-03 不出块。
        java.util.List<String> expected = new java.util.ArrayList<>(java.util.List.of("2026-01", "2026-02"));
        YearMonth now = YearMonth.now();
        if (now.getYear() == 2026) {
            expected.add(now.format(DateTimeFormatter.ofPattern("yyyy-MM")));
        }
        assertThat(vo.getAvailableMonths()).containsExactlyElementsOf(expected);
        assertThat(vo.getBlocks()).extracting(ProjectProfitReportVO.Block::getKey)
                .containsExactlyElementsOf(expected);
        assertThat(vo.getBlocks()).extracting(ProjectProfitReportVO.Block::getKey).doesNotContain("2026-03");
    }

    // ==================== full 线组装 ====================

    @Test
    @DisplayName("full 线：子项目工时归并根项目、别名（佳贝艾特→澳优）合并、合同含税÷1.06、销售/其他事项行拆分")
    void fullLineAssembly() {
        stubFullDataset();

        ProjectProfitReportVO vo = service.query(2026, List.of(1), null, null, null, null);

        assertThat(vo.getBlocks()).hasSize(1);
        ProjectProfitReportVO.Line line = lineOf(vo.getBlocks().get(0), 1L);

        ProjectProfitReportVO.Row royalRow = rowOf(line, "PROJECT", "皇家");
        assertThat(royalRow.getHours()).isEqualByComparingTo("2");      // 子项目 101 归并
        assertThat(royalRow.getCost()).isEqualByComparingTo("300");
        assertThat(royalRow.getRevenue()).isEqualByComparingTo("600.00"); // 636 含税 ÷1.06
        assertThat(royalRow.getDirectCost()).isEqualByComparingTo("20");  // 手动分配
        assertThat(royalRow.getOutsourcing()).isEqualByComparingTo("30");
        assertThat(royalRow.getEditable()).isTrue();
        assertThat(royalRow.getGrossProfit()).isEqualByComparingTo("250"); // 600−20−30−300
        assertThat(royalRow.getGrossProfitRate()).isEqualByComparingTo("41.67");

        ProjectProfitReportVO.Row aoyouRow = rowOf(line, "PROJECT", "澳优");
        assertThat(aoyouRow.getHours()).isEqualByComparingTo("1");       // 佳贝艾特(201) 归并
        assertThat(aoyouRow.getCost()).isEqualByComparingTo("100");
        assertThat(aoyouRow.getRevenue()).isEqualByComparingTo("400.00");
        // 佳贝艾特不单独成行
        assertThat(line.getRows().stream()
                .filter(r -> "PROJECT".equals(r.getRowType()))
                .map(ProjectProfitReportVO.Row::getProjectName))
                .containsExactly("皇家", "澳优");

        ProjectProfitReportVO.Row sales = rowOf(line, "SALES", null);
        assertThat(sales.getCategory()).isEqualTo("销售");
        assertThat(sales.getProjectName()).isEqualTo("销售");
        assertThat(sales.getHours()).isEqualByComparingTo("0.5");
        assertThat(sales.getCost()).isEqualByComparingTo("50");
        assertThat(sales.getRevenue()).isEqualByComparingTo("0");
        assertThat(sales.getGrossProfitRate()).isNull();                 // 营收 0 → 率 null

        ProjectProfitReportVO.Row lineOther = rowOf(line, "LINE_OTHER", null);
        assertThat(lineOther.getProjectName()).isEqualTo("其他事项");
        assertThat(lineOther.getHours()).isEqualByComparingTo("0.3");    // project_id 为空的 project 行
        assertThat(lineOther.getCost()).isEqualByComparingTo("30");

        // 合计行 = 镜像值
        ProjectProfitReportVO.Row total = line.getTotal();
        assertThat(total.getRevenue()).isEqualByComparingTo("1060");
        assertThat(total.getSmsCost()).isEqualByComparingTo("10");
        assertThat(total.getDirectCost()).isEqualByComparingTo("20");
        assertThat(total.getPlatformFee()).isEqualByComparingTo("5");
        assertThat(total.getOutsourcing()).isEqualByComparingTo("30");
        assertThat(total.getHours()).isEqualByComparingTo("10");
        assertThat(total.getCost()).isEqualByComparingTo("800");
        assertThat(total.getGrossProfit()).isEqualByComparingTo("195");  // 1060−10−20−5−30−800
        assertThat(total.getGrossProfitRate()).isEqualByComparingTo("18.40");

        // 差额行 = 合计 − Σ明细
        ProjectProfitReportVO.Row residual = line.getResidual();
        assertThat(residual.getRevenue()).isEqualByComparingTo("60");    // 1060−600−400
        assertThat(residual.getSmsCost()).isEqualByComparingTo("10");    // 未分配
        assertThat(residual.getDirectCost()).isEqualByComparingTo("0");  // 20 已分配
        assertThat(residual.getPlatformFee()).isEqualByComparingTo("5");
        assertThat(residual.getOutsourcing()).isEqualByComparingTo("0");
        assertThat(residual.getHours()).isEqualByComparingTo("6.2");     // 10−2−1−0.5−0.3
        assertThat(residual.getCost()).isEqualByComparingTo("320");      // 800−300−100−50−30
    }

    @Test
    @DisplayName("aggregate 线：项目集行继承镜像营收与 6 成本列，销售行单列，无其他事项行")
    void aggregateLineAssembly() {
        stubFullDataset();

        ProjectProfitReportVO.Line line = lineOf(
                service.query(2026, List.of(1), null, null, null, null).getBlocks().get(0), 2L);

        ProjectProfitReportVO.Row agg = rowOf(line, "PROJECT", "项目集");
        assertThat(agg.getProjectId()).isNull();
        assertThat(agg.getEditable()).isFalse();
        assertThat(agg.getRevenue()).isEqualByComparingTo("2000");       // 镜像线级值
        assertThat(agg.getHours()).isEqualByComparingTo("5");            // 含 project_id 空
        assertThat(agg.getCost()).isEqualByComparingTo("290");
        assertThat(agg.getGrossProfit()).isEqualByComparingTo("1710");

        ProjectProfitReportVO.Row sales = rowOf(line, "SALES", null);
        assertThat(sales.getHours()).isEqualByComparingTo("0.2");
        assertThat(sales.getCost()).isEqualByComparingTo("10");

        assertThat(line.getRows().stream().filter(r -> "LINE_OTHER".equals(r.getRowType()))).isEmpty();
        assertThat(line.getTotal().getGrossProfit()).isEqualByComparingTo("1700"); // 2000−300
        assertThat(line.getResidual().getRevenue()).isEqualByComparingTo("0");
        assertThat(line.getResidual().getCost()).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("simple 线：单行合并 project+sales 工时成本，营收取镜像")
    void simpleLineAssembly() {
        stubFullDataset();

        ProjectProfitReportVO.Line line = lineOf(
                service.query(2026, List.of(1), null, null, null, null).getBlocks().get(0), 3L);

        assertThat(line.getRows()).hasSize(1);
        ProjectProfitReportVO.Row row = line.getRows().get(0);
        assertThat(row.getProjectName()).isEqualTo("全域-全渠道-全域私域精准");
        assertThat(row.getRevenue()).isEqualByComparingTo("500");
        assertThat(row.getHours()).isEqualByComparingTo("2");            // 1.5+0.5
        assertThat(row.getCost()).isEqualByComparingTo("100");           // 80+20
        assertThat(row.getGrossProfit()).isEqualByComparingTo("400");
        assertThat(line.getResidual().getRevenue()).isEqualByComparingTo("0");
        assertThat(line.getResidual().getHours()).isEqualByComparingTo("0");
        assertThat(line.getResidual().getCost()).isEqualByComparingTo("0");
    }

    // ==================== 差额行 / 公式 ====================

    @Test
    @DisplayName("差额行 = 合计 − Σ明细：镜像 1000、项目行 600、销售行 0 → 差额 400")
    void residualRow() {
        BusinessLine line = line(9L, "测试Saas", "full", "0");
        when(businessLineMapper.selectList(any())).thenReturn(List.of(line));
        when(reportMapper.selectList(any())).thenReturn(List.of(mirror("2026-01", 9L, "1000", "5", "800")));
        when(costEntryMapper.selectList(any())).thenReturn(List.of(
                cost("2026-01", 9L, "project", 900L, "5", "800")));
        when(allocationMapper.selectList(any())).thenReturn(List.of());
        when(projectMapper.selectList(any())).thenReturn(List.of(project(900L, 9L, null, "项目A")));
        when(contractEntryMapper.selectList(any())).thenReturn(List.of(
                contract(9L, 900L, "600", "2026-01-15"))); // 税率 0 → 未税 600

        ProjectProfitReportVO.Line out = lineOf(
                service.query(2026, null, null, null, null, null).getBlocks().get(0), 9L);

        assertThat(out.getResidual().getRevenue()).isEqualByComparingTo("400");
        assertThat(out.getResidual().getCost()).isEqualByComparingTo("0");
        assertThat(out.getResidual().getHours()).isEqualByComparingTo("0");
        // 行公式：grossProfit = revenue − 各成本列 − cost
        assertThat(out.getRows().get(0).getGrossProfit()).isEqualByComparingTo("-200"); // 600−800
    }

    // ==================== H1 聚合 ====================

    @Test
    @DisplayName("H1 聚合：跨月求和且率重算；H2 无数据块省略")
    void h1Aggregation() {
        stubFullDataset();

        ProjectProfitReportVO vo = service.query(2026, null, List.of("H1"), null, null, null);

        assertThat(vo.getBlocks()).hasSize(1);
        ProjectProfitReportVO.Block block = vo.getBlocks().get(0);
        assertThat(block.getKey()).isEqualTo("H1");
        assertThat(block.getLabel()).isEqualTo("H1");
        ProjectProfitReportVO.Line line = lineOf(block, 1L);
        ProjectProfitReportVO.Row royalRow = rowOf(line, "PROJECT", "皇家");
        assertThat(royalRow.getHours()).isEqualByComparingTo("3");       // 2+1
        assertThat(royalRow.getCost()).isEqualByComparingTo("400");      // 300+100
        assertThat(royalRow.getRevenue()).isEqualByComparingTo("800.00"); // 600+200
        assertThat(royalRow.getGrossProfit()).isEqualByComparingTo("350"); // 800−20−30−400
        assertThat(royalRow.getGrossProfitRate()).isEqualByComparingTo("43.75"); // 率重算
        // 合计 = 镜像跨月求和
        assertThat(line.getTotal().getRevenue()).isEqualByComparingTo("2120");
        assertThat(line.getTotal().getCost()).isEqualByComparingTo("1000");
        assertThat(line.getTotal().getGrossProfit()).isEqualByComparingTo("1055");
        assertThat(line.getTotal().getGrossProfitRate()).isEqualByComparingTo("49.76");

        // H2 与 availableMonths 无交集 → 块省略
        ProjectProfitReportVO h2 = service.query(2026, null, List.of("H2"), null, null, null);
        assertThat(h2.getBlocks()).isEmpty();
    }

    // ==================== 块级汇总行（跨业务线） ====================

    @Test
    @DisplayName("月度块汇总行 = Σ 各业务线合计（镜像求和），毛利/率按公式重算")
    void monthBlockSummary() {
        stubFullDataset();

        ProjectProfitReportVO vo = service.query(2026, List.of(1), null, null, null, null);

        ProjectProfitReportVO.Row summary = vo.getBlocks().get(0).getSummary();
        assertThat(summary.getRowType()).isEqualTo("SUMMARY");
        assertThat(summary.getProjectName()).isEqualTo("汇总");
        assertThat(summary.getEditable()).isFalse();
        assertThat(summary.getRevenue()).isEqualByComparingTo("3560");     // 1060+2000+500
        assertThat(summary.getSmsCost()).isEqualByComparingTo("10");
        assertThat(summary.getDirectCost()).isEqualByComparingTo("20");
        assertThat(summary.getPlatformFee()).isEqualByComparingTo("5");
        assertThat(summary.getOutsourcing()).isEqualByComparingTo("30");
        assertThat(summary.getHours()).isEqualByComparingTo("17");         // 10+5+2
        assertThat(summary.getCost()).isEqualByComparingTo("1200");        // 800+300+100
        assertThat(summary.getGrossProfit()).isEqualByComparingTo("2295"); // 3560−10−20−5−30−1200
        assertThat(summary.getGrossProfitRate()).isEqualByComparingTo("64.47"); // 率重算非加和
    }

    @Test
    @DisplayName("H1 块汇总行 = 各业务线镜像跨月求和后再跨线求和")
    void periodBlockSummary() {
        stubFullDataset();

        ProjectProfitReportVO vo = service.query(2026, null, List.of("H1"), null, null, null);

        ProjectProfitReportVO.Row summary = vo.getBlocks().get(0).getSummary();
        assertThat(summary.getRevenue()).isEqualByComparingTo("4620");     // 2120+2000+500
        assertThat(summary.getHours()).isEqualByComparingTo("21");         // 14+5+2
        assertThat(summary.getCost()).isEqualByComparingTo("1400");        // 1000+300+100
        assertThat(summary.getGrossProfit()).isEqualByComparingTo("3155"); // 4620−10−20−5−30−1400
        assertThat(summary.getGrossProfitRate()).isEqualByComparingTo("68.29");
    }

    @Test
    @DisplayName("汇总行随业务线过滤联动：只汇总返回的业务线；过滤后无业务线则为 null")
    void summaryFollowsLineFilter() {
        stubFullDataset();

        ProjectProfitReportVO onlySaas = service.query(2026, List.of(1), null, List.of(1L), null, null);
        ProjectProfitReportVO.Row summary = onlySaas.getBlocks().get(0).getSummary();
        assertThat(summary.getRevenue()).isEqualByComparingTo("1060");     // 仅 saas 合计
        assertThat(summary.getCost()).isEqualByComparingTo("800");

        ProjectProfitReportVO none = service.query(2026, List.of(1), null, List.of(999L), null, null);
        assertThat(none.getBlocks().get(0).getLines()).isEmpty();
        assertThat(none.getBlocks().get(0).getSummary()).isNull();
    }

    // ==================== 过滤 ====================

    @Test
    @DisplayName("projectIds 仅过滤 PROJECT 行的显示；差额为固定口径（合计 − Σ全部明细行），不随筛选变化")
    void projectIdsFilter() {
        stubFullDataset();

        ProjectProfitReportVO vo = service.query(2026, List.of(1), null, null, null, List.of(100L));

        ProjectProfitReportVO.Line line = lineOf(vo.getBlocks().get(0), 1L);
        assertThat(line.getRows().stream().filter(r -> "PROJECT".equals(r.getRowType())))
                .hasSize(1)
                .allMatch(r -> r.getProjectId().equals(100L));
        // 销售行保留显示
        assertThat(line.getRows().stream().filter(r -> "SALES".equals(r.getRowType()))).hasSize(1);
        // 差额不随筛选重算：恒为 1060−600−400=60（被过滤的澳优 400 不会变成差额）
        assertThat(line.getResidual().getRevenue()).isEqualByComparingTo("60");
        // 其他业务线不受 projectIds 影响
        assertThat(lineOf(vo.getBlocks().get(0), 2L).getRows()).isNotEmpty();
    }

    @Test
    @DisplayName("categories=项目：仅显示项目行；差额保持固定口径不变")
    void categoriesFilter() {
        stubFullDataset();

        ProjectProfitReportVO vo = service.query(2026, List.of(1), null, null, List.of("项目"), null);

        ProjectProfitReportVO.Line line = lineOf(vo.getBlocks().get(0), 1L);
        assertThat(line.getRows()).allMatch(r -> "PROJECT".equals(r.getRowType()));
        // 差额固定口径：800−300−100−50−30=320（被过滤的销售/业务线行不会变成差额）
        assertThat(line.getResidual().getCost()).isEqualByComparingTo("320");
    }

    @Test
    @DisplayName("lineOptions 在全部 managed 线上构建：full 线含根项目（别名源除外），其余为空")
    void lineOptionsUnfiltered() {
        stubFullDataset();

        ProjectProfitReportVO vo = service.query(2026, List.of(1), null, List.of(1L), null, null);

        assertThat(vo.getLineOptions()).hasSize(3);
        ProjectProfitReportVO.LineOption saasOption = vo.getLineOptions().get(0);
        assertThat(saasOption.getBusinessLineId()).isEqualTo(1L);
        assertThat(saasOption.getProjects())
                .extracting(ProjectProfitReportVO.ProjectOption::getProjectName)
                .containsExactly("皇家", "澳优");
        assertThat(vo.getLineOptions().get(1).getProjects()).isEmpty();
    }

    // ==================== 全列分配（差额消除） ====================

    @Test
    @DisplayName("revenue 分配：差额营收分配到项目行后归零（差额所有项为 0 → 前端自动隐藏差额行）")
    void revenueAllocationEliminatesResidual() {
        BusinessLine line = line(9L, "测试Saas", "full", "0");
        when(businessLineMapper.selectList(any())).thenReturn(List.of(line));
        when(reportMapper.selectList(any())).thenReturn(List.of(mirror("2026-01", 9L, "1000", "5", "800")));
        when(costEntryMapper.selectList(any())).thenReturn(List.of(
                cost("2026-01", 9L, "project", 900L, "5", "800")));
        when(allocationMapper.selectList(any())).thenReturn(List.of(
                allocation("2026-01", 9L, 900L, "revenue", "400")));
        when(projectMapper.selectList(any())).thenReturn(List.of(project(900L, 9L, null, "项目A")));
        when(contractEntryMapper.selectList(any())).thenReturn(List.of(
                contract(9L, 900L, "600", "2026-01-15")));

        ProjectProfitReportVO.Line out = lineOf(
                service.query(2026, null, null, null, null, null).getBlocks().get(0), 9L);

        assertThat(out.getRows().get(0).getRevenue()).isEqualByComparingTo("1000"); // 600 合同 + 400 分配
        ProjectProfitReportVO.Row residual = out.getResidual();
        assertThat(residual.getRevenue()).isEqualByComparingTo("0");
        assertThat(residual.getCost()).isEqualByComparingTo("0");
        assertThat(residual.getHours()).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("hours/cost 分配到销售行：工时与人工成本差额归零")
    void salesTargetAllocationEliminatesLaborResidual() {
        BusinessLine line = line(9L, "测试Saas", "full", "0");
        when(businessLineMapper.selectList(any())).thenReturn(List.of(line));
        when(reportMapper.selectList(any())).thenReturn(List.of(mirror("2026-01", 9L, "1000", "10", "800")));
        when(costEntryMapper.selectList(any())).thenReturn(List.of(
                cost("2026-01", 9L, "project", 900L, "4", "400"),
                cost("2026-01", 9L, "sales", null, "1", "100")));
        when(allocationMapper.selectList(any())).thenReturn(List.of(
                allocation("2026-01", 9L, "sales", 0L, "hours", "5"),
                allocation("2026-01", 9L, "sales", 0L, "cost", "300")));
        when(projectMapper.selectList(any())).thenReturn(List.of(project(900L, 9L, null, "项目A")));
        when(contractEntryMapper.selectList(any())).thenReturn(List.of(
                contract(9L, 900L, "1000", "2026-01-15")));

        ProjectProfitReportVO.Line out = lineOf(
                service.query(2026, null, null, null, null, null).getBlocks().get(0), 9L);

        ProjectProfitReportVO.Row sales = rowOf(out, "SALES", null);
        assertThat(sales.getHours()).isEqualByComparingTo("6");   // 1 + 5 分配
        assertThat(sales.getCost()).isEqualByComparingTo("400");  // 100 + 300 分配
        assertThat(out.getResidual().getHours()).isEqualByComparingTo("0");
        assertThat(out.getResidual().getCost()).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("aggregate 线：负数调整分配到销售行，工时差额归零")
    void aggregateSalesNegativeAdjustment() {
        when(businessLineMapper.selectList(any())).thenReturn(List.of(member));
        when(reportMapper.selectList(any())).thenReturn(List.of(mirror("2026-01", 2L, "2000", "5", "300")));
        when(costEntryMapper.selectList(any())).thenReturn(List.of(
                cost("2026-01", 2L, "project", null, "5", "290"),
                cost("2026-01", 2L, "sales", null, "0.2", "10")));
        when(allocationMapper.selectList(any())).thenReturn(List.of(
                allocation("2026-01", 2L, "sales", 0L, "hours", "-0.2")));
        when(projectMapper.selectList(any())).thenReturn(List.of());
        when(contractEntryMapper.selectList(any())).thenReturn(List.of());

        ProjectProfitReportVO.Line out = lineOf(
                service.query(2026, null, null, null, null, null).getBlocks().get(0), 2L);

        assertThat(rowOf(out, "SALES", null).getHours()).isEqualByComparingTo("0"); // 0.2 − 0.2
        assertThat(out.getResidual().getHours()).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("分配隔离：line1 销售目标的分配不泄漏到同月其他业务线的同名目标（sales:0/project:0）")
    void allocationIsolatedPerBusinessLine() {
        stubFullDataset();
        // 覆盖 stubFullDataset 内部分配：仅 line1 销售目标 hours+5；line2/line3 同月同名目标必须不受影响
        when(allocationMapper.selectList(any())).thenReturn(List.of(
                allocation("2026-01", 1L, "sales", 0L, "hours", "5")));

        ProjectProfitReportVO vo = service.query(2026, List.of(1), null, null, null, null);

        ProjectProfitReportVO.Line saasLine = lineOf(vo.getBlocks().get(0), 1L);
        assertThat(rowOf(saasLine, "SALES", null).getHours()).isEqualByComparingTo("5.5"); // 0.5 + 5
        ProjectProfitReportVO.Line memberLine = lineOf(vo.getBlocks().get(0), 2L);
        assertThat(rowOf(memberLine, "SALES", null).getHours()).isEqualByComparingTo("0.2"); // 不泄漏
        assertThat(rowOf(memberLine, "PROJECT", "项目集").getHours()).isEqualByComparingTo("5");
        ProjectProfitReportVO.Line preciseLine = lineOf(vo.getBlocks().get(0), 3L);
        assertThat(preciseLine.getRows().get(0).getHours()).isEqualByComparingTo("2");      // 不泄漏
    }

    @Test
    @DisplayName("分配校验：full 线 projectId=0 / simple 线销售目标 / aggregate 线业务线目标均拒绝")
    void allocationTargetValidation() {
        when(businessLineMapper.selectById(1L)).thenReturn(saas);
        when(businessLineMapper.selectById(3L)).thenReturn(precise);
        when(businessLineMapper.selectById(2L)).thenReturn(member);
        when(businessLineMapper.selectList(any())).thenReturn(List.of(saas, member, precise));

        assertThatThrownBy(() -> service.saveAllocations(batchRequest(1L, "project", 0L, "cost", "100")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("具体项目");

        assertThatThrownBy(() -> service.saveAllocations(batchRequest(3L, "sales", 0L, "cost", "100")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("无销售行");

        assertThatThrownBy(() -> service.saveAllocations(batchRequest(2L, "line_other", 0L, "cost", "100")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("其他事项");
    }

    @Test
    @DisplayName("跨线分配：full 线（云鹿Saas/定制）之间允许互相分配，记录归目标线")
    void crossLineAllocationBetweenFullLines() {
        BusinessLine dingzhi = line(10L, "全域-云鹿定制", "full", "6");
        when(businessLineMapper.selectById(1L)).thenReturn(saas);
        when(businessLineMapper.selectList(any())).thenReturn(List.of(saas, dingzhi));
        when(projectMapper.selectById(1000L)).thenReturn(project(1000L, 10L, null, "定制项目X"));

        ProjectProfitAllocationBatchRequest request = batchRequest(1L, "project", 1000L, "revenue", "500");
        request.getTargets().get(0).setBusinessLineId(10L);   // 从 saas 抽屉分配到定制线项目

        service.saveAllocations(request);

        ArgumentCaptor<ProjectProfitAllocation> insertCaptor = ArgumentCaptor.forClass(ProjectProfitAllocation.class);
        verify(allocationMapper).insert(insertCaptor.capture());
        assertThat(insertCaptor.getValue().getBusinessLineId()).isEqualTo(10L);   // 记录归目标线
        assertThat(insertCaptor.getValue().getProjectId()).isEqualTo(1000L);
        assertThat(insertCaptor.getValue().getCostType()).isEqualTo("revenue");
    }

    @Test
    @DisplayName("跨线分配：aggregate/simple 线不允许跨线目标")
    void crossLineAllocationRejectedForAggregate() {
        when(businessLineMapper.selectById(2L)).thenReturn(member);
        when(businessLineMapper.selectList(any())).thenReturn(List.of(saas, member, precise));

        ProjectProfitAllocationBatchRequest request = batchRequest(2L, "project", 0L, "cost", "100");
        request.getTargets().get(0).setBusinessLineId(1L);   // 会员通抽屉跨到 saas

        assertThatThrownBy(() -> service.saveAllocations(request))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("本业务线");
    }

    // ==================== 分配 upsert 校验 ====================

    private ProjectProfitAllocationBatchRequest batchRequest(Long lineId, Long projectId,
                                                             String costType, String amount) {
        return batchRequest(lineId, "project", projectId, costType, amount);
    }

    private ProjectProfitAllocationBatchRequest batchRequest(Long lineId, String targetType, Long projectId,
                                                             String costType, String amount) {
        ProjectProfitAllocationBatchRequest request = new ProjectProfitAllocationBatchRequest();
        request.setYearMonth("2026-01");
        request.setBusinessLineId(lineId);
        ProjectProfitAllocationBatchRequest.Target target = new ProjectProfitAllocationBatchRequest.Target();
        target.setTargetType(targetType);
        target.setProjectId(projectId);
        ProjectProfitAllocationBatchRequest.Item item = new ProjectProfitAllocationBatchRequest.Item();
        item.setCostType(costType);
        item.setAmount(new BigDecimal(amount));
        target.setItems(List.of(item));
        request.setTargets(List.of(target));
        return request;
    }

    @Test
    @DisplayName("分配校验：aggregate/simple 线分配到具体项目ID拒绝")
    void allocationRejectsNonFullLine() {
        when(businessLineMapper.selectById(2L)).thenReturn(member);
        when(businessLineMapper.selectList(any())).thenReturn(List.of(saas, member, precise));

        assertThatThrownBy(() -> service.saveAllocations(batchRequest(2L, 100L, "direct", "100")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("项目集");
    }

    @Test
    @DisplayName("分配校验：项目不属于目标业务线拒绝")
    void allocationRejectsCrossLineProject() {
        when(businessLineMapper.selectById(1L)).thenReturn(saas);
        when(businessLineMapper.selectList(any())).thenReturn(List.of(saas, member, precise));
        when(projectMapper.selectById(900L)).thenReturn(project(900L, 2L, null, "别人项目"));

        assertThatThrownBy(() -> service.saveAllocations(batchRequest(1L, 900L, "direct", "100")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("不属于");
    }

    @Test
    @DisplayName("分配校验：非法 costType 拒绝")
    void allocationRejectsBadCostType() {
        when(businessLineMapper.selectById(1L)).thenReturn(saas);
        when(businessLineMapper.selectList(any())).thenReturn(List.of(saas, member, precise));
        when(projectMapper.selectById(100L)).thenReturn(royal);

        assertThatThrownBy(() -> service.saveAllocations(batchRequest(1L, 100L, "bad_type", "100")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("分配列");
    }

    @Test
    @DisplayName("分配 upsert：唯一键存在则更新，不存在则插入")
    void allocationUpsert() {
        when(businessLineMapper.selectById(1L)).thenReturn(saas);
        when(businessLineMapper.selectList(any())).thenReturn(List.of(saas, member, precise));
        when(projectMapper.selectById(100L)).thenReturn(royal);
        ProjectProfitAllocation existing = allocation("2026-01", 1L, 100L, "direct", "1");
        existing.setId(5L);
        when(allocationMapper.selectList(any())).thenReturn(List.of(existing));

        ProjectProfitAllocationBatchRequest request = batchRequest(1L, 100L, "direct", "100");
        ProjectProfitAllocationBatchRequest.Item sms = new ProjectProfitAllocationBatchRequest.Item();
        sms.setCostType("sms");
        sms.setAmount(new BigDecimal("50"));
        ProjectProfitAllocationBatchRequest.Target target = request.getTargets().get(0);
        target.setItems(List.of(target.getItems().get(0), sms));

        service.saveAllocations(request);

        ArgumentCaptor<ProjectProfitAllocation> updateCaptor = ArgumentCaptor.forClass(ProjectProfitAllocation.class);
        verify(allocationMapper).updateById(updateCaptor.capture());
        assertThat(updateCaptor.getValue().getId()).isEqualTo(5L);
        assertThat(updateCaptor.getValue().getAmount()).isEqualByComparingTo("100");
        ArgumentCaptor<ProjectProfitAllocation> insertCaptor = ArgumentCaptor.forClass(ProjectProfitAllocation.class);
        verify(allocationMapper).insert(insertCaptor.capture());
        assertThat(insertCaptor.getValue().getCostType()).isEqualTo("sms");
        assertThat(insertCaptor.getValue().getAmount()).isEqualByComparingTo("50");
    }

    @Test
    @DisplayName("分配原子校验：第 2 个目标校验失败时零写库，不执行任何 insert/update")
    void allocationRejectsSecondTargetWithoutAnyWrites() {
        when(businessLineMapper.selectById(1L)).thenReturn(saas);
        when(businessLineMapper.selectList(any())).thenReturn(List.of(saas, member, precise));
        when(projectMapper.selectById(100L)).thenReturn(royal);
        when(projectMapper.selectById(900L)).thenReturn(project(900L, 2L, null, "跨线非法项目"));

        ProjectProfitAllocationBatchRequest request = new ProjectProfitAllocationBatchRequest();
        request.setYearMonth("2026-01");
        request.setBusinessLineId(1L);

        ProjectProfitAllocationBatchRequest.Target validTarget = new ProjectProfitAllocationBatchRequest.Target();
        validTarget.setTargetType("project");
        validTarget.setProjectId(100L);
        ProjectProfitAllocationBatchRequest.Item validItem = new ProjectProfitAllocationBatchRequest.Item();
        validItem.setCostType("direct");
        validItem.setAmount(new BigDecimal("100"));
        validTarget.setItems(List.of(validItem));

        ProjectProfitAllocationBatchRequest.Target invalidTarget = new ProjectProfitAllocationBatchRequest.Target();
        invalidTarget.setTargetType("project");
        invalidTarget.setProjectId(900L);
        ProjectProfitAllocationBatchRequest.Item invalidItem = new ProjectProfitAllocationBatchRequest.Item();
        invalidItem.setCostType("direct");
        invalidItem.setAmount(new BigDecimal("200"));
        invalidTarget.setItems(List.of(invalidItem));

        request.setTargets(List.of(validTarget, invalidTarget));

        assertThatThrownBy(() -> service.saveAllocations(request))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("不属于");
        verify(allocationMapper, never()).insert(any());
        verify(allocationMapper, never()).updateById(any());
    }

    // ==================== 差额明细下钻 ====================

    @Test
    @DisplayName("营收明细：镜像 vs OA 合同逐条（计入/记到别线标记），差额 = 镜像 − 已交付 − 已分配")
    void revenueDetailAssembly() {
        BusinessLine line = line(9L, "测试Saas", "full", "0");
        when(businessLineMapper.selectById(9L)).thenReturn(line);
        when(businessLineMapper.selectList(any())).thenReturn(List.of(line));
        when(reportMapper.selectList(any())).thenReturn(List.of(mirror("2026-01", 9L, "1000", "5", "800")));
        when(costEntryMapper.selectList(any())).thenReturn(List.of());
        when(allocationMapper.selectList(any())).thenReturn(List.of(
                allocation("2026-01", 9L, 900L, "revenue", "100")));
        when(projectMapper.selectList(any())).thenReturn(List.of(project(900L, 9L, null, "项目A")));
        when(contractEntryMapper.selectList(any())).thenReturn(List.of(
                contract(9L, 900L, "600", "2026-01-15"),   // 计入本线（税率 0 → 未税 600）
                contract(9L, null, "300", "2026-01-20")));  // 记到本线但无法归桶（线索行）

        ProjectProfitDetailVO vo = service.revenueDetail("2026-01", 9L);

        assertThat(vo.getMirrorRevenue()).isEqualByComparingTo("1000");
        assertThat(vo.getOaDeliveredExTax()).isEqualByComparingTo("600");
        assertThat(vo.getRevenueAllocated()).isEqualByComparingTo("100");
        assertThat(vo.getRevenueGap()).isEqualByComparingTo("300");   // 1000−600−100
        assertThat(vo.getRevenueRows()).hasSize(2);
        ProjectProfitDetailVO.RevenueRow counted = vo.getRevenueRows().get(0);
        assertThat(counted.getCounted()).isTrue();
        assertThat(counted.getRootProjectName()).isEqualTo("项目A");
        assertThat(counted.getExTaxAmount()).isEqualByComparingTo("600");
        ProjectProfitDetailVO.RevenueRow clue = vo.getRevenueRows().get(1);
        assertThat(clue.getCounted()).isFalse();                      // 差额来源线索
        assertThat(clue.getExTaxAmount()).isEqualByComparingTo("300");
    }

    @Test
    @DisplayName("工时/成本明细：镜像 vs 成本分析逐条（根项目归并名），分配列合计")
    void laborDetailAssembly() {
        BusinessLine line = line(9L, "测试Saas", "full", "0");
        when(businessLineMapper.selectById(9L)).thenReturn(line);
        when(businessLineMapper.selectList(any())).thenReturn(List.of(line));
        when(reportMapper.selectList(any())).thenReturn(List.of(mirror("2026-01", 9L, "1000", "10", "800")));
        when(costEntryMapper.selectList(any())).thenReturn(List.of(
                cost("2026-01", 9L, "project", 900L, "4", "400"),
                cost("2026-01", 9L, "sales", null, "1", "100")));
        when(allocationMapper.selectList(any())).thenReturn(List.of(
                allocation("2026-01", 9L, "sales", 0L, "hours", "5")));
        when(projectMapper.selectList(any())).thenReturn(List.of(project(900L, 9L, null, "项目A")));
        when(contractEntryMapper.selectList(any())).thenReturn(List.of());

        ProjectProfitDetailVO vo = service.laborDetail("2026-01", 9L);

        assertThat(vo.getMirrorHours()).isEqualByComparingTo("10");
        assertThat(vo.getMirrorLaborCost()).isEqualByComparingTo("800");
        assertThat(vo.getLaborRows()).hasSize(2);
        assertThat(vo.getLaborRows().get(0).getRootProjectName()).isEqualTo("项目A");
        assertThat(vo.getLaborRows().get(1).getRootProjectName()).isEqualTo("销售");
        assertThat(vo.getHoursAllocated()).isEqualByComparingTo("5");
        assertThat(vo.getCostAllocated()).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("营收原因诊断：隐含税率 6% vs 配置 4.07% → 提示税率口径差异并重算尾差")
    void revenueDetailReasonsTaxMismatch() {
        BusinessLine line = line(9L, "测试Saas", "full", "4.07");
        when(businessLineMapper.selectById(9L)).thenReturn(line);
        when(businessLineMapper.selectList(any())).thenReturn(List.of(line));
        when(reportMapper.selectList(any())).thenReturn(List.of(mirror("2026-01", 9L, "58596", "5", "800")));
        when(costEntryMapper.selectList(any())).thenReturn(List.of());
        when(allocationMapper.selectList(any())).thenReturn(List.of());
        when(projectMapper.selectList(any())).thenReturn(List.of(project(900L, 9L, null, "逢时")));
        when(contractEntryMapper.selectList(any())).thenReturn(List.of(
                contract(9L, 900L, "62112", "2026-01-15")));

        ProjectProfitDetailVO vo = service.revenueDetail("2026-01", 9L);

        assertThat(vo.getReasons()).anySatisfy(reason -> {
            assertThat(reason.getLevel()).isEqualTo("warning");
            assertThat(reason.getText()).contains("税率口径差异").contains("6%").contains("尾差");
        });
    }

    @Test
    @DisplayName("营收原因诊断：他线差额与本线互为相反数 → 提示疑似跨线记账")
    void revenueDetailReasonsCrossLine() {
        BusinessLine lineA = line(9L, "测试定制", "full", "0");
        BusinessLine lineB = line(10L, "测试Saas", "full", "0");
        when(businessLineMapper.selectById(9L)).thenReturn(lineA);
        when(businessLineMapper.selectList(any())).thenReturn(List.of(lineA, lineB));
        when(reportMapper.selectList(any())).thenReturn(List.of(
                mirror("2026-01", 9L, "1000", "5", "800"),
                mirror("2026-01", 10L, "500", "3", "300")));
        when(costEntryMapper.selectList(any())).thenReturn(List.of());
        when(allocationMapper.selectList(any())).thenReturn(List.of());
        when(projectMapper.selectList(any())).thenReturn(List.of(
                project(900L, 9L, null, "定制项目"), project(1000L, 10L, null, "Saas项目")));
        when(contractEntryMapper.selectList(any())).thenReturn(List.of(
                contract(9L, 900L, "600", "2026-01-15"),
                contract(10L, 1000L, "900", "2026-01-16")));  // B 线 OA 超出镜像 400，与 A 的 +400 互斥

        ProjectProfitDetailVO vo = service.revenueDetail("2026-01", 9L);

        assertThat(vo.getReasons()).anySatisfy(reason -> {
            assertThat(reason.getLevel()).isEqualTo("info");
            assertThat(reason.getText()).contains("疑似跨线记账").contains("测试Saas");
        });
    }

    @Test
    @DisplayName("工时成本原因诊断：未匹配项目与 pending 未确认记录均给出提示")
    void laborDetailReasonsUnmatchedAndPending() {
        BusinessLine line = line(9L, "测试Saas", "full", "0");
        when(businessLineMapper.selectById(9L)).thenReturn(line);
        when(businessLineMapper.selectList(any())).thenReturn(List.of(line));
        when(reportMapper.selectList(any())).thenReturn(List.of(mirror("2026-01", 9L, "1000", "10", "800")));
        when(costEntryMapper.selectList(any())).thenReturn(List.of(
                cost("2026-01", 9L, "project", 900L, "4", "400"),
                cost("2026-01", 9L, "project", 999L, "2", "200")));  // 999 不在项目表 → 未匹配
        when(costEntryMapper.selectCount(any())).thenReturn(3L);
        when(allocationMapper.selectList(any())).thenReturn(List.of());
        when(projectMapper.selectList(any())).thenReturn(List.of(project(900L, 9L, null, "项目A")));
        when(contractEntryMapper.selectList(any())).thenReturn(List.of());

        ProjectProfitDetailVO vo = service.laborDetail("2026-01", 9L);

        assertThat(vo.getReasons()).anySatisfy(reason -> {
            assertThat(reason.getLevel()).isEqualTo("warning");
            assertThat(reason.getText()).contains("未匹配到本系统项目").contains("2");
        });
        assertThat(vo.getReasons()).anySatisfy(reason ->
                assertThat(reason.getText()).contains("pending").contains("3"));
    }

    // ==================== 在途月份预估块 ====================

    /** 与后端 workdays 同口径的周一至周五计数（测试用） */
    @Test
    @DisplayName("在途月份：当月镜像未同步时生成预估块（营收=OA本月交付含税转未税 软件13%/其余6%；成本=近3个已完结月镜像均值）")
    void provisionalBlockForCurrentMonth() {
        YearMonth current = YearMonth.now();
        YearMonth prev = current.minusMonths(1);
        String currentYm = current.format(DateTimeFormatter.ofPattern("yyyy-MM"));
        BusinessLine line = line(9L, "测试Saas", "full", "0");
        when(businessLineMapper.selectList(any())).thenReturn(List.of(line));
        when(reportMapper.selectList(any())).thenReturn(List.of(
                mirror(prev.format(DateTimeFormatter.ofPattern("yyyy-MM")), 9L, "1000", "10", "1000")));
        when(costEntryMapper.selectList(any())).thenReturn(List.of());
        when(allocationMapper.selectList(any())).thenReturn(List.of());
        when(projectMapper.selectList(any())).thenReturn(List.of(project(900L, 9L, null, "项目A")));
        String delivery = current.atDay(1).toString();
        RevenueContractEntry normal = contract(9L, 900L, "10600", delivery);
        RevenueContractEntry software = contract(9L, 900L, "11300", delivery);
        software.setItemDesc("云鹿软件 License");
        RevenueContractEntry unmapped = contract(9L, null, "1060", delivery); // 无法归桶 → 营收差额
        when(contractEntryMapper.selectList(any())).thenReturn(List.of(normal, software, unmapped));

        ProjectProfitReportVO vo = service.query(current.getYear(), null, null, null, null, null);

        ProjectProfitReportVO.Block block = vo.getBlocks().stream()
                .filter(b -> b.getKey().equals(currentYm)).findFirst().orElseThrow();
        assertThat(block.getProvisional()).isTrue();
        assertThat(block.getProvisionalNote()).contains("软件").contains("已完结");
        assertThat(vo.getAvailableMonths()).contains(currentYm);
        ProjectProfitReportVO.Line out = lineOf(block, 9L);
        // 项目行：10600÷1.06 + 11300÷1.13 = 20000
        assertThat(rowOf(out, "PROJECT", "项目A").getRevenue()).isEqualByComparingTo("20000");
        // 合计：营收 21000（含未归桶 1000）；成本 = 近 3 个已完结月镜像人工均值（仅上月一个月 → 1000）
        assertThat(out.getTotal().getRevenue()).isEqualByComparingTo("21000");
        assertThat(out.getTotal().getCost()).isEqualByComparingTo("1000");
        // 差额仅保留营收维度
        assertThat(out.getResidual().getRevenue()).isEqualByComparingTo("1000");
        assertThat(out.getResidual().getCost()).isEqualByComparingTo("0");
        assertThat(out.getResidual().getHours()).isEqualByComparingTo("0");
        // 无营收的项目和销售行也保留
        assertThat(rowOf(out, "SALES", "销售").getRevenue()).isEqualByComparingTo("0");
        assertThat(rowOf(out, "LINE_OTHER", "其他事项").getRevenue()).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("在途月份：没有营收的项目、销售、其他事项行仍完整列出，工时记到对应行")
    void provisionalMonthKeepsRowsWithoutRevenue() {
        YearMonth current = YearMonth.now();
        String currentYm = current.format(DateTimeFormatter.ofPattern("yyyy-MM"));
        BusinessLine line = line(9L, "测试Saas", "full", "0");
        when(businessLineMapper.selectList(any())).thenReturn(List.of(line));
        when(reportMapper.selectList(any())).thenReturn(List.of(
                mirror(currentYm, 9L, "0", "0", "0")));
        when(projectMapper.selectList(any())).thenReturn(List.of(
                project(900L, 9L, null, "项目A"),
                project(901L, 9L, null, "项目B")));
        when(contractEntryMapper.selectList(any())).thenReturn(List.of(
                contract(9L, 900L, "10600", current.atDay(1).toString())));
        when(costEntryMapper.selectList(any())).thenReturn(List.of(
                cost(currentYm, 9L, "project", 901L, "1.5", "300"),
                cost(currentYm, 9L, "sales", null, "0.4", "80"),
                cost(currentYm, 9L, "project", null, "0.2", "40")));
        when(allocationMapper.selectList(any())).thenReturn(List.of());

        ProjectProfitReportVO vo = service.query(current.getYear(), null, null, null, null, null);

        ProjectProfitReportVO.Line out = lineOf(vo.getBlocks().stream()
                .filter(b -> b.getKey().equals(currentYm)).findFirst().orElseThrow(), 9L);
        assertThat(rowOf(out, "PROJECT", "项目A").getRevenue()).isEqualByComparingTo("10000");
        ProjectProfitReportVO.Row quiet = rowOf(out, "PROJECT", "项目B");
        assertThat(quiet.getRevenue()).isEqualByComparingTo("0");
        assertThat(quiet.getHours()).isEqualByComparingTo("1.5");
        assertThat(quiet.getCost()).isEqualByComparingTo("300");
        assertThat(rowOf(out, "SALES", "销售").getHours()).isEqualByComparingTo("0.4");
        assertThat(rowOf(out, "SALES", "销售").getCost()).isEqualByComparingTo("80");
        assertThat(rowOf(out, "LINE_OTHER", "其他事项").getCost()).isEqualByComparingTo("40");
    }

    @Test
    @DisplayName("在途月份：当月镜像已同步则不生成预估块（真实数据覆盖）")
    void provisionalSkippedWhenMirrorExists() {
        YearMonth current = YearMonth.now();
        String currentYm = current.format(DateTimeFormatter.ofPattern("yyyy-MM"));
        BusinessLine line = line(9L, "测试Saas", "full", "0");
        when(businessLineMapper.selectList(any())).thenReturn(List.of(line));
        when(reportMapper.selectList(any())).thenReturn(List.of(mirror(currentYm, 9L, "1000", "5", "800")));
        when(costEntryMapper.selectList(any())).thenReturn(List.of(
                cost(currentYm, 9L, "project", 900L, "5", "800")));
        when(allocationMapper.selectList(any())).thenReturn(List.of());
        when(projectMapper.selectList(any())).thenReturn(List.of(project(900L, 9L, null, "项目A")));
        when(contractEntryMapper.selectList(any())).thenReturn(List.of());

        ProjectProfitReportVO vo = service.query(current.getYear(), null, null, null, null, null);

        assertThat(vo.getBlocks()).hasSize(1);
        assertThat(vo.getBlocks().get(0).getKey()).isEqualTo(currentYm);
        assertThat(vo.getBlocks().get(0).getProvisional()).isNull();
    }

    @Test
    @DisplayName("在途月份：当月镜像为全零占位（工时系统未确认月）时剔除零块、改出预估块")
    void provisionalReplacesZeroMirror() {
        YearMonth current = YearMonth.now();
        YearMonth prev = current.minusMonths(1);
        String currentYm = current.format(DateTimeFormatter.ofPattern("yyyy-MM"));
        BusinessLine line = line(9L, "测试Saas", "full", "0");
        when(businessLineMapper.selectList(any())).thenReturn(List.of(line));
        when(reportMapper.selectList(any())).thenReturn(List.of(
                mirror(prev.format(DateTimeFormatter.ofPattern("yyyy-MM")), 9L, "1000", "10", "1000"),
                mirror(currentYm, 9L, "0", "0", "0")));   // 全零占位行
        when(costEntryMapper.selectList(any())).thenReturn(List.of());
        when(allocationMapper.selectList(any())).thenReturn(List.of());
        when(projectMapper.selectList(any())).thenReturn(List.of(project(900L, 9L, null, "项目A")));
        when(contractEntryMapper.selectList(any())).thenReturn(List.of(
                contract(9L, 900L, "10600", current.atDay(1).toString())));

        ProjectProfitReportVO vo = service.query(current.getYear(), null, null, null, null, null);

        assertThat(vo.getBlocks()).hasSize(2);   // 上月镜像块 + 当月预估块（无全零镜像块）
        ProjectProfitReportVO.Block block = vo.getBlocks().get(1);
        assertThat(block.getKey()).isEqualTo(currentYm);
        assertThat(block.getProvisional()).isTrue();
        assertThat(lineOf(block, 9L).getTotal().getRevenue()).isEqualByComparingTo("10000");
        assertThat(vo.getAvailableMonths()).containsExactly(
                prev.format(DateTimeFormatter.ofPattern("yyyy-MM")), currentYm);
    }

    private RevenueContractEntry pendingContract(Long id, Long lineId, Long projectId,
                                                 String receivable, String serviceEnd) {
        RevenueContractEntry entry = new RevenueContractEntry();
        entry.setId(id);
        entry.setBizLineId(lineId);
        entry.setProjectId(projectId);
        entry.setReceivableAmount(new BigDecimal(receivable));
        entry.setServiceEndDate(LocalDate.parse(serviceEnd));
        entry.setDeliveryDate(null);
        entry.setPending(0);
        return entry;
    }

    @Test
    @DisplayName("未来月份：已确认待交付计入营收与利润，未确认仅以 unconfirmedRevenue 展示不计利润")
    void futureMonthProvisionalBlockWithConfirmation() {
        YearMonth current = YearMonth.now();
        org.junit.jupiter.api.Assumptions.assumeTrue(current.getMonthValue() < 12, "12 月无当年未来月份");
        YearMonth future = current.plusMonths(1);
        String futureYm = future.format(DateTimeFormatter.ofPattern("yyyy-MM"));
        BusinessLine line = line(9L, "测试Saas", "full", "0");
        when(businessLineMapper.selectList(any())).thenReturn(List.of(line));
        when(reportMapper.selectList(any())).thenReturn(List.of());
        when(projectMapper.selectList(any())).thenReturn(List.of(project(900L, 9L, null, "项目A")));
        when(contractEntryMapper.selectList(any())).thenReturn(List.of());
        RevenueContractEntry confirmed = pendingContract(1L, 9L, 900L, "10600", future.atDay(10).toString());
        RevenueContractEntry unconfirmed = pendingContract(2L, 9L, 900L, "21200", future.atDay(20).toString());
        when(pendingDeliveryService.forecastEntries(anyInt(), any())).thenReturn(List.of(confirmed, unconfirmed));
        when(pendingDeliveryService.activeConfirmations(any()))
                .thenReturn(java.util.Map.of(1L, new com.bu.management.entity.DeliveryConfirmation()));

        ProjectProfitReportVO vo = service.query(current.getYear(), null, null, null, null, null);

        ProjectProfitReportVO.Block block = vo.getBlocks().stream()
                .filter(b -> b.getKey().equals(futureYm)).findFirst().orElseThrow();
        assertThat(block.getProvisional()).isTrue();
        assertThat(vo.getAvailableMonths()).contains(futureYm);
        ProjectProfitReportVO.Line out = lineOf(block, 9L);
        // 项目行：已确认 10600÷1.06=10000 计入营收；未确认 21200÷1.06=20000 仅展示
        ProjectProfitReportVO.Row projectRow = rowOf(out, "PROJECT", "项目A");
        assertThat(projectRow.getRevenue()).isEqualByComparingTo("10000");
        assertThat(projectRow.getUnconfirmedRevenue()).isEqualByComparingTo("20000");
        // 合计：毛利只按已确认营收计算（无镜像 → 预估成本为 0）
        assertThat(out.getTotal().getRevenue()).isEqualByComparingTo("10000");
        assertThat(out.getTotal().getUnconfirmedRevenue()).isEqualByComparingTo("20000");
        assertThat(out.getTotal().getGrossProfit()).isEqualByComparingTo("10000");
    }

    @Test
    @DisplayName("逾期未交付（服务结束月早于当月）并入当月预估块；无服务结束时间的合同不进预估块")
    void overduePendingFoldsIntoCurrentMonth() {
        YearMonth current = YearMonth.now();
        String currentYm = current.format(DateTimeFormatter.ofPattern("yyyy-MM"));
        BusinessLine line = line(9L, "测试Saas", "full", "0");
        when(businessLineMapper.selectList(any())).thenReturn(List.of(line));
        when(reportMapper.selectList(any())).thenReturn(List.of());
        when(projectMapper.selectList(any())).thenReturn(List.of(project(900L, 9L, null, "项目A")));
        when(contractEntryMapper.selectList(any())).thenReturn(List.of(
                contract(9L, 900L, "10600", current.atDay(1).toString())));
        // 逾期未确认 5300÷1.06=5000 → 当月 unconfirmedRevenue
        RevenueContractEntry overdue = pendingContract(3L, 9L, 900L, "5300",
                current.minusMonths(2).atEndOfMonth().toString());
        when(pendingDeliveryService.forecastEntries(anyInt(), any())).thenReturn(List.of(overdue));

        ProjectProfitReportVO vo = service.query(current.getYear(), null, null, null, null, null);

        ProjectProfitReportVO.Block block = vo.getBlocks().stream()
                .filter(b -> b.getKey().equals(currentYm)).findFirst().orElseThrow();
        assertThat(block.getProvisional()).isTrue();
        ProjectProfitReportVO.Line out = lineOf(block, 9L);
        assertThat(out.getTotal().getRevenue()).isEqualByComparingTo("10000");
        assertThat(out.getTotal().getUnconfirmedRevenue()).isEqualByComparingTo("5000");
        // 服务结束时间为空的合同由 forecastEntries 的 DB 过滤排除（不进预估块），此处不覆盖
    }

    // ==================== 月度一键同步编排 ====================

    private WorktimeSyncLog syncLog(String syncType) {
        WorktimeSyncLog log = new WorktimeSyncLog();
        log.setSyncType(syncType);
        log.setStatus("success");
        return log;
    }

    @Test
    @DisplayName("syncMonth 编排：先工时+成本重拉，后镜像刷新；logs 3 条、yearMonth 透传")
    void syncMonthOrchestrationOrder() {
        when(monthCloseMapper.selectCount(any())).thenReturn(0L);
        when(worktimeMonthlySyncService.syncConfirmedMonths("2026-08", "manual"))
                .thenReturn(List.of(syncLog("worklog"), syncLog("cost")));
        when(businessLineProfitService.syncMonth("2026-08", "manual")).thenReturn(syncLog("bl_profit"));
        when(businessLineMapper.selectList(any())).thenReturn(List.of());

        ProjectProfitMonthSyncVO vo = service.syncMonth("2026-08");

        InOrder order = inOrder(worktimeMonthlySyncService, businessLineProfitService);
        order.verify(worktimeMonthlySyncService).syncConfirmedMonths("2026-08", "manual");
        order.verify(businessLineProfitService).syncMonth("2026-08", "manual");
        assertThat(vo.getYearMonth()).isEqualTo("2026-08");
        assertThat(vo.getMonthClosed()).isFalse();
        assertThat(vo.getLogs()).extracting(WorktimeSyncLog::getSyncType)
                .containsExactly("worklog", "cost", "bl_profit");
        assertThat(vo.getLines()).isEmpty();
    }

    @Test
    @DisplayName("syncMonth 已完结月：monthClosed=true，工时/成本被跳过，logs 仅 bl_profit")
    void syncMonthClosed() {
        when(monthCloseMapper.selectCount(any())).thenReturn(1L);
        when(worktimeMonthlySyncService.syncConfirmedMonths("2026-08", "manual")).thenReturn(List.of());
        when(businessLineProfitService.syncMonth("2026-08", "manual")).thenReturn(syncLog("bl_profit"));
        when(businessLineMapper.selectList(any())).thenReturn(List.of());

        ProjectProfitMonthSyncVO vo = service.syncMonth("2026-08");

        assertThat(vo.getMonthClosed()).isTrue();
        assertThat(vo.getLogs()).extracting(WorktimeSyncLog::getSyncType).containsExactly("bl_profit");
    }

    @Test
    @DisplayName("syncMonth 对齐：镜像 1000/成本 800 vs 明细 600/800 → 差额 400/0，aligned=false")
    void syncMonthAlignmentResidual() {
        BusinessLine line = line(9L, "测试Saas", "full", "0");
        when(monthCloseMapper.selectCount(any())).thenReturn(0L);
        when(worktimeMonthlySyncService.syncConfirmedMonths("2026-08", "manual")).thenReturn(List.of());
        when(businessLineProfitService.syncMonth("2026-08", "manual")).thenReturn(syncLog("bl_profit"));
        when(businessLineMapper.selectList(any())).thenReturn(List.of(line));
        when(reportMapper.selectList(any())).thenReturn(List.of(mirror("2026-08", 9L, "1000", "5", "800")));
        when(costEntryMapper.selectList(any())).thenReturn(List.of(
                cost("2026-08", 9L, "project", 900L, "5", "800")));
        when(allocationMapper.selectList(any())).thenReturn(List.of());
        when(projectMapper.selectList(any())).thenReturn(List.of(project(900L, 9L, null, "项目A")));
        when(contractEntryMapper.selectList(any())).thenReturn(List.of(
                contract(9L, 900L, "600", "2026-08-15")));

        ProjectProfitMonthSyncVO vo = service.syncMonth("2026-08");

        assertThat(vo.getLines()).hasSize(1);
        ProjectProfitMonthSyncVO.LineAlignment alignment = vo.getLines().get(0);
        assertThat(alignment.getBusinessLineId()).isEqualTo(9L);
        assertThat(alignment.getRevenueResidual()).isEqualByComparingTo("400");
        assertThat(alignment.getCostResidual()).isEqualByComparingTo("0");
        assertThat(alignment.getHoursResidual()).isEqualByComparingTo("0");
        assertThat(alignment.getAligned()).isFalse();
    }

    @Test
    @DisplayName("syncMonth 容错：工时/成本重拉抛异常 → 转为 failed 日志，镜像刷新仍执行，不向上抛")
    void syncMonthResilientToWorktimeFailure() {
        when(monthCloseMapper.selectCount(any())).thenReturn(0L);
        when(worktimeMonthlySyncService.syncConfirmedMonths("2026-08", "manual"))
                .thenThrow(new IllegalStateException("工时系统集成未启用或未配置账号"));
        when(businessLineProfitService.syncMonth("2026-08", "manual")).thenReturn(syncLog("bl_profit"));
        when(businessLineMapper.selectList(any())).thenReturn(List.of());

        ProjectProfitMonthSyncVO vo = service.syncMonth("2026-08");

        assertThat(vo.getLogs()).hasSize(2);
        assertThat(vo.getLogs().get(0).getStatus()).isEqualTo("failed");
        assertThat(vo.getLogs().get(0).getMessage()).contains("未启用");
        assertThat(vo.getLogs().get(1).getSyncType()).isEqualTo("bl_profit");
    }

    @Test
    @DisplayName("syncMonth 对齐：明细=合计 → aligned=true")
    void syncMonthAlignmentAligned() {
        BusinessLine line = line(9L, "测试Saas", "full", "0");
        when(monthCloseMapper.selectCount(any())).thenReturn(0L);
        when(worktimeMonthlySyncService.syncConfirmedMonths("2026-08", "manual")).thenReturn(List.of());
        when(businessLineProfitService.syncMonth("2026-08", "manual")).thenReturn(syncLog("bl_profit"));
        when(businessLineMapper.selectList(any())).thenReturn(List.of(line));
        when(reportMapper.selectList(any())).thenReturn(List.of(mirror("2026-08", 9L, "1000", "5", "800")));
        when(costEntryMapper.selectList(any())).thenReturn(List.of(
                cost("2026-08", 9L, "project", 900L, "5", "800")));
        when(allocationMapper.selectList(any())).thenReturn(List.of());
        when(projectMapper.selectList(any())).thenReturn(List.of(project(900L, 9L, null, "项目A")));
        when(contractEntryMapper.selectList(any())).thenReturn(List.of(
                contract(9L, 900L, "1000", "2026-08-15")));

        ProjectProfitMonthSyncVO vo = service.syncMonth("2026-08");

        assertThat(vo.getLines()).hasSize(1);
        assertThat(vo.getLines().get(0).getAligned()).isTrue();
        assertThat(vo.getLines().get(0).getRevenueResidual()).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("syncMonth 镜像缺失月份：lines 为空列表，不抛异常")
    void syncMonthMirrorMissing() {
        BusinessLine line = line(9L, "测试Saas", "full", "0");
        when(monthCloseMapper.selectCount(any())).thenReturn(0L);
        when(worktimeMonthlySyncService.syncConfirmedMonths("2026-08", "manual")).thenReturn(List.of());
        when(businessLineProfitService.syncMonth("2026-08", "manual")).thenReturn(syncLog("bl_profit"));
        when(businessLineMapper.selectList(any())).thenReturn(List.of(line));
        when(reportMapper.selectList(any())).thenReturn(List.of());
        when(projectMapper.selectList(any())).thenReturn(List.of(project(900L, 9L, null, "项目A")));
        when(contractEntryMapper.selectList(any())).thenReturn(List.of());

        ProjectProfitMonthSyncVO vo = service.syncMonth("2026-08");

        assertThat(vo.getLines()).isEmpty();
    }

    @Test
    @DisplayName("syncMonth 共享差额：两条 full 线差额互斥时合并为一条共享对齐结果（aligned 按共享和判定）")
    void syncMonthSharedResidualForFullLines() {
        BusinessLine lineA = line(9L, "测试定制", "full", "0");
        BusinessLine lineB = line(10L, "测试Saas", "full", "0");
        when(monthCloseMapper.selectCount(any())).thenReturn(0L);
        when(worktimeMonthlySyncService.syncConfirmedMonths("2026-08", "manual")).thenReturn(List.of());
        when(businessLineProfitService.syncMonth("2026-08", "manual")).thenReturn(syncLog("bl_profit"));
        when(businessLineMapper.selectList(any())).thenReturn(List.of(lineA, lineB));
        when(reportMapper.selectList(any())).thenReturn(List.of(
                mirror("2026-08", 9L, "1000", "5", "800"),
                mirror("2026-08", 10L, "500", "3", "300")));
        when(costEntryMapper.selectList(any())).thenReturn(List.of(
                cost("2026-08", 9L, "project", 900L, "5", "800"),
                cost("2026-08", 10L, "project", 1000L, "3", "300")));
        when(allocationMapper.selectList(any())).thenReturn(List.of());
        when(projectMapper.selectList(any())).thenReturn(List.of(
                project(900L, 9L, null, "定制项目"), project(1000L, 10L, null, "Saas项目")));
        when(contractEntryMapper.selectList(any())).thenReturn(List.of(
                contract(9L, 900L, "600", "2026-08-15"),    // A 差额 +400
                contract(10L, 1000L, "900", "2026-08-16"))); // B 差额 −400，互斥抵消

        ProjectProfitMonthSyncVO vo = service.syncMonth("2026-08");

        assertThat(vo.getLines()).hasSize(1);               // 两条 full 线合并为一条
        ProjectProfitMonthSyncVO.LineAlignment shared = vo.getLines().get(0);
        assertThat(shared.getBusinessLineId()).isNull();
        assertThat(shared.getBusinessLineName()).contains("测试定制").contains("测试Saas").contains("共享差额");
        assertThat(shared.getRevenueResidual()).isEqualByComparingTo("0");
        assertThat(shared.getAligned()).isTrue();
    }

    @Test
    @DisplayName("syncMonth 参数校验：非法月份/未来月份抛 IllegalArgumentException")
    void syncMonthValidation() {
        assertThatThrownBy(() -> service.syncMonth("2026-13"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.syncMonth("202601"))
                .isInstanceOf(IllegalArgumentException.class);
        String future = YearMonth.now().plusMonths(1).format(DateTimeFormatter.ofPattern("yyyy-MM"));
        assertThatThrownBy(() -> service.syncMonth(future))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("未来");
    }
}
