package com.broker.engine.book;

import static org.junit.jupiter.api.Assertions.*;

import com.broker.engine.domain.Order;
import com.broker.engine.domain.Prices;
import com.broker.engine.domain.Side;
import com.broker.engine.domain.Trade;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class PartialFillAndCancelTest {
    private MatchingEngine engine;

    @BeforeEach
    void setUp() { engine = new MatchingEngine("AAPL"); }

    private static Order buy(long id, String px, long qty) {
        return Order.limit(id, 7, "AAPL", Side.BUY, Prices.toTicks(px), qty);
    }

    private static Order sell(long id, String px, long qty) {
        return Order.limit(id, 8, "AAPL", Side.SELL, Prices.toTicks(px), qty);
    }

    @Test
    void cancellingAPartiallyFilledOrderRemovesOnlyTheRemainder() {
        engine.submit(sell(1, "150.00", 100));
        engine.submit(buy(2, "150.00", 30));
        assertEquals(70, engine.book().quantityAt(Side.SELL, 15000));

        assertTrue(engine.cancel(1));

        assertEquals(0, engine.book().quantityAt(Side.SELL, 15000));
        assertEquals(0, engine.book().orderCount());
        assertTrue(engine.book().bestAsk().isEmpty());
    }

    @Test
    void aggressorRemainderRestsAndCanBeCancelled() {
        engine.submit(sell(1, "150.00", 50));
        engine.submit(buy(2, "150.00", 100));
        assertEquals(50, engine.book().remainingOf(2).getAsLong());

        assertTrue(engine.cancel(2));

        assertEquals(0, engine.book().orderCount());
        assertTrue(engine.book().bestBid().isEmpty());
    }

    @Test
    void partiallyFilledRestingOrderKeepsItsPlaceInTheQueue() {
        engine.submit(sell(1, "150.00", 100));
        engine.submit(sell(2, "150.00", 100));
        engine.submit(buy(3, "150.00", 30));                       // takes 30 from order 1

        List<Trade> trades = engine.submit(buy(4, "150.00", 80));

        assertEquals(2, trades.size());
        assertEquals(1, trades.get(0).sellOrderId());
        assertEquals(70, trades.get(0).quantity());                // order 1's remainder, not its original 100
        assertEquals(2, trades.get(1).sellOrderId());
        assertEquals(10, trades.get(1).quantity());
        assertEquals(90, engine.book().remainingOf(2).getAsLong());
    }

    @Test
    void cancellingOneOfTwoAtALevelUpdatesTheTotalAndTheFront() {
        engine.submit(buy(1, "150.00", 10));
        engine.submit(buy(2, "150.00", 20));

        assertTrue(engine.cancel(1));

        assertEquals(20, engine.book().quantityAt(Side.BUY, 15000));
        assertEquals(2, engine.book().peekBest(Side.BUY).order().id());
    }

    @Test
    void fullFillOfTheBestLevelPromotesTheNextLevel() {
        engine.submit(sell(1, "150.00", 10));
        engine.submit(sell(2, "150.25", 10));
        engine.submit(buy(3, "150.00", 10));

        assertEquals(15025, engine.book().bestAsk().getAsLong());
        assertEquals(1, engine.book().levelCount(Side.SELL));
    }

    @Test
    void cancelledOrderCanNotBeMatched() {
        engine.submit(sell(1, "150.00", 10));
        engine.cancel(1);

        List<Trade> trades = engine.submit(buy(2, "150.00", 10));

        assertTrue(trades.isEmpty());
        assertEquals(10, engine.book().remainingOf(2).getAsLong());
    }

    /** Characterization test: documents today's behavior, which is a known gap. */
    @Test
    void idIsReusableOnceAnOrderHasLeftTheBook() {
        engine.submit(sell(1, "150.00", 10));
        engine.submit(buy(2, "150.00", 10));                       // order 1 fully filled and gone

        assertDoesNotThrow(() -> engine.submit(sell(1, "151.00", 5)));
    }
}