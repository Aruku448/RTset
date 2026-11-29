package com.rtest.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Calibrated sRGB top/side appearance and physical material class for voxel LOD blocks.
 *
 * <p>Replaces coarse vanilla {@code MapColor} lookups with texture-accurate sRGB averages,
 * live biome tinting (when a {@code ClientLevel} is available), per-face top/side splitting
 * (e.g., green grass top + earthy brown dirt side), and physically distinct roughness classes
 * (glossy water/ice vs. matte stone/foliage). Rust {@code lod.rs} converts the sRGB values to
 * linear Rec.2020 to match the primary RT material shader exactly.</p>
 */
public final class LodBlockAppearance {
    public static final int CLASS_STONE = 0;
    public static final int CLASS_WATER = 1;
    public static final int CLASS_ICE = 2;
    public static final int CLASS_FOLIAGE = 3;
    public static final int CLASS_SNOW_SAND = 4;
    public static final int CLASS_WOOD = 5;
    public static final int CLASS_DIRT = 6;
    public static final int CLASS_METAL = 7;

    public record Packed(int rgba, int flags) {
        public boolean isEmpty() {
            return (rgba >>> 24) == 0;
        }
    }

    private LodBlockAppearance() {
    }

    /** Resolves static block appearance for off-thread Anvil (.mca) table upload. */
    public static Packed resolveStatic(String blockId, BlockState state) {
        return resolve(blockId, state, null, null, false);
    }

    /** Resolves live block appearance with biome grass/foliage/water tinting. */
    public static Packed resolveLive(ClientLevel level, BlockPos pos, BlockState state) {
        String id = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
        return resolve(id, state, level, pos, true);
    }

    private static Packed resolve(
            String blockId, BlockState state, ClientLevel level, BlockPos pos, boolean allowTranslucentFlag) {
        boolean isWater = state.getFluidState().is(FluidTags.WATER);
        boolean isLava = state.getFluidState().is(FluidTags.LAVA);
        int topRgb = -1;
        int sideRgb = 0;
        int matClass = classify(blockId, state, isWater);

        if (isWater) {
            int waterTint = sampleBiomeTint(state, level, pos);
            // Match real chunk water: vanilla water_still average brightness (~0xC8) * biome water tint.
            // Beer-Lambert absorption (0.13, 0.108, 0.021) + IOR 1.333 in lod.rs handles depth color.
            topRgb = waterTint > 0 ? multiplyRgb(0xC8C8C8, waterTint) : 0x315CB2;
        } else if (isLava) {
            topRgb = 0xD9651B;
        } else if (blockId.endsWith(":grass_block")) {
            int grassTint = sampleBiomeTint(state, level, pos);
            topRgb = grassTint > 0 ? multiplyRgb(0x98B884, grassTint) : 0x6CA347;
            sideRgb = 0x825E41; // earthy dirt side
        } else if (blockId.endsWith(":podzol")) {
            topRgb = 0x6A4E2E;
            sideRgb = 0x7D593C;
        } else if (blockId.endsWith(":mycelium")) {
            topRgb = 0x73636D;
            sideRgb = 0x7D593C;
        } else if (state.is(BlockTags.LEAVES)) {
            int leafTint = sampleBiomeTint(state, level, pos);
            if (blockId.contains("cherry")) {
                topRgb = 0xD89BB5;
            } else if (blockId.contains("spruce")) {
                topRgb = 0x456343;
            } else if (blockId.contains("birch")) {
                topRgb = 0x688E4A;
            } else if (blockId.contains("pale_oak")) {
                topRgb = 0x767E76;
            } else {
                topRgb = leafTint > 0 ? multiplyRgb(0x88A878, leafTint) : 0x4E7D34;
            }
        } else if (state.is(BlockTags.SNOW) || blockId.endsWith(":snow_block") || blockId.endsWith(":powder_snow")) {
            topRgb = 0xECF4F7;
        } else if (state.is(BlockTags.ICE)) {
            topRgb = blockId.contains("blue_ice") ? 0x74A8F0 : 0x91B8EE;
        } else if (blockId.endsWith(":red_sand") || blockId.endsWith(":red_sandstone")) {
            topRgb = 0xB8612C;
        } else if (state.is(BlockTags.SAND) || blockId.contains("sandstone")) {
            topRgb = 0xDACFA0;
        } else if (blockId.endsWith(":gravel")) {
            topRgb = 0x837E7C;
        } else if (blockId.endsWith(":clay")) {
            topRgb = 0x9EA4B0;
        } else if (blockId.endsWith(":mud")) {
            topRgb = 0x3D3A3E;
        } else if (state.is(BlockTags.DIRT)) {
            topRgb = 0x866043;
        } else if (blockId.contains("deepslate")) {
            topRgb = 0x525257;
        } else if (blockId.endsWith(":stone") || blockId.endsWith(":cobblestone")) {
            topRgb = 0x7F7F7F;
        } else if (blockId.endsWith(":andesite")) {
            topRgb = 0x88888A;
        } else if (blockId.endsWith(":granite")) {
            topRgb = 0x9A6D5B;
        } else if (blockId.endsWith(":diorite")) {
            topRgb = 0xBEBEC0;
        } else if (blockId.endsWith(":calcite")) {
            topRgb = 0xDFE1DC;
        } else if (blockId.endsWith(":tuff")) {
            topRgb = 0x6C6E67;
        } else if (state.is(BlockTags.LOGS)) {
            if (blockId.contains("birch")) {
                topRgb = 0xC6B792;
                sideRgb = 0xD4D1CA;
            } else if (blockId.contains("spruce")) {
                topRgb = 0x6A4E30;
                sideRgb = 0x3C2614;
            } else if (blockId.contains("dark_oak")) {
                topRgb = 0x503A21;
                sideRgb = 0x3B2A18;
            } else {
                topRgb = 0x9E8050;
                sideRgb = 0x6B5334;
            }
        } else {
            int mapRgb = level != null && pos != null
                ? state.getMapColor(level, pos).col
                : state.getMapColor(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).col;
            if (mapRgb == 0 && !state.isSolidRender() && state.getFluidState().isEmpty()) {
                return new Packed(0, 0);
            }
            topRgb = mapRgb & 0xFFFFFF;
        }

        // Always mark water as translucent (even for static .mca LODs) so lod.rs preserves
        // seabed geometry beneath water and emits real dielectric refraction + absorption.
        boolean translucent = isWater || (allowTranslucentFlag && !state.canOcclude());
        int alpha = translucent ? 0xB8 : 0xFF;
        int rgba = (alpha << 24) | (topRgb & 0xFFFFFF);
        int occluder = (state.canOcclude() || isWater) ? 1 : 0;
        int emissive = (allowTranslucentFlag && state.getLightEmission() > 0) ? 2 : 0;
        int transBit = translucent ? 4 : 0;
        int flags = occluder | emissive | transBit | ((matClass & 0x7) << 3) | ((sideRgb & 0xFFFFFF) << 8);
        return new Packed(rgba, flags);
    }

