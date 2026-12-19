package dev.killua.m1bridge.control;

import com.mojang.blaze3d.platform.InputConstants;
import dev.killua.m1bridge.M1BridgeClient;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.minecraft.client.KeyMapping;
import net.minecraft.resources.Identifier;

/** Local, configurable controls; unbound by default. */
public final class BridgeKeys {
    private BridgeKeys() {}

    public static void initialize() {
        KeyMapping.Category category = KeyMapping.Category.register(
                Identifier.fromNamespaceAndPath("m1_bridge", "bridge"));
        KeyMapping pairing = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.m1_bridge.pairing", InputConstants.Type.KEYSYM,
                InputConstants.UNKNOWN.getValue(), category));
        KeyMapping status = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.m1_bridge.status", InputConstants.Type.KEYSYM,
                InputConstants.UNKNOWN.getValue(), category));
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            while (pairing.consumeClick()) {
                if (client.player != null) M1BridgeClient.showPairingCode();
            }
            while (status.consumeClick()) {
                if (client.player != null) M1BridgeClient.showConnectionStatus();
            }
        });
    }
}
