package com.psw.cta.processor.service;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.amazonaws.services.lambda.runtime.LambdaLogger;
import com.psw.cta.adapter.BinanceAdapter;
import com.psw.cta.dto.OrderWrapper;
import com.psw.cta.dto.binance.ExchangeInfo;
import com.psw.cta.dto.binance.Order;
import com.psw.cta.dto.binance.SymbolInfo;
import com.psw.cta.service.CancelService;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class CancelServiceTest {

    private static final String SYMBOL = "LOWBTC";

    @Mock
    private BinanceAdapter binanceAdapter;
    @Mock
    private LambdaLogger logger;
    @Mock
    private ExchangeInfo exchangeInfo;
    @Mock
    private OrderWrapper lowLossOrder;
    @Mock
    private OrderWrapper highLossOrder;
    @Mock
    private Order order;
    @Mock
    private SymbolInfo symbolInfo;

    @Test
    void shouldCancelAndSellOrderWithLowestLoss() {
        when(lowLossOrder.getOrderPricePercentage()).thenReturn(new BigDecimal("1"));
        when(highLossOrder.getOrderPricePercentage()).thenReturn(new BigDecimal("7"));
        when(lowLossOrder.getOrder()).thenReturn(order);
        when(order.getSymbol()).thenReturn(SYMBOL);
        when(lowLossOrder.getQuantity()).thenReturn(BigDecimal.TEN);
        when(exchangeInfo.getSymbolInfo(SYMBOL)).thenReturn(symbolInfo);

        new CancelService(binanceAdapter, logger).cancelTrade(List.of(highLossOrder, lowLossOrder), exchangeInfo);

        verify(binanceAdapter).cancelOrder(lowLossOrder);
        verify(binanceAdapter, never()).cancelOrder(highLossOrder);
        verify(binanceAdapter).sellAvailableBalance(symbolInfo, BigDecimal.TEN);
    }

    @Test
    void shouldNotCancelAnythingWithoutOrders() {
        new CancelService(binanceAdapter, logger).cancelTrade(List.of(), exchangeInfo);

        verify(binanceAdapter, never()).cancelOrder(any());
    }
}
