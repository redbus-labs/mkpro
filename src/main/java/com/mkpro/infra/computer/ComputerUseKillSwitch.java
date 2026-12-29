package com.mkpro.infra.computer;

import com.mkpro.events.MkProEvent;
import com.mkpro.events.MkProEventBus;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Thread-safe latched emergency kill-switch and pause controller for Computer Use.
 *
 * <p>When tripped (manually via {@link #trip(String)} or automatically via the 8px screen-corner
 * physical failsafe {@link #checkCornerFailsafe(int, int, int, int)}), the latch remains tripped
 * permanently until {@link #reset()} is explicitly invoked by the operator.
 */
public class ComputerUseKillSwitch {

    public static final int CORNER_FAILSAFE_MARGIN_PX = 8;

    private static final ComputerUseKillSwitch INSTANCE = new ComputerUseKillSwitch();

    public static ComputerUseKillSwitch getInstance() {
        return INSTANCE;
    }

    private final AtomicBoolean tripped = new AtomicBoolean(false);
    private volatile String reason = "";
    private volatile long trippedAtMs = 0L;
    private final AtomicBoolean paused = new AtomicBoolean(false);

    public ComputerUseKillSwitch() {}

    /**
     * Permanently latches the emergency stop until {@link #reset()} is explicitly called.
     */
    public void trip(String reason) {
        String effectiveReason = (reason != null && !reason.isBlank()) ? reason.trim() : "Emergency stop triggered";
        this.reason = effectiveReason;
        this.trippedAtMs = System.currentTimeMillis();
        boolean newlyTripped = this.tripped.compareAndSet(false, true);
        if (newlyTripped && MkProEventBus.INSTANCE != null) {
            MkProEventBus.INSTANCE.emit(MkProEvent.computerControlState("TRIPPED", effectiveReason));
        }
    }

    /**
     * Explicitly clears a tripped kill-switch and any pause state.
     */
    public void reset() {
        boolean wasTripped = this.tripped.getAndSet(false);
        boolean wasPaused = this.paused.getAndSet(false);
        this.reason = "";
        this.trippedAtMs = 0L;
        if ((wasTripped || wasPaused) && MkProEventBus.INSTANCE != null) {
            MkProEventBus.INSTANCE.emit(MkProEvent.computerControlState("READY", "Kill-switch reset"));
        }
    }

    public boolean isTripped() {
        return tripped.get();
    }

    public String getReason() {
        return reason;
    }

    public long getTrippedAtMs() {
        return trippedAtMs;
    }

    public void pause() {
        if (paused.compareAndSet(false, true) && MkProEventBus.INSTANCE != null) {
            MkProEventBus.INSTANCE.emit(MkProEvent.computerControlState("PAUSED", "Paused by operator"));
        }
    }

    public void resume() {
        boolean wasTripped = tripped.get();
        boolean wasPaused = paused.getAndSet(false);
        if (wasTripped) {
            reset();
        } else if (wasPaused && MkProEventBus.INSTANCE != null) {
            MkProEventBus.INSTANCE.emit(MkProEvent.computerControlState("READY", "Resumed by operator"));
        }
    }

    public boolean isPaused() {
        return paused.get();
    }

    /**
     * Fails cleanly if the kill-switch is tripped or automation is paused.
     */
    public void assertReady() {
        if (tripped.get()) {
            throw new IllegalStateException(
                    "KILL-SWITCH TRIPPED: " + reason + " (trippedAtMs=" + trippedAtMs +
                    "). All computer control is halted until explicitly reset (/computer resume)."
            );
        }
        if (paused.get()) {
            throw new IllegalStateException(
                    "Computer Use is PAUSED by operator. Run /computer resume to continue."
            );
        }
    }

    /**
     * Physical 4-corner emergency failsafe for local desktop execution.
     * If the mouse cursor enters within {@value #CORNER_FAILSAFE_MARGIN_PX}px of any screen corner,
     * latches the kill-switch permanently so subsequent actions cannot resume until explicitly reset.
     */
    public void checkCornerFailsafe(int x, int y, int width, int height) {
        if (width <= 0 || height <= 0) {
            return;
        }
        boolean inLeft = x <= CORNER_FAILSAFE_MARGIN_PX;
        boolean inRight = x >= (width - 1 - CORNER_FAILSAFE_MARGIN_PX);
        boolean inTop = y <= CORNER_FAILSAFE_MARGIN_PX;
        boolean inBottom = y >= (height - 1 - CORNER_FAILSAFE_MARGIN_PX);
        if ((inLeft || inRight) && (inTop || inBottom)) {
            String msg = "LOCAL CORNER FAILSAFE TRIGGERED: Mouse cursor at (" + x + "," + y +
                    ") entered 8px corner zone on " + width + "x" + height + " display.";
            trip(msg);
            throw new IllegalStateException(msg);
        }
    }
}
