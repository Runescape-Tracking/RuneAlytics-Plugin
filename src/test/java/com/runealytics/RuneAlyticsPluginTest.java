package com.runealytics;

import net.runelite.client.RuneLite;
import net.runelite.client.externalplugins.ExternalPluginManager;
import net.runelite.client.plugins.PluginDescriptor;

@PluginDescriptor(
        name = "RuneAlytics"
)
public class RuneAlyticsPluginTest {
    public static void main(String[] args) throws Exception {
        System.out.println("[Loot] Test version running (loot lines on). Kill something: a [Loot] line follows each kill.");
        ExternalPluginManager.loadBuiltin(RuneAlyticsPlugin.class);
        RuneLite.main(args);
    }
}
