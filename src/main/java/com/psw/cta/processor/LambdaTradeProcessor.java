package com.psw.cta.processor;

import static com.psw.cta.utils.Constants.ASSET_BTC;
import static com.psw.cta.utils.Constants.MIN_ORDER_PRICE_PERCENTAGE_TO_SPLIT;
import static java.math.BigDecimal.ZERO;

import com.amazonaws.services.lambda.runtime.LambdaLogger;
import com.psw.cta.adapter.BinanceAdapter;
import com.psw.cta.dto.Crypto;
import com.psw.cta.dto.OrderWrapper;
import com.psw.cta.dto.binance.ExchangeInfo;
import com.psw.cta.dto.binance.Order;
import com.psw.cta.service.AcquireService;
import com.psw.cta.service.CancelService;
import com.psw.cta.service.CryptoService;
import com.psw.cta.service.ExtractService;
import com.psw.cta.service.ForbiddenPairsService;
import com.psw.cta.service.RepeatTradingService;
import com.psw.cta.service.SplitService;
import java.math.BigDecimal;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * Trade service for AWS lambda that processes cryptocurrency trading operations.
 * Handles splitting, acquiring, repeating, extracting and canceling trade orders
 * based on various market conditions and trading rules.
 */
public class LambdaTradeProcessor extends MainTradeProcessor {

    private static final BigDecimal MIN_BTC_BALANCE_TO_EXTRACT = new BigDecimal("0.0002");
    private static final BigDecimal MIN_ORDER_PRICE_PERCENTAGE_TO_REBUY_HIGH_LOSS = new BigDecimal("30");
    private static final BigDecimal MIN_ORDER_PRICE_PERCENTAGE_TO_SELL_FORBIDDEN_ORDER = new BigDecimal("45");
    private static final BigDecimal MIN_ORDER_PRICE_PERCENTAGE_OF_ALL_ORDERS_TO_SPLIT = new BigDecimal("20");
    private static final BigDecimal MIN_BTC_TO_ORDERS_RATIO_TO_REBUY_ALL = new BigDecimal("3");
    // 6 minutes in hours, orders rebought by the same rebuy of all orders are closer to each other
    private static final BigDecimal MAX_ACTUAL_TIME_DIFFERENCE_OF_ONE_REBUY_ALL = new BigDecimal("0.1");
    private static final BigDecimal HOURS_IN_DAY = new BigDecimal("24");
    // Rebought extracted part must grow over this amount before it can be extracted again
    private static final BigDecimal MIN_ORDER_BTC_AMOUNT_TO_EXTRACT = new BigDecimal("0.0005");
    private static final BigDecimal MAX_ORDER_PRICE_PERCENTAGE_TO_EXTRACT = new BigDecimal("20");
    // Half of free BTC can be used by small parts, the rest stays for rebuying of bigger orders
    private static final BigDecimal BTC_BALANCE_SHARE_FOR_SMALL_PARTS = new BigDecimal("0.5");
    // Small part needs more rebuys with higher loss, every rebuy doubles its amount
    private static final BigDecimal ESTIMATED_BTC_PER_LOSS_PERCENTAGE = new BigDecimal("0.0003");

    private final LambdaLogger logger;
    private final CryptoService cryptoService;
    private final SplitService splitService;
    private final AcquireService acquireService;
    private final RepeatTradingService repeatTradingService;
    private final ExtractService extractService;
    private final CancelService cancelService;
    private final ForbiddenPairsService forbiddenPairsService;
    private List<String> allForbiddenPairs;
    private List<Crypto> loadedCryptos;

