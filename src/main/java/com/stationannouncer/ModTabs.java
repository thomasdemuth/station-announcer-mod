package com.stationannouncer;

import net.fabricmc.fabric.api.itemgroup.v1.FabricItemGroup;
import net.minecraft.item.ItemConvertible;
import net.minecraft.item.ItemGroup;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.Registries;
import net.minecraft.registry.Registry;
import net.minecraft.text.Text;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * The creative tabs, by the job you are doing: Station Building, Fare Control &amp; Furniture, Signs &amp; Displays,
 * Elevated &amp; Modern, Operations, Tools (Atmosphere keeps its own tab in {@code atmosphere/Atmosphere}).
 *
 * <p>Items are still COLLECTED where they are registered — {@link ModContent#DECORATION_ENTRIES},
 * {@link ModContent#OPERATIONS_ENTRIES} and the ESI kit's list — and sorted into a tab here by item id, so a new
 * item needs no edit in this file unless it belongs somewhere else than its list's default (decoration list →
 * Station Building, operations list → Operations). Within a tab the items are grouped by family and otherwise
 * keep their registration order.</p>
 */
public final class ModTabs {
    public enum Tab {
        BUILDING("decoration", "Baker City: Station Building", "platform_edge"),
        FARE("fare", "Baker City: Fare Control & Furniture", "turnstile"),
        SIGNS("signs", "Baker City: Signs & Displays", "mta_sign"),
        ELEVATED("modern", "Baker City: Elevated & Modern", "el_roof"),
        OPERATIONS("operations", "Baker City: Operations", "pa_control_box"),
        TOOLS("tools", "Baker City: Tools", "bridge_creator");

        /** Registry path of the group (the first, fourth and fifth are the old tabs' ids). */
        final String path;
        final String title;
        final String icon;

        Tab(String path, String title, String icon) {
            this.path = path;
            this.title = title;
            this.icon = icon;
        }
    }

    private ModTabs() {
    }

    public static void register() {
        for (Tab tab : Tab.values()) {
            ItemGroup group = FabricItemGroup.builder()
                    .icon(() -> new ItemStack(Registries.ITEM.get(StationAnnouncer.id(tab.icon))))
                    .displayName(Text.literal(tab.title))
                    .entries((context, entries) -> entries(tab).forEach(entries::add))
                    .build();
            Registry.register(Registries.ITEM_GROUP, StationAnnouncer.id(tab.path), group);
        }
    }

    /** Everything in one tab, in display order. */
    public static List<ItemConvertible> entries(Tab tab) {
        List<ItemConvertible> out = new ArrayList<>();
        collect(out, ModContent.DECORATION_ENTRIES, Tab.BUILDING, tab);
        collect(out, ModContent.OPERATIONS_ENTRIES, Tab.OPERATIONS, tab);
        if (net.fabricmc.loader.api.FabricLoader.getInstance().isModLoaded("mtr")) {
            collect(out, com.stationannouncer.mtr.EsiKit.ENTRIES, Tab.ELEVATED, tab);
        }
        out.sort(Comparator.comparingInt(item -> family(tab, path(item)))); // stable: families keep their order
        return out;
    }

    private static void collect(List<ItemConvertible> out, List<? extends ItemConvertible> from, Tab fallback, Tab wanted) {
        for (ItemConvertible item : from) {
            if (tabOf(path(item), fallback) == wanted) {
                out.add(item);
            }
        }
    }

    private static String path(ItemConvertible item) {
        return Registries.ITEM.getId(item.asItem()).getPath();
    }

    /** Which tab an item id belongs in; {@code fallback} is the default of the list it was collected in. */
    public static Tab tabOf(String id, Tab fallback) {
        if (id.endsWith("_creator") || id.endsWith("_tool") || id.endsWith("_wand") || id.endsWith("_sweeper")
                || id.endsWith("_clearer") || id.endsWith("_namer")) {
            return Tab.TOOLS;
        }
        if (id.startsWith("mta_sign") || id.startsWith("el_sign") || id.equals("el_entrance_sign")
                || id.startsWith("pids_") || id.startsWith("railroad_") || id.startsWith("departure_board")
                || id.equals("service_poster") || id.startsWith("track_warning_sign")) {
            return Tab.SIGNS;
        }
        if (id.startsWith("el_") || id.startsWith("esi_")) {
            return Tab.ELEVATED;
        }
        if (id.startsWith("turnstile") || id.equals("fare_machine") || id.startsWith("emergency_exit")
                || id.startsWith("employee_door") || id.startsWith("gate_") || id.equals("bench")) {
            return Tab.FARE;
        }
        if (id.startsWith("stop_marker") || id.startsWith("zebra_board")) {
            return Tab.OPERATIONS;
        }
        if (id.contains("gap_filler")) {
            return Tab.BUILDING;
        }
        return fallback;
    }

    /** Sort key inside a tab: lower comes first, equal keeps registration order. */
    private static int family(Tab tab, String id) {
        return switch (tab) {
            case BUILDING -> {
                if (id.contains("_floor")) {
                    yield 0;
                }
                if (id.contains("platform_edge") || id.contains("gap_filler") || id.equals("platform_barrier")) {
                    yield 1;
                }
                if (id.startsWith("subway_tile") || id.startsWith("no_clearance") || id.equals("subway_name_tablet")
                        || id.equals("station_name_mosaic")) {
                    yield 2;
                }
                if (id.startsWith("column_")) {
                    yield 3;
                }
                if (id.startsWith("subway_stair") || id.startsWith("subway_handrail") || id.startsWith("ramp_")) {
                    yield 4;
                }
                if (id.startsWith("material_") || id.equals("shape_block")) {
                    yield 5;
                }
                if (id.startsWith("entrance_railing") || id.startsWith("globe_lamp")) {
                    yield 6;
                }
                yield 7;
            }
            case FARE -> id.startsWith("turnstile") ? 0
                    : id.startsWith("emergency_exit") || id.startsWith("employee_door") ? 1
                    : id.startsWith("gate_") ? 2
                    : id.equals("fare_machine") ? 3 : 4;
            case SIGNS -> id.startsWith("mta_sign") ? 0
                    : id.startsWith("el_") ? 1
                    : id.startsWith("track_warning") ? 2
                    : id.startsWith("pids_nyc") ? 3
                    : id.startsWith("railroad_") ? 4
                    : id.startsWith("departure_board") ? 5
                    : id.equals("pids_pole") ? 6 : 7;
            case ELEVATED -> id.startsWith("esi_") ? 1 : 0;
            case OPERATIONS -> {
                if (id.equals("announcer_block") || id.startsWith("pa_") || id.startsWith("speaker")
                        || id.equals("ambience_block")) {
                    yield 0;
                }
                if (id.startsWith("signal_") || id.equals("point_machine")) {
                    yield 1;
                }
                if (id.startsWith("holding_light")) {
                    yield 2;
                }
                if (id.startsWith("stop_marker") || id.startsWith("zebra_board")) {
                    yield 3;
                }
                if (id.endsWith("_marker")) {
                    yield 4;
                }
                if (id.startsWith("cctv_")) {
                    yield 5;
                }
                yield 6;
            }
            case TOOLS -> {
                if (id.equals("pillar_creator") || id.equals("el_structure_creator") || id.contains("bridge")
                        || id.equals("curved_platform_creator")) {
                    yield 0;
                }
                if (id.equals("embankment_creator") || id.equals("trench_creator") || id.endsWith("_clearer")) {
                    yield 1;
                }
                if (id.equals("template_wand") || id.equals("structure_sweeper")) {
                    yield 2;
                }
                if (id.equals("shape_wand") || id.equals("copy_tool") || id.equals("nudge_tool")) {
                    yield 3;
                }
                yield 4;
            }
        };
    }
}
