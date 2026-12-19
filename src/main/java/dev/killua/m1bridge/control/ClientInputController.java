package dev.killua.m1bridge.control;

import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.KeyMapping;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Applies bounded remote input on Minecraft's client thread. */
public final class ClientInputController {
    private static final int MAX_TICKS = 20;
    private static final float MAX_LOOK_DELTA = 45.0f;
    private static final AtomicReference<Frame> PENDING = new AtomicReference<>();
    private static final AtomicBoolean STOP_REQUESTED = new AtomicBoolean();
    private static Set<String> heldKeys = Set.of();
    private static int ticksRemaining;

    private ClientInputController() {}

    public static void initialize() {
        ClientTickEvents.END_CLIENT_TICK.register(ClientInputController::tick);
    }

    public static boolean submit(Set<String> keys, int durationTicks, float yawDelta, float pitchDelta) {
        Set<String> allowed = Set.of("forward", "back", "left", "right", "jump", "sneak", "sprint");
        if (keys == null || keys.size() > 7 || !allowed.containsAll(keys)
                || durationTicks < 1 || durationTicks > MAX_TICKS
                || !Float.isFinite(yawDelta) || !Float.isFinite(pitchDelta)
                || Math.abs(yawDelta) > MAX_LOOK_DELTA || Math.abs(pitchDelta) > MAX_LOOK_DELTA) return false;
        PENDING.set(new Frame(Set.copyOf(keys), durationTicks, yawDelta, pitchDelta));
        return true;
    }

    /** Stop has priority over queued frames and is consumed on the next client tick. */
    public static void stop() {
        PENDING.set(null);
        STOP_REQUESTED.set(true);
    }

    private static void tick(Minecraft client) {
        // In 26.2 the active screen is owned by Gui, not Minecraft directly.
        if (STOP_REQUESTED.getAndSet(false)) {
            PENDING.set(null);
            release(client);
            return;
        }
        if (client.player == null || client.level == null || client.gui.screen() != null) {
            release(client);
            return;
        }

        Frame next = PENDING.getAndSet(null);
        if (next != null) {
            heldKeys = next.keys();
            ticksRemaining = next.durationTicks();
            if (next.yawDelta() != 0.0f || next.pitchDelta() != 0.0f) {
                client.player.setYRot(client.player.getYRot() + next.yawDelta());
                client.player.setXRot(Math.max(-90.0f, Math.min(90.0f,
                        client.player.getXRot() + next.pitchDelta())));
            }
        }
        if (ticksRemaining <= 0) {
            release(client);
            return;
        }
        apply(client.options.keyUp, "forward");
        apply(client.options.keyDown, "back");
        apply(client.options.keyLeft, "left");
        apply(client.options.keyRight, "right");
        apply(client.options.keyJump, "jump");
        apply(client.options.keyShift, "sneak");
        apply(client.options.keySprint, "sprint");
        ticksRemaining--;
        if (ticksRemaining == 0) release(client);
    }

    private static void apply(KeyMapping binding, String key) {
        binding.setDown(heldKeys.contains(key));
    }

    private static void release(Minecraft client) {
        heldKeys = Set.of();
        ticksRemaining = 0;
        if (client.options != null) {
            client.options.keyUp.setDown(false);
            client.options.keyDown.setDown(false);
            client.options.keyLeft.setDown(false);
            client.options.keyRight.setDown(false);
            client.options.keyJump.setDown(false);
            client.options.keyShift.setDown(false);
            client.options.keySprint.setDown(false);
        }
    }

    private record Frame(Set<String> keys, int durationTicks, float yawDelta, float pitchDelta) {}
}