    private static int classify(String blockId, BlockState state, boolean isWater) {
        if (isWater) return CLASS_WATER;
        if (state.is(BlockTags.ICE)) return CLASS_ICE;
        if (state.is(BlockTags.LEAVES) || blockId.endsWith(":grass_block")) return CLASS_FOLIAGE;
        if (state.is(BlockTags.SNOW) || state.is(BlockTags.SAND)
                || blockId.endsWith(":snow_block") || blockId.endsWith(":powder_snow")) {
            return CLASS_SNOW_SAND;
        }
        if (state.is(BlockTags.LOGS) || state.is(BlockTags.PLANKS)) return CLASS_WOOD;
        if (state.is(BlockTags.DIRT) || state.is(BlockTags.TERRACOTTA) || blockId.endsWith(":mud")) {
            return CLASS_DIRT;
        }
        if (blockId.contains("iron") || blockId.contains("gold") || blockId.contains("copper")
                || blockId.contains("diamond") || blockId.contains("emerald") || blockId.contains("quartz")) {
            return CLASS_METAL;
        }
        return CLASS_STONE;
    }

    private static int sampleBiomeTint(BlockState state, ClientLevel level, BlockPos pos) {
        if (level == null || pos == null) {
            return -1;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.getBlockColors() == null) {
            return -1;
        }
        try {
            var tintSource = mc.getBlockColors().getTintSource(state, 0);
            if (tintSource == null) {
                return -1;
            }
            int color = tintSource.colorInWorld(state, level, pos);
            return color != -1 ? (color & 0xFFFFFF) : -1;
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private static int multiplyRgb(int baseRgb, int tintRgb) {
        int r = (((baseRgb >> 16) & 0xFF) * ((tintRgb >> 16) & 0xFF)) / 255;
        int g = (((baseRgb >> 8) & 0xFF) * ((tintRgb >> 8) & 0xFF)) / 255;
        int b = ((baseRgb & 0xFF) * (tintRgb & 0xFF)) / 255;
        return (Math.min(r, 255) << 16) | (Math.min(g, 255) << 8) | Math.min(b, 255);
    }
}
