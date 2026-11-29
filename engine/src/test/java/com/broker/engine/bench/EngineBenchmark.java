package com.broker.engine.bench;

import com.broker.engine.book.MatchingEngine;
import com.broker.engine.domain.Order;
import com.broker.engine.domain.Side;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.*;

@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(2)
@State(Scope.Thread)
public class EngineBenchmark {
    static final int N = 10_000;

    @Param({"20", "2000"})
    public int priceLevels;

    Order[] crossing;      // buys and sells drawn from the same price band: lots of trades
    Order[] restingOnly;   // buys far below sells: nothing ever matches

    @Setup(Level.Trial)
    public void setUp() {
        Random rnd = new Random(42);   // fixed seed: every run sees the same orders
        crossing = new Order[N];
        restingOnly = new Order[N];
        for (int i = 0; i < N; i++) {
            long id = i + 1;
            Side side = rnd.nextBoolean() ? Side.BUY : Side.SELL;
            long qty = 1 + rnd.nextInt(50);
            crossing[i] = Order.limit(id, 1, "AAPL", side, 100_000 + rnd.nextInt(priceLevels), qty);
            long restPrice = side == Side.BUY
                    ? 90_000 - rnd.nextInt(priceLevels)
                    : 110_000 + rnd.nextInt(priceLevels);
            restingOnly[i] = Order.limit(id, 1, "AAPL", side, restPrice, qty);
        }
    }

    /** Realistic flow: orders that rest, partially fill, sweep and cross. */
    @Benchmark
    @OperationsPerInvocation(N)
    public long mixedFlow() {
        MatchingEngine engine = new MatchingEngine("AAPL");
        long trades = 0;
        for (Order o : crossing) trades += engine.submit(o).size();
        return trades;                      // returning a value stops the JIT from deleting the work
    }

    /** Pure insertion cost: TreeMap + LinkedHashMap + HashMap, no matching. */
    @Benchmark
    @OperationsPerInvocation(N)
    public int restOnly() {
        MatchingEngine engine = new MatchingEngine("AAPL");
        for (Order o : restingOnly) engine.submit(o);
        return engine.book().orderCount();
    }

    /** Insert everything, then cancel everything. Counts as 2 operations per order. */
    @Benchmark
    @OperationsPerInvocation(2 * N)
    public int restAndCancel() {
        MatchingEngine engine = new MatchingEngine("AAPL");
        for (Order o : restingOnly) engine.submit(o);
        for (int id = 1; id <= N; id++) engine.cancel(id);
        return engine.book().orderCount();  // 0
    }
}