    /**
     * Constructs a new LambdaTradeProcessor with the specified dependencies.
     *
     * @param binanceAdapter         service for executing Binance API operations
     * @param cryptoService        processor for handling cryptocurrency operations
     * @param splitService         processor for splitting trade orders
     * @param acquireService       processor for acquiring new cryptocurrencies
     * @param repeatTradingService processor for handling repeated trading operations
     * @param extractService       processor for extracting trade orders
     * @param cancelService        processor for canceling trade orders
     * @param forbiddenPairsService provider of trading pairs that are forbidden for trading
     * @param logger                 lambda logger for logging operations
     */
    public LambdaTradeProcessor(BinanceAdapter binanceAdapter,
                                CryptoService cryptoService,
                                SplitService splitService,
                                AcquireService acquireService,
                                RepeatTradingService repeatTradingService,
                                ExtractService extractService,
                                CancelService cancelService,
                                ForbiddenPairsService forbiddenPairsService,
                                LambdaLogger logger) {
        super(binanceAdapter);
        this.cryptoService = cryptoService;
        this.splitService = splitService;
        this.acquireService = acquireService;
        this.repeatTradingService = repeatTradingService;
        this.extractService = extractService;
        this.cancelService = cancelService;
        this.logger = logger;
        this.forbiddenPairsService = forbiddenPairsService;
    }

    /**
     * Trade crypto orders.
     *
     * @param openOrders           list of currently open orders
     * @param totalAmounts         map of all amounts
     * @param myBtcBalance         current BTC amount
     * @param actualBalance        actual balance
     * @param exchangeInfo         exchange trading rules and symbol information
     * @param uniqueOpenOrdersSize number of unique open orders
     * @param minOpenOrders        minimum of open orders
     */
    @Override
    public void trade(List<Order> openOrders,
                      Map<String, BigDecimal> totalAmounts,
                      BigDecimal myBtcBalance,
                      BigDecimal actualBalance,
                      ExchangeInfo exchangeInfo,
                      long uniqueOpenOrdersSize,
                      int minOpenOrders) {
        loadedCryptos = null;
        allForbiddenPairs = forbiddenPairsService.getAllForbiddenPairs();
        Set<String> forbiddenOrderSymbols = getForbiddenOrderSymbols(openOrders);
        BigDecimal ordersAmount = totalAmounts.values()
                                              .stream()
                                              .reduce(ZERO, BigDecimal::add);
        List<OrderWrapper> orderWrappers = getOrderWrapperStream(openOrders,
                                                                 myBtcBalance,
                                                                 actualBalance,
                                                                 totalAmounts)
            .toList();
        if (!forbiddenOrderSymbols.isEmpty()) {
            logger.log("***** ***** Handling first forbidden order ***** *****");
            forbiddenOrderSymbols.stream()
                                 .findFirst()
                                 .ifPresent(symbol -> handleForbiddenOrder(totalAmounts,
                                                                           exchangeInfo,
                                                                           symbol,
                                                                           orderWrappers));
            return;
        }
        Set<String> existingSymbols = new HashSet<>(totalAmounts.keySet());
        if (shouldAcquireNewCryptos(uniqueOpenOrdersSize, minOpenOrders)) {
            List<String> acquiredSymbols = acquireNewCryptos(exchangeInfo, existingSymbols);
            if (!acquiredSymbols.isEmpty()) {
                return;
            }
            logger.log("No new crypto acquired, continuing with other trades");
        }
        List<OrderWrapper> ordersToExtract = getOrdersToExtract(orderWrappers, myBtcBalance);
        if (shouldRebuyAllOrders(orderWrappers, myBtcBalance, ordersAmount)) {
            repeatTradingService.rebuyAllOrders(orderWrappers, exchangeInfo);
        } else if (shouldRebuyOrderWithHighPricePercentage(orderWrappers, myBtcBalance)) {
            orderWrappers.stream()
                         .filter(ow -> canRebuyOrderWithHighLoss(ow, myBtcBalance))
                         .findFirst()
                         .ifPresent(ow -> repeatTradingService.rebuySingleOrder(
                             ow,
                             (service, wrapper) -> service.getMyBalance(ASSET_BTC)
                                                          .compareTo(wrapper.getNeededBtcAmount()) > 0,
                             exchangeInfo));
        } else if (shouldRebuyAnyOrder(orderWrappers, myBtcBalance)) {
            repeatTradingService.rebuyOrders(orderWrappers, myBtcBalance, exchangeInfo);
        } else if (shouldSplitOrderWithLowestOrderPrice(orderWrappers)) {
            splitService.splitOrderWithLowestOrderPrice(orderWrappers,
                                                        exchangeInfo,
                                                        getCryptos(exchangeInfo),
                                                        existingSymbols);
        } else if (!ordersToExtract.isEmpty()) {
            extractService.extractOrders(ordersToExtract, exchangeInfo);
        } else if (haveOrdersToSplitByOrderPricePercentage(orderWrappers)) {
            splitService.splitOrdersWithOrderPricePercGreaterThen10(orderWrappers,
                                                                    exchangeInfo,
                                                                    getCryptos(exchangeInfo),
                                                                    existingSymbols);
        } else if (shouldCancelTrade(orderWrappers, myBtcBalance)) {
            cancelService.cancelTrade(orderWrappers, exchangeInfo);
        }
    }

