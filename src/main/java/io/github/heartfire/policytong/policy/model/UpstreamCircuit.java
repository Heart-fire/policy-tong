package io.github.heartfire.policytong.policy.model;

import java.time.Duration;

public final class UpstreamCircuit {
    public record Permit(long epoch, boolean probe) { }

    private final int threshold;
    private final long cooldownNanos;
    private int failures;
    private long epoch;
    private long openedAt;
    private boolean open;
    private boolean probing;

    public UpstreamCircuit(int threshold, Duration cooldown) {
        this.threshold = threshold;
        this.cooldownNanos = cooldown.toNanos();
    }

    public synchronized Permit acquire() {
        if (!open) return new Permit(epoch, false);
        if (probing || System.nanoTime() - openedAt < cooldownNanos) return null;
        probing = true;
        return new Permit(epoch, true);
    }

    public synchronized void finish(Permit permit, boolean success, boolean retryable) {
        if (permit.epoch() != epoch) return;
        if (success) {
            failures = 0;
            open = false;
            probing = false;
            if (permit.probe()) epoch++;
        } else if (retryable && (permit.probe() || ++failures >= threshold)) {
            open = true;
            openedAt = System.nanoTime();
            probing = false;
            epoch++;
        } else if (permit.probe()) {
            probing = false;
        }
    }
}
