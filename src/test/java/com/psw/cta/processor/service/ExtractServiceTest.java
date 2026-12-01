package com.psw.cta.processor.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.psw.cta.dto.OrderWrapper;
import com.psw.cta.service.ExtractService;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;

class ExtractServiceTest {

    private static final String BIG_ORDER = "0.01";
    private static final String SMALL_PART = "0.0003";

    @Test
    void shouldExtractOrdersWithLowestLossFittingIntoHalfOfBtcBalance() {
        OrderWrapper ada = order(BIG_ORDER, "2.36");
        OrderWrapper sol = order(BIG_ORDER, "2.41");
        OrderWrapper nexo = order(BIG_ORDER, "2.52");
        OrderWrapper xrp = order(BIG_ORDER, "3.69");
        OrderWrapper eth = order(BIG_ORDER, "7.2");
        OrderWrapper fil = order(BIG_ORDER, "9.2");

        List<OrderWrapper> ordersToExtract = ExtractService.getOrdersToExtract(List.of(fil, eth, xrp, nexo, sol, ada),
                                                                                new BigDecimal("0.0087"));

        assertThat(ordersToExtract).containsExactly(ada, sol, nexo, xrp);
    }

    @Test
    void shouldCountRunningSmallPartsIntoBudget() {
        OrderWrapper runningPart = order(SMALL_PART, "6");
        OrderWrapper secondRunningPart = order(SMALL_PART, "6");
        OrderWrapper first = order(BIG_ORDER, "2");
        OrderWrapper second = order(BIG_ORDER, "2");

        List<OrderWrapper> ordersToExtract = ExtractService.getOrdersToExtract(
            List.of(runningPart, secondRunningPart, first, second),
            new BigDecimal("0.0087"));

        assertThat(ordersToExtract).containsExactly(first);
    }

    @Test
    void shouldExtractOneOrderWhenNoSmallPartIsRunningEvenOverBudget() {
        OrderWrapper order = order(BIG_ORDER, "10");

        List<OrderWrapper> ordersToExtract = ExtractService.getOrdersToExtract(List.of(order),
                                                                                new BigDecimal("0.0002"));

        assertThat(ordersToExtract).containsExactly(order);
    }

    @Test
    void shouldNotExtractOverBudgetWhenSmallPartIsRunning() {
        OrderWrapper runningPart = order(SMALL_PART, "1");
        OrderWrapper order = order(BIG_ORDER, "10");

        List<OrderWrapper> ordersToExtract = ExtractService.getOrdersToExtract(List.of(runningPart, order),
                                                                                new BigDecimal("0.002"));

        assertThat(ordersToExtract).isEmpty();
    }

    @Test
    void shouldNotExtractOrderWithLossOf20Percent() {
        OrderWrapper order = order(BIG_ORDER, "20");

        List<OrderWrapper> ordersToExtract = ExtractService.getOrdersToExtract(List.of(order), BigDecimal.ONE);

        assertThat(ordersToExtract).isEmpty();
    }

    @Test
    void shouldNotExtractOrderThatIsGoingToBeSplit() {
        OrderWrapper orderToSplit = order("0.0024", "15");
        OrderWrapper smallOrderWithHighLoss = order("0.0009", "15");

        List<OrderWrapper> ordersToExtract = ExtractService.getOrdersToExtract(List.of(orderToSplit,
                                                                                        smallOrderWithHighLoss),
                                                                                new BigDecimal("0.01"));

        assertThat(ordersToExtract).containsExactly(smallOrderWithHighLoss);
    }

    @Test
    void shouldNotExtractOrderWithoutMinProfit() {
        OrderWrapper orderCloseToSell = order(BIG_ORDER, "0.4");
        when(orderCloseToSell.hasMinProfit()).thenReturn(false);
        OrderWrapper order = order(BIG_ORDER, "2.4");

        List<OrderWrapper> ordersToExtract = ExtractService.getOrdersToExtract(List.of(orderCloseToSell, order),
                                                                                new BigDecimal("0.0087"));

        assertThat(ordersToExtract).containsExactly(order);
    }

    @Test
    void shouldCountSmallOrderFromSplitAsSmallPart() {
        OrderWrapper splitOrder = order("0.0005", "11");
        OrderWrapper secondSplitOrder = order("0.0004", "11");
        OrderWrapper order = order(BIG_ORDER, "2");

        List<OrderWrapper> ordersToExtract = ExtractService.getOrdersToExtract(List.of(splitOrder,
                                                                                        secondSplitOrder,
                                                                                        order),
                                                                                new BigDecimal("0.0087"));

        assertThat(ordersToExtract).isEmpty();
    }

    private OrderWrapper order(String orderBtcAmount, String orderPricePercentage) {
        OrderWrapper orderWrapper = mock(OrderWrapper.class);
        when(orderWrapper.getOrderBtcAmount()).thenReturn(new BigDecimal(orderBtcAmount));
        when(orderWrapper.getOrderPricePercentage()).thenReturn(new BigDecimal(orderPricePercentage));
        lenient().when(orderWrapper.hasMinProfit()).thenReturn(true);
        return orderWrapper;
    }
}