    private List<String> acquireNewCryptos(ExchangeInfo exchangeInfo, Set<String> existingSymbols) {
        BigDecimal myBalance = binanceAdapter.getMyBalance(ASSET_BTC);
        if (!acquireService.haveBalanceForInitialTrading(myBalance)) {
            return List.of();
        }
        List<String> acquiredSymbols = acquireService.initTrading(getCryptos(exchangeInfo), existingSymbols);
        existingSymbols.addAll(acquiredSymbols);
        return acquiredSymbols;
    }

    private List<Crypto> getCryptos(ExchangeInfo exchangeInfo) {
        if (loadedCryptos == null) {
            loadedCryptos = cryptoService.getCryptos(exchangeInfo, allForbiddenPairs);
        }
        return loadedCryptos;
    }

    private Set<String> getForbiddenOrderSymbols(List<Order> openOrders) {
        return openOrders.stream()
                         .map(Order::getSymbol)
                         .filter(allForbiddenPairs::contains)
                         .collect(Collectors.toSet());
    }

    private void handleForbiddenOrder(Map<String, BigDecimal> totalAmounts,
                                      ExchangeInfo exchangeInfo,
                                      String symbol,
                                      List<OrderWrapper> orderWrappers) {
        OrderWrapper forbiddenOrder = orderWrappers.stream()
                                                   .filter(orderWrapper -> orderWrapper.getOrder()
                                                                                       .getSymbol()
                                                                                       .equals(symbol))
                                                   .findFirst()
                                                   .orElseThrow();
        logger.log("Forbidden order:" + forbiddenOrder);
        if (forbiddenOrder.getOrderPricePercentage()
                          .compareTo(MIN_ORDER_PRICE_PERCENTAGE_TO_SELL_FORBIDDEN_ORDER) < 0) {
            List<Crypto> cryptos = getCryptos(exchangeInfo);
            if (splitService.hasCryptosToBuy(cryptos, totalAmounts.keySet())) {
                splitService.splitCancelledOrder(orderWrappers, symbol, exchangeInfo, cryptos, totalAmounts.keySet());
            } else {
                logger.log("No crypto to split into, selling order " + symbol);
                cancelService.cancelAndSell(forbiddenOrder, exchangeInfo);
            }
        } else {
            cancelService.cancelAndSell(forbiddenOrder, exchangeInfo);
        }
    }

    private boolean shouldSplitOrderWithLowestOrderPrice(List<OrderWrapper> orderWrappers) {
        return !orderWrappers.isEmpty()
               && allOrdersHaveHighOrderPricePercentage(orderWrappers)
               && allOlderThanDay(orderWrappers)
               && orderWrappers.stream().anyMatch(SplitService::hasEnoughBtcAmountToSplit);
    }

