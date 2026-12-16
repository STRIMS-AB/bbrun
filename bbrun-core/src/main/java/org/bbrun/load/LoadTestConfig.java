package org.bbrun.load;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

/**
 * A load test: the script, and either users that run it over and over ({@code users} with
 * {@code iterations}, {@code duration} or both), or rates ({@code rates}, runs a second, one step
 * of {@code step} after the other, each after a {@code warmUp} not counted, until {@code maxP99}, {@code maxFailedPercent} or the client's
 * {@code maxInFlight} says the system cannot take a step). {@code setup}, when given, runs once
 * before: what it leaves is what every run starts from, its cleanups run once at the end.
 */
public record LoadTestConfig(
        Path script,
        int users,
        int iterations,
        Duration duration,
        Duration rampUp,
        Path configPath,
        String environment,
        Path setup,
        List<Integer> rates,
        Duration step,
        Duration warmUp,
        Duration maxP99,
        double maxFailedPercent,
        int maxInFlight
) {

    public static final Duration DEFAULT_STEP = Duration.ofSeconds(60);
    public static final Duration DEFAULT_MAX_P99 = Duration.ofSeconds(1);
    public static final double DEFAULT_MAX_FAILED_PERCENT = 1.0;
    public static final int DEFAULT_MAX_IN_FLIGHT = 1_000;
    public static final Duration DEFAULT_WARM_UP = Duration.ofSeconds(10);

    public LoadTestConfig {
        if (script == null) {
            throw new IllegalArgumentException("script is required");
        }
        rates = rates != null ? List.copyOf(rates) : List.of();
        if (step == null) step = DEFAULT_STEP;
        if (warmUp == null) warmUp = DEFAULT_WARM_UP;
        if (warmUp.isNegative()) throw new IllegalArgumentException("warm-up must be positive or zero");
        if (maxP99 == null) maxP99 = DEFAULT_MAX_P99;
        if (maxInFlight <= 0) maxInFlight = DEFAULT_MAX_IN_FLIGHT;
        if (rates.isEmpty()) {
            if (users <= 0) {
                throw new IllegalArgumentException("users must be > 0");
            }
            if (iterations < 0) {
                throw new IllegalArgumentException("iterations must be >= 0");
            }
            if (iterations == 0 && duration == null) {
                throw new IllegalArgumentException("Provide --iterations, --duration, or both to bound the load test (or --rate)");
            }
        } else {
            for (int rate : rates) {
                if (rate <= 0) throw new IllegalArgumentException("a rate is a number of runs a second, above 0");
            }
            if (step.isNegative() || step.isZero()) throw new IllegalArgumentException("step must be positive");
        }
        if (duration != null && (duration.isNegative() || duration.isZero())) {
            throw new IllegalArgumentException("duration must be positive");
        }
        if (rampUp != null && rampUp.isNegative()) {
            throw new IllegalArgumentException("ramp-up must be positive or zero");
        }
        if (maxP99.isNegative() || maxP99.isZero()) {
            throw new IllegalArgumentException("max-p99 must be positive");
        }
        if (maxFailedPercent < 0 || maxFailedPercent > 100) {
            throw new IllegalArgumentException("max-failed is a percentage, 0 to 100");
        }
    }

    /** Runs at fixed rates, step after step, rather than users running over and over. */
    public boolean byRate() {
        return !rates.isEmpty();
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private Path script;
        private int users = 1;
        private int iterations;
        private Duration duration;
        private Duration rampUp;
        private Path configPath;
        private String environment;
        private Path setup;
        private List<Integer> rates = List.of();
        private Duration step;
        private Duration warmUp;
        private Duration maxP99;
        private double maxFailedPercent = DEFAULT_MAX_FAILED_PERCENT;
        private int maxInFlight = DEFAULT_MAX_IN_FLIGHT;

        public Builder script(Path script) {
            this.script = script;
            return this;
        }

        public Builder users(int users) {
            this.users = users;
            return this;
        }

        public Builder iterations(int iterations) {
            this.iterations = iterations;
            return this;
        }

        public Builder duration(Duration duration) {
            this.duration = duration;
            return this;
        }

        public Builder rampUp(Duration rampUp) {
            this.rampUp = rampUp;
            return this;
        }

        public Builder configPath(Path configPath) {
            this.configPath = configPath;
            return this;
        }

        public Builder environment(String environment) {
            this.environment = environment;
            return this;
        }

        public Builder setup(Path setup) {
            this.setup = setup;
            return this;
        }

        public Builder rates(List<Integer> rates) {
            this.rates = rates;
            return this;
        }

        public Builder step(Duration step) {
            this.step = step;
            return this;
        }

        public Builder warmUp(Duration warmUp) {
            this.warmUp = warmUp;
            return this;
        }

        public Builder maxP99(Duration maxP99) {
            this.maxP99 = maxP99;
            return this;
        }

        public Builder maxFailedPercent(double maxFailedPercent) {
            this.maxFailedPercent = maxFailedPercent;
            return this;
        }

        public Builder maxInFlight(int maxInFlight) {
            this.maxInFlight = maxInFlight;
            return this;
        }

        public LoadTestConfig build() {
            return new LoadTestConfig(script, users, iterations, duration, rampUp, configPath, environment,
                    setup, rates, step, warmUp, maxP99, maxFailedPercent, maxInFlight);
        }
    }
}
