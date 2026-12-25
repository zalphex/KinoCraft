package ru.kinocraft;

import net.minecraft.world.item.CreativeModeTab;
import net.minecraft.world.item.Item;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.registries.DeferredItem;
import net.neoforged.neoforge.registries.DeferredRegister;

/** Components in computer-recipe order, followed by the device cable. */
public final class Parts {
    private static final DeferredRegister.Items ITEMS = DeferredRegister.createItems("kinocraft");
    public static final DeferredItem<Item> CPU = ITEMS.registerSimpleItem("cpu");
    public static final DeferredItem<Item> CPU_COOLER = ITEMS.registerSimpleItem("cpu_cooler");
    public static final DeferredItem<Item> RAM = ITEMS.registerSimpleItem("ram");
    public static final DeferredItem<Item> GPU = ITEMS.registerSimpleItem("gpu");
    public static final DeferredItem<Item> MOTHERBOARD = ITEMS.registerSimpleItem("motherboard");
    public static final DeferredItem<Item> SSD = ITEMS.registerSimpleItem("ssd");
    public static final DeferredItem<Item> POWER_SUPPLY = ITEMS.registerSimpleItem("power_supply");
    public static final DeferredItem<Item> PC_CASE = ITEMS.registerSimpleItem("pc_case");
    public static final DeferredItem<Item> CASE_FANS = ITEMS.registerSimpleItem("case_fans");
    public static final DeferredItem<CableItem> CABLE = ITEMS.registerItem("cable", CableItem::new);

    private Parts() {}

    public static void register(IEventBus modBus) {
        ITEMS.register(modBus);
    }

    public static void addToTab(CreativeModeTab.Output out) {
        ITEMS.getEntries().forEach(item -> out.accept(item.get()));
    }
}