    private boolean allOrdersHaveHighOrderPricePercentage(List<OrderWrapper> orderWrappers) {
        return orderWrappers.stream()
                            .map(OrderWrapper::getOrderPricePercentage)
                            .allMatch(percentage -> percentage.compareTo(
                                MIN_ORDER_PRICE_PERCENTAGE_OF_ALL_ORDERS_TO_SPLIT) > 0);
    }

    private boolean shouldAcquireNewCryptos(long uniqueOpenOrdersSize, long minOpenOrders) {
        return uniqueOpenOrdersSize <= minOpenOrders;
    }

    private boolean shouldRebuyAllOrders(List<OrderWrapper> orderWrappers,
                                         BigDecimal myBtcBalance,
                                         BigDecimal ordersAmount) {
        return haveMuchMoreBtcThanOrders(myBtcBalance, ordersAmount)
               && !wereAllOrdersToRebuyReboughtTogether(orderWrappers);
    }

    private boolean haveMuchMoreBtcThanOrders(BigDecimal myBtcBalance, BigDecimal ordersAmount) {
        return myBtcBalance.compareTo(ordersAmount.multiply(MIN_BTC_TO_ORDERS_RATIO_TO_REBUY_ALL)) > 0;
    }

    // Orders were rebought by the last rebuy of all orders, rebuying them again would double them every run
    private boolean wereAllOrdersToRebuyReboughtTogether(List<OrderWrapper> orderWrappers) {
        List<BigDecimal> actualTimes = orderWrappers.stream()
                                                    .filter(OrderWrapper::hasMinProfit)
                                                    .map(OrderWrapper::getActualWaitingTime)
                                                    .toList();
        if (actualTimes.isEmpty()) {
            return true;
        }
        BigDecimal actualTimeDifference = Collections.max(actualTimes).subtract(Collections.min(actualTimes));
        return actualTimeDifference.compareTo(MAX_ACTUAL_TIME_DIFFERENCE_OF_ONE_REBUY_ALL) < 0;
    }

    private boolean shouldRebuyAnyOrder(List<OrderWrapper> orderWrappers, BigDecimal myBtcBalance) {
        return orderWrappers.stream()
                            .anyMatch(
                                orderWrapper -> repeatTradingService.shouldBeRebought(orderWrapper,
                                                                                      myBtcBalance));
    }

