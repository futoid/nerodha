package com.broker.engine.book;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.broker.engine.domain.Order;
import com.broker.engine.domain.Side;
import com.broker.engine.domain.Trade;
import java.util.ArrayList;
import java.util.List;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.constraints.IntRange;
import org.junit.jupiter.api.Test;

class ReplayTest {

    // ---- the input log: everything the engine is ever told ----

    sealed interface Event permits Submit, Cancel {}
    record Submit(Order order) implements Event {}
    record Cancel(long orderId) implements Event {}

    record Raw(int kind, Side side, boolean market, int price, int qty, int pick) {}
    record Outcome(List<Trade> trades, List<String> book) {}

    private static List<Trade> play(MatchingEngine engine, List<Event> events) {
        List<Trade> trades = new ArrayList<>();
        for (Event e : events) {
            switch (e) {
                case Submit s -> trades.addAll(engine.submit(s.order()));
                case Cancel c -> engine.cancel(c.orderId());
            }
        }
        return trades;
    }

    private static Outcome run(List<Event> log) {
        MatchingEngine engine = new MatchingEngine("AAPL");
        List<Trade> trades = play(engine, log);
        return new Outcome(trades, engine.book().snapshot());
    }

    // ---- a hand-checkable session ----

    @Test
    void aFixedSessionReplaysIdentically() {
        List<Event> log = List.of(
                new Submit(Order.limit(1, 1, "AAPL", Side.SELL, 10_000, 100)),
                new Submit(Order.limit(2, 1, "AAPL", Side.SELL, 10_005, 50)),
                new Submit(Order.limit(3, 1, "AAPL", Side.BUY, 9_995, 80)),
                new Submit(Order.limit(4, 1, "AAPL", Side.BUY, 10_000, 30)),   // trades 30 with order 1
                new Cancel(3),
                new Submit(Order.market(5, 1, "AAPL", Side.BUY, 90)),          // 70 from order 1, 20 from order 2
                new Cancel(2),
                new Submit(Order.limit(6, 1, "AAPL", Side.SELL, 9_990, 20)));  // nothing to match, rests

        Outcome first = run(log);
        Outcome second = run(log);

        assertEquals(first, second);
        assertEquals(3, first.trades().size());
        assertEquals(List.of("ASK 9990", "6:20"), first.book());
    }

    // ---- random logs ----

    @Provide
    Arbitrary<List<Event>> eventLists() {
        return Combinators.combine(
                        Arbitraries.integers().between(1, 10),                     // kind: 1-2 means cancel
                        Arbitraries.of(Side.values()),
                        Arbitraries.integers().between(1, 10).map(i -> i == 1),    // ~10% market orders
                        Arbitraries.integers().between(9_990, 10_010),
                        Arbitraries.integers().between(1, 50),
                        Arbitraries.integers().between(0, 10_000))
                .as(Raw::new)
                .list().ofMinSize(1).ofMaxSize(200)
                .map(ReplayTest::toEvents);
    }

    private static List<Event> toEvents(List<Raw> raws) {
        List<Event> events = new ArrayList<>();
        long nextId = 1;
        for (Raw r : raws) {
            if (r.kind() <= 2 && nextId > 1) {
                events.add(new Cancel(1 + (r.pick() % (nextId - 1))));
            } else {
                long id = nextId++;
                Order o = r.market()
                        ? Order.market(id, 1, "AAPL", r.side(), r.qty())
                        : Order.limit(id, 1, "AAPL", r.side(), r.price(), r.qty());
                events.add(new Submit(o));
            }
        }
        return events;
    }

    @Property(tries = 1000)
    void sameLogAlwaysGivesTheSameTradesAndBook(@ForAll("eventLists") List<Event> log) {
        assertEquals(run(log), run(log));
    }

    @Property(tries = 1000)
    void anEngineRebuiltFromTheLogBehavesLikeTheOriginal(
            @ForAll("eventLists") List<Event> log,
            @ForAll @IntRange(min = 0, max = 100) int percent) {

        int split = log.size() * percent / 100;
        List<Event> before = log.subList(0, split);
        List<Event> after = log.subList(split, log.size());

        MatchingEngine live = new MatchingEngine("AAPL");
        MatchingEngine recovered = new MatchingEngine("AAPL");     // "crash", then rebuild from the log

        assertEquals(play(live, before), play(recovered, before));
        assertEquals(live.book().snapshot(), recovered.book().snapshot());

        // and both keep behaving the same afterwards, including trade ids
        assertEquals(play(live, after), play(recovered, after));
        assertEquals(live.book().snapshot(), recovered.book().snapshot());
    }
}