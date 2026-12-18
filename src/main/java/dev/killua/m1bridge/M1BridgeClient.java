package dev.killua.m1bridge;

import net.fabricmc.api.ClientModInitializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class M1BridgeClient implements ClientModInitializer {
    public static final String MOD_ID = "m1_bridge";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    @Override
    public void onInitializeClient() {
        LOGGER.info("M1 Bridge loaded. Network listener is not enabled in this build.");
    }
}