    // No age check: small parts are extracted only up to the budget, running small parts are counted too
    private List<OrderWrapper> getOrdersToExtract(List<OrderWrapper> orderWrappers, BigDecimal myBtcBalance) {
        if (myBtcBalance.compareTo(MIN_BTC_BALANCE_TO_EXTRACT) < 0) {
            return List.of();
        }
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

    // Every next candidate has higher loss, so it costs more and cannot fit when the previous one did not
    private List<OrderWrapper> getFirstOrdersFittingIntoBudget(List<OrderWrapper> candidates,
                                                               BigDecimal budget) {
        long numberOfFittingOrders = IntStream.rangeClosed(1, candidates.size())
                                              .filter(count -> fitsIntoBudget(candidates.subList(0, count), budget))
                                              .count();
        return candidates.subList(0, (int) numberOfFittingOrders);
    }

    private List<OrderWrapper> getRunningSmallParts(List<OrderWrapper> orderWrappers) {
        return orderWrappers.stream()
                            .filter(this::isSmallPart)
                            .toList();
    }

    private List<OrderWrapper> getCandidatesSortedByLoss(List<OrderWrapper> orderWrappers) {
        return orderWrappers.stream()
                            .filter(this::canBeExtracted)
                            .sorted(Comparator.comparing(OrderWrapper::getOrderPricePercentage))
                            .toList();
    }

    private boolean fitsIntoBudget(List<OrderWrapper> orders, BigDecimal budget) {
        return getEstimatedBtc(orders).compareTo(budget) <= 0;
    }

    private BigDecimal getEstimatedBtc(List<OrderWrapper> smallParts) {
        return smallParts.stream()
                         .map(this::getEstimatedBtcForSmallPart)
                         .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private boolean canBeExtracted(OrderWrapper orderWrapper) {
        return !isSmallPart(orderWrapper)
               && orderWrapper.getOrderPricePercentage().compareTo(MAX_ORDER_PRICE_PERCENTAGE_TO_EXTRACT) < 0
               && !isGoingToBeSplit(orderWrapper)
               // Small part has the same price as the order, so it could be rebought only with min profit
               && orderWrapper.hasMinProfit();
    }

    // Split is more important, extracting would hide the rest of the order from split
    private boolean isGoingToBeSplit(OrderWrapper orderWrapper) {
        return orderWrapper.getOrderPricePercentage().compareTo(MIN_ORDER_PRICE_PERCENTAGE_TO_SPLIT) > 0
               && SplitService.hasEnoughBtcAmountToSplit(orderWrapper);
    }

    // Every visible order up to this amount is small part, also small order created by split
    private boolean isSmallPart(OrderWrapper orderWrapper) {
        return orderWrapper.getOrderBtcAmount().compareTo(MIN_ORDER_BTC_AMOUNT_TO_EXTRACT) <= 0;
    }

    private BigDecimal getEstimatedBtcForSmallPart(OrderWrapper orderWrapper) {
        return orderWrapper.getOrderPricePercentage()
                           .max(BigDecimal.ZERO)
                           .multiply(ESTIMATED_BTC_PER_LOSS_PERCENTAGE);
    }

    private boolean shouldRebuyOrderWithHighPricePercentage(List<OrderWrapper> orderWrappers,
                                                            BigDecimal myBtcBalance) {
        return orderWrappers.stream()
                            .anyMatch(ow -> canRebuyOrderWithHighLoss(ow, myBtcBalance));
    }

    private boolean canRebuyOrderWithHighLoss(OrderWrapper orderWrapper, BigDecimal myBtcBalance) {
        return orderWrapper.getOrderPricePercentage().compareTo(MIN_ORDER_PRICE_PERCENTAGE_TO_REBUY_HIGH_LOSS) > 0
               && myBtcBalance.compareTo(orderWrapper.getNeededBtcAmount()) > 0;
    }

    private boolean haveOrdersToSplitByOrderPricePercentage(List<OrderWrapper> orderWrappers) {
        return orderWrappers.stream()
                            .anyMatch(ow -> ow.getOrderPricePercentage()
                                              .compareTo(MIN_ORDER_PRICE_PERCENTAGE_TO_SPLIT) > 0
                                            && SplitService.hasEnoughBtcAmountToSplit(ow));
    }

    private boolean shouldCancelTrade(List<OrderWrapper> orderWrappers, BigDecimal myBtcBalance) {
        return allOlderThanDay(orderWrappers)
               && allRemainWaitingTimeLessThanZero(orderWrappers)
               && allNeededBtcAmountBiggerThanMyBtcBalance(orderWrappers, myBtcBalance);
    }

    private boolean allOlderThanDay(List<OrderWrapper> orderWrappers) {
        return orderWrappers.stream()
                            .allMatch(orderWrapper -> orderWrapper.getActualWaitingTime()
                                                                  .compareTo(HOURS_IN_DAY) > 0);
    }

    private boolean allRemainWaitingTimeLessThanZero(List<OrderWrapper> orderWrappers) {
        return orderWrappers.stream()
                            .map(OrderWrapper::getRemainWaitingTime)
                            .allMatch(time -> time.compareTo(ZERO) < 0);
    }

    private boolean allNeededBtcAmountBiggerThanMyBtcBalance(List<OrderWrapper> orderWrappers,
                                                             BigDecimal myBtcBalance) {
        return orderWrappers.stream()
                            .map(OrderWrapper::getNeededBtcAmount)
                            .allMatch(orderBtcAmount -> orderBtcAmount.compareTo(myBtcBalance) > 0);
    }
}
