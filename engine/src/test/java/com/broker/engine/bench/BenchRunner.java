package com.broker.engine.bench;

import org.openjdk.jmh.runner.Runner;
import org.openjdk.jmh.runner.options.Options;
import org.openjdk.jmh.runner.options.OptionsBuilder;

public class BenchRunner {
    public static void main(String[] args) throws Exception {
        Options opt = new OptionsBuilder()
                .include(EngineBenchmark.class.getSimpleName())
                .build();
        new Runner(opt).run();
    }
}