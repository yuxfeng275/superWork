package com.bu.management.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.bu.management.dto.QuotationGenerateRequest.LineItemOverride;
import com.bu.management.dto.QuotationUpdateRequest;
import com.bu.management.entity.Quotation;
import com.bu.management.entity.QuotationLineItem;
import com.bu.management.entity.QuotationPolicy;
import com.bu.management.mapper.QuotationBrandScopeMapper;
import com.bu.management.mapper.QuotationLineItemMapper;
import com.bu.management.mapper.QuotationMapper;
import com.bu.management.mapper.QuotationPolicyItemMapper;
import com.bu.management.mapper.QuotationPolicyMapper;
import com.bu.management.mapper.QuotationVariantMapper;
import com.bu.management.mapper.SalesOpportunityMapper;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:quotation_line_write;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE;NON_KEYWORDS=USER")
@ActiveProfiles("test")
class QuotationLinePersistenceDbTest {

    @Autowired private QuotationLineItemMapper lineItems;
    @Autowired private JdbcTemplate jdbc;
    private QuotationService service;

    @BeforeEach
    void setUp() {
        dropTable();
        jdbc.execute("""
                CREATE TABLE quotation_line_item (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY, quotation_id BIGINT NOT NULL,
                    policy_item_id BIGINT, section VARCHAR(100), section_code VARCHAR(100),
                    category VARCHAR(100), item_name VARCHAR(200), description CLOB,
                    price_description VARCHAR(500), is_custom TINYINT, is_first_year_free TINYINT,
                    price_override_reason VARCHAR(500), is_selected TINYINT, quantity DECIMAL(10,2),
                    unit_price_ex_tax DECIMAL(15,2), cost_price_ex_tax DECIMAL(15,2),
                    tax_rate DECIMAL(5,4), discount_rate DECIMAL(5,4), subtotal_ex_tax DECIMAL(15,2),
                    subtotal_incl_tax DECIMAL(15,2), charge_method VARCHAR(100), remark CLOB, sort_order INT
                )
                """);
        jdbc.update("""
                INSERT INTO quotation_line_item(
                    id, quotation_id, section, item_name, is_custom, is_selected, quantity,
                    unit_price_ex_tax, tax_rate, discount_rate, sort_order, charge_method
                ) VALUES(101, 7, '产品', '标准行', 0, 1, 1, 100, 0, 1, 0, 'FIXED'),
                    (102, 7, '其他', '待移除', 1, 1, 1, 50, 0, 1, 1, 'FIXED'),
                    (801, 8, '其他', '另一个报价的行', 1, 1, 1, 50, 0, 1, 0, 'FIXED')
                """);
        QuotationMapper quotations = mock(QuotationMapper.class);
        Quotation q = new Quotation();
        q.setId(7L);
        q.setQuotationNo("QT-SYNTHETIC");
        q.setPolicyId(3L);
        q.setStatus("DRAFT");
        q.setQuoteDate(LocalDate.of(2026, 12, 5));
        when(quotations.selectById(7L)).thenReturn(q);
        QuotationPolicyMapper policies = mock(QuotationPolicyMapper.class);
        QuotationPolicy policy = new QuotationPolicy();
        policy.setId(3L);
        policy.setApprovalRequired(0);
        when(policies.selectById(3L)).thenReturn(policy);
        QuotationPolicyItemMapper policyItems = mock(QuotationPolicyItemMapper.class);
        service = new QuotationService(quotations, lineItems, mock(QuotationBrandScopeMapper.class),
                policies, policyItems, mock(SalesOpportunityMapper.class), mock(QuotationVariantMapper.class),
                new QuotationPricingService(policyItems), mock(QuotationWorkflowService.class),
                mock(SalesOpportunityLinkService.class));
    }

    @AfterEach
    void dropTable() {
        jdbc.execute("DROP TABLE IF EXISTS quotation_line_item");
    }

    @Test
    void removalOnlyDeletesTheNamedCustomLineAndRetainsStoredIdentityOfOtherRows() {
        QuotationUpdateRequest request = new QuotationUpdateRequest();
        request.setLineItemOverrides(List.of(remove(102L), remove(801L), remove(101L)));

        service.updateQuotation(7L, request);

        assertThat(service.getQuotationDetail(7L).getLineItems())
                .extracting(QuotationLineItem::getId).containsExactly(101L);
        assertThat(lineItems.selectById(801L)).isNotNull();
        assertThat(lineItems.selectById(102L)).isNull();
        assertThat(lineItems.selectById(101L).getSubtotalExTax()).isEqualByComparingTo("100");
    }

    @Test
    void unselectedNewCustomLineDoesNotPriceAndStaysUnselectedWhenSaved() {
        LineItemOverride custom = new LineItemOverride();
        custom.setIsCustom(true);
        custom.setIsSelected(false);
        custom.setItemName("停用新行");
        custom.setUnitPriceExTax(new BigDecimal("200"));

        var priced = service.preview(3L, List.of(custom, remove(102L)), 7L);
        assertThat(priced.getFirstYearTotalExTax()).isEqualByComparingTo("100");
        assertThat(priced.getLineItems().get(1).getIsSelected()).isZero();
        QuotationUpdateRequest request = new QuotationUpdateRequest();
        request.setLineItemOverrides(List.of(custom, remove(102L)));

        service.updateQuotation(7L, request);

        assertThat(service.getQuotationDetail(7L).getLineItems()).anySatisfy(line -> {
            assertThat(line.getItemName()).isEqualTo("停用新行");
            assertThat(line.getIsSelected()).isZero();
            assertThat(line.getSubtotalExTax()).isNull();
        });
    }

    private LineItemOverride remove(Long id) {
        LineItemOverride item = new LineItemOverride();
        item.setLineItemId(id);
        item.setRemove(true);
        return item;
    }
}
