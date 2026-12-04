package com.psw.cta.service;

import com.amazonaws.services.lambda.runtime.LambdaLogger;
import com.psw.cta.adapter.BinanceAdapter;
import com.psw.cta.api.BinanceApi;
import com.psw.cta.dto.OrderWrapper;
import com.psw.cta.dto.binance.ExchangeInfo;
import com.psw.cta.dto.binance.SymbolInfo;
import java.util.List;

/**
 * Service to extract order in two orders.
 */
public class ExtractService {

    private final BinanceAdapter binanceAdapter;
    private final LambdaLogger logger;

    /**
     * Default constructor.
     *
     * @param binanceAdapter service providing functionality for {@link BinanceApi}
     * @param logger         logger
     */
    public ExtractService(BinanceAdapter binanceAdapter, LambdaLogger logger) {
        this.binanceAdapter = binanceAdapter;
        this.logger = logger;
    }

    /**
     * Extracts orders selected by getOrdersToExtract(List, BigDecimal).
     *
     * @param ordersToExtract orders to extract
     * @param exchangeInfo    exchange info
     */
    public void extractOrders(List<OrderWrapper> ordersToExtract, ExchangeInfo exchangeInfo) {
        logger.log("***** ***** Extracting " + ordersToExtract.size() + " orders ***** *****");
        ordersToExtract.forEach(order -> extractOrder(order, exchangeInfo));
    }

    private void extractOrder(OrderWrapper orderToExtract, ExchangeInfo exchangeInfo) {
        binanceAdapter.cancelOrder(orderToExtract);
        SymbolInfo symbolInfo = exchangeInfo.getSymbolInfo(orderToExtract.getOrder().getSymbol());
        binanceAdapter.extractTwoSellOrders(symbolInfo, orderToExtract);
    }
}
