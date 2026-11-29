package com.broker.engine.book;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.broker.engine.domain.Order;
import com.broker.engine.domain.OrderType;
import com.broker.engine.domain.Side;
import com.broker.engine.domain.Trade;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.Tuple;

class MatchingPropertiesTest {

    // ---- what jqwik generates: a list of random actions ----

    record Spec(Side side, boolean market, int price, int qty) {}

    sealed interface Action permits Submit, Cancel {}
    record Submit(Spec spec) implements Action {}
    record Cancel(int pick) implements Action {}

    @Provide
    Arbitrary<List<Action>> actionLists() {
        Arbitrary<Action> submit = Combinators.combine(
                        Arbitraries.of(Side.values()),
                        Arbitraries.integers().between(1, 10).map(i -> i == 1),   // ~10% market orders
                        Arbitraries.integers().between(9_990, 10_010),            // narrow band: lots of crossing
                        Arbitraries.integers().between(1, 50))
                .as((side, market, price, qty) -> (Action) new Submit(new Spec(side, market, price, qty)));

        Arbitrary<Action> cancel =
                Arbitraries.integers().between(0, 10_000).map(i -> (Action) new Cancel(i));

        return Arbitraries.frequencyOf(Tuple.of(8, submit), Tuple.of(2, cancel))
                .list().ofMinSize(1).ofMaxSize(200);
    }

    // ---- a bookkeeper that runs actions and records everything ----

    private static final class Sim {
        final MatchingEngine engine = new MatchingEngine("AAPL");
        final Map<Long, Order> orders = new HashMap<>();
        final List<Long> ids = new ArrayList<>();
        final List<Trade> trades = new ArrayList<>();
        final List<List<Trade>> batches = new ArrayList<>();
        long nextId = 1;
        long submittedBuy, submittedSell, cancelledBuy, cancelledSell;
        long discardedBuy, discardedSell, tradedQty;

        void apply(Action a) {
            switch (a) {
                case Submit s -> submit(s.spec());
                case Cancel c -> cancel(c.pick());
            }
        }

        private void submit(Spec s) {
            long id = nextId++;
            Order o = s.market()
                    ? Order.market(id, 1, "AAPL", s.side(), s.qty())
                    : Order.limit(id, 1, "AAPL", s.side(), s.price(), s.qty());
            orders.put(id, o);
            ids.add(id);
            if (s.side() == Side.BUY) submittedBuy += s.qty(); else submittedSell += s.qty();

            List<Trade> t = engine.submit(o);
            batches.add(t);
            trades.addAll(t);
            long filled = t.stream().mapToLong(Trade::quantity).sum();
            tradedQty += filled;

            if (s.market()) {                       // a market order's unfilled part vanishes
                long lost = s.qty() - filled;
                if (s.side() == Side.BUY) discardedBuy += lost; else discardedSell += lost;
            }
        }

        private void cancel(int pick) {
            if (ids.isEmpty()) return;
            long id = ids.get(pick % ids.size());
            OptionalLong remaining = engine.book().remainingOf(id);
            boolean cancelled = engine.cancel(id);
            assertEquals(remaining.isPresent(), cancelled, "cancel result must match whether it was resting");
            if (cancelled) {
                if (orders.get(id).side() == Side.BUY) cancelledBuy += remaining.getAsLong();
                else cancelledSell += remaining.getAsLong();
            }
        }

        long restingQuantity(Side side) {
            long sum = 0;
            for (long id : ids) {
                if (orders.get(id).side() != side) continue;
                OptionalLong r = engine.book().remainingOf(id);
                if (r.isPresent()) sum += r.getAsLong();
            }
            return sum;
        }

        long restingIdOf(Trade t) {
            return t.aggressor() == Side.BUY ? t.sellOrderId() : t.buyOrderId();
        }
    }

    // ---- the four properties ----

    @Property(tries = 2000)
    void bookIsNeverCrossedAndStaysConsistent(@ForAll("actionLists") List<Action> actions) {
        Sim sim = new Sim();
        for (Action a : actions) {
            sim.apply(a);
            OrderBook book = sim.engine.book();
            if (book.bestBid().isPresent() && book.bestAsk().isPresent()) {
                assertTrue(book.bestBid().getAsLong() < book.bestAsk().getAsLong(),
                        "crossed book: bid " + book.bestBid().getAsLong() + " ask " + book.bestAsk().getAsLong());
            }
            book.checkInvariants();
        }
    }

    @Property(tries = 2000)
    void quantityIsConservedOnEachSide(@ForAll("actionLists") List<Action> actions) {
        Sim sim = new Sim();
        actions.forEach(sim::apply);

        assertEquals(sim.submittedBuy,
                sim.tradedQty + sim.restingQuantity(Side.BUY) + sim.cancelledBuy + sim.discardedBuy);
        assertEquals(sim.submittedSell,
                sim.tradedQty + sim.restingQuantity(Side.SELL) + sim.cancelledSell + sim.discardedSell);
    }

    @Property(tries = 2000)
    void tradesRespectLimitsAndUseTheRestingPrice(@ForAll("actionLists") List<Action> actions) {
        Sim sim = new Sim();
        actions.forEach(sim::apply);

        for (Trade t : sim.trades) {
            Order buy = sim.orders.get(t.buyOrderId());
            Order sell = sim.orders.get(t.sellOrderId());
            if (buy.type() == OrderType.LIMIT) assertTrue(t.priceTicks() <= buy.priceTicks());
            if (sell.type() == OrderType.LIMIT) assertTrue(t.priceTicks() >= sell.priceTicks());

            Order resting = t.aggressor() == Side.BUY ? sell : buy;
            assertEquals(resting.priceTicks(), t.priceTicks(), "must trade at the resting order's price");
        }
    }

    @Property(tries = 2000)
    void priceThenTimePriorityHoldsWithinEachBatch(@ForAll("actionLists") List<Action> actions) {
        Sim sim = new Sim();
        actions.forEach(sim::apply);

        for (List<Trade> batch : sim.batches) {
            for (int i = 1; i < batch.size(); i++) {
                Trade prev = batch.get(i - 1);
                Trade cur = batch.get(i);
                boolean betterPrice = cur.aggressor() == Side.BUY
                        ? cur.priceTicks() > prev.priceTicks()
                        : cur.priceTicks() < prev.priceTicks();
                boolean samePriceLaterArrival = cur.priceTicks() == prev.priceTicks()
                        && sim.restingIdOf(cur) > sim.restingIdOf(prev);
                assertTrue(betterPrice || samePriceLaterArrival,
                        "trades " + prev.id() + " then " + cur.id() + " broke price-time priority");
            }
        }
    }
}