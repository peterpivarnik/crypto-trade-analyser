package com.psw.cta.service;

import static com.psw.cta.utils.Constants.MIN_ORDER_PRICE_PERCENTAGE_TO_SPLIT;

import com.amazonaws.services.lambda.runtime.LambdaLogger;
import com.psw.cta.adapter.BinanceAdapter;
import com.psw.cta.api.BinanceApi;
import com.psw.cta.dto.OrderWrapper;
import com.psw.cta.dto.binance.ExchangeInfo;
import com.psw.cta.dto.binance.SymbolInfo;
import java.math.BigDecimal;
import java.util.Comparator;
import java.util.List;
import java.util.stream.IntStream;

/**
 * Service to extract order in two orders.
 */
public class ExtractService {

    // Rebought extracted part must grow over this amount before it can be extracted again
    private static final BigDecimal MIN_ORDER_BTC_AMOUNT_TO_EXTRACT = new BigDecimal("0.0005");
    private static final BigDecimal MAX_ORDER_PRICE_PERCENTAGE_TO_EXTRACT = new BigDecimal("20");
    // Half of free BTC can be used by small parts, the rest stays for rebuying of bigger orders
    private static final BigDecimal BTC_BALANCE_SHARE_FOR_SMALL_PARTS = new BigDecimal("0.5");
    // Small part needs more rebuys with higher loss, every rebuy doubles its amount
    private static final BigDecimal ESTIMATED_BTC_PER_LOSS_PERCENTAGE = new BigDecimal("0.0003");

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
     * Extracts orders selected by {@link #getOrdersToExtract(List, BigDecimal)}.
     *
     * @param ordersToExtract orders to extract
     * @param exchangeInfo    exchange info
     */
    public void extractOrders(List<OrderWrapper> ordersToExtract, ExchangeInfo exchangeInfo) {
        logger.log("***** ***** Extracting " + ordersToExtract.size() + " orders ***** *****");
        ordersToExtract.forEach(order -> extractOrder(order, exchangeInfo));
    }

    /**
     * Selects orders to extract, so that small parts fit into half of free BTC. Each small part costs
     * estimated BTC needed for its rebuys, which grows with its loss. Running small parts are counted
     * first. When no small part is running, at least one order is extracted.
     *
     * @param orderWrappers all orders
     * @param myBtcBalance  my actual balance in BTC
     * @return orders to extract, sorted by order price percentage
     */
    public static List<OrderWrapper> getOrdersToExtract(List<OrderWrapper> orderWrappers, BigDecimal myBtcBalance) {
        List<OrderWrapper> runningSmallParts = getRunningSmallParts(orderWrappers);
        List<OrderWrapper> candidates = getCandidatesSortedByLoss(orderWrappers);
        BigDecimal budget = myBtcBalance.multiply(BTC_BALANCE_SHARE_FOR_SMALL_PARTS)
                                        .subtract(getEstimatedBtc(runningSmallParts));
        List<OrderWrapper> fittingOrders = getFirstOrdersFittingIntoBudget(candidates, budget);
        if (fittingOrders.isEmpty() && runningSmallParts.isEmpty()) {
            return candidates.stream()
                             .limit(1)
                             .toList();
        }
        return fittingOrders;
    }

    private static List<OrderWrapper> getRunningSmallParts(List<OrderWrapper> orderWrappers) {
        return orderWrappers.stream()
                            .filter(ExtractService::isSmallPart)
                            .toList();
    }

    private static List<OrderWrapper> getCandidatesSortedByLoss(List<OrderWrapper> orderWrappers) {
        return orderWrappers.stream()
                            .filter(ExtractService::canBeExtracted)
                            .sorted(Comparator.comparing(OrderWrapper::getOrderPricePercentage))
                            .toList();
    }

    // Every next candidate has higher loss, so it costs more and cannot fit when the previous one did not
    private static List<OrderWrapper> getFirstOrdersFittingIntoBudget(List<OrderWrapper> candidates,
                                                                      BigDecimal budget) {
        long numberOfFittingOrders = IntStream.rangeClosed(1, candidates.size())
                                              .filter(count -> fitsIntoBudget(candidates.subList(0, count), budget))
                                              .count();
        return candidates.subList(0, (int) numberOfFittingOrders);
    }

    private static boolean fitsIntoBudget(List<OrderWrapper> orders, BigDecimal budget) {
        return getEstimatedBtc(orders).compareTo(budget) <= 0;
    }

    private static BigDecimal getEstimatedBtc(List<OrderWrapper> smallParts) {
        return smallParts.stream()
                         .map(ExtractService::getEstimatedBtcForSmallPart)
                         .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    /**
     * Checks whether the order can be extracted.
     *
     * @param orderWrapper order to evaluate
     * @return true if order is big enough, its order price percentage is low enough and it is not going to be split
     */
    public static boolean canBeExtracted(OrderWrapper orderWrapper) {
        return !isSmallPart(orderWrapper)
               && orderWrapper.getOrderPricePercentage().compareTo(MAX_ORDER_PRICE_PERCENTAGE_TO_EXTRACT) < 0
               && !isGoingToBeSplit(orderWrapper)
               // Small part has the same price as the order, so it could be rebought only with min profit
               && orderWrapper.hasMinProfit();
    }

    // Split is more important, extracting would hide the rest of the order from split
    private static boolean isGoingToBeSplit(OrderWrapper orderWrapper) {
        return orderWrapper.getOrderPricePercentage().compareTo(MIN_ORDER_PRICE_PERCENTAGE_TO_SPLIT) > 0
               && SplitService.hasEnoughBtcAmountToSplit(orderWrapper);
    }

    // Every visible order up to this amount is small part, also small order created by split
    private static boolean isSmallPart(OrderWrapper orderWrapper) {
        return orderWrapper.getOrderBtcAmount().compareTo(MIN_ORDER_BTC_AMOUNT_TO_EXTRACT) <= 0;
    }

    private static BigDecimal getEstimatedBtcForSmallPart(OrderWrapper orderWrapper) {
        return orderWrapper.getOrderPricePercentage()
                           .max(BigDecimal.ZERO)
                           .multiply(ESTIMATED_BTC_PER_LOSS_PERCENTAGE);
    }

    private void extractOrder(OrderWrapper orderToExtract, ExchangeInfo exchangeInfo) {
        binanceAdapter.cancelOrder(orderToExtract);
        SymbolInfo symbolInfo = exchangeInfo.getSymbolInfo(orderToExtract.getOrder().getSymbol());
        binanceAdapter.extractTwoSellOrders(symbolInfo, orderToExtract);
    }
}
