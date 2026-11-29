//! Binary Greedy Meshing voxel LOD generator (inspired by binary-greedy-meshing & block-mesh-rs).
//!
//! Consumes compact `u16` voxel grids directly from Minecraft chunk sections (bypassing high-res
//! triangle rasterization/voxelization) and merges coplanar same-material faces into minimal quads.

pub const SECTION_SIZE: usize = 16;
pub const MATERIAL_FLOATS_PER_TRIANGLE: usize = 28;

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
#[repr(C)]
pub struct VoxelPaletteEntry {
    /// Packed 0xAABBGGRR or 0x00RRGGBB albedo tint; 0 alpha = air/empty.
    pub rgba: u32,
    /// Bit 0: opaque occluder, Bit 1: emissive, Bit 2: translucent/fluid.
    pub flags: u32,
}

#[derive(Debug, Default)]
pub struct LodMesh {
    pub vertices: Vec<f32>,
    pub materials: Vec<f32>,
}

impl LodMesh {
    pub fn triangle_count(&self) -> usize {
        self.vertices.len() / 9
    }
}

/// Downsamples a 16^3 section voxel grid into a `grid_size^3` (`grid_size` in {1, 2, 4, 8, 16})
/// grid using Voxy-style surface-weighted majority voting, then runs Binary Greedy Meshing.
pub fn build_section_voxel_lod(
    voxels_16: &[u16],
    palette: &[VoxelPaletteEntry],
    lod_level: u32,
) -> LodMesh {
    assert_eq!(voxels_16.len(), SECTION_SIZE * SECTION_SIZE * SECTION_SIZE);
    let clamped = lod_level.min(4);
    let step = 1usize << clamped;
    let dim = SECTION_SIZE / step;
    let scale = step as f32;
    let mut grid = vec![0u16; dim * dim * dim];

    let mut out_palette = palette.to_vec();
    if step == 1 {
        grid.copy_from_slice(voxels_16);
    } else {
        // Small fixed-size stack tally avoids heap allocations per cell.
        let mut counts_id = [0u16; 16];
        let mut counts_wt = [0u32; 16];
        let min_solid = if step >= 4 { (step * step) / 4 } else { 1 };
        for gz in 0..dim {
            for gy in 0..dim {
                for gx in 0..dim {
                    let mut used = 0usize;
                    let mut total_solid = 0usize;
                    let mut top_y = usize::MAX;
                    for dy in (0..step).rev() {
                        let sy = gy * step + dy;
                        let mut layer_solid = 0usize;
                        for dz in 0..step {
                            let sz = gz * step + dz;
                            for dx in 0..step {
                                let sx = gx * step + dx;
                                let id = voxels_16[(sy * SECTION_SIZE + sz) * SECTION_SIZE + sx];
                                if id != 0 && is_solid(palette, id) {
                                    layer_solid += 1;
                                    total_solid += 1;
                                    if top_y == usize::MAX {
                                        top_y = dy;
                                    }
                                    // Surface layer gets 3x weight so grass/snow/water wins over dirt/stone.
                                    let w = if dy == top_y { 3u32 } else { 1u32 };
                                    let mut found = false;
                                    for k in 0..used {
                                        if counts_id[k] == id {
                                            counts_wt[k] += w;
                                            found = true;
                                            break;
                                        }
                                    }
                                    if !found && used < counts_id.len() {
                                        counts_id[used] = id;
                                        counts_wt[used] = w;
                                        used += 1;
                                    }
                                }
                            }
                        }
                        // Stop once we have sampled the top 2 occupied layers for fast surface voting.
                        if top_y != usize::MAX && top_y.saturating_sub(dy) >= 1 && layer_solid > 0 {
                            break;
                        }
                    }
                    let mut chosen = 0u16;
                    if total_solid >= min_solid {
                        let mut best_wt = 0u32;
                        for k in 0..used {
                            if counts_wt[k] > best_wt {
                                best_wt = counts_wt[k];
                                chosen = counts_id[k];
                            }
                        }
                    }
                    if chosen != 0 && is_water(palette, chosen) && top_y < step {
                        let sub_drop = (step - 1 - top_y).min(15) as u32;
                        if sub_drop > 0 {
                            let mut entry = palette[chosen as usize];
                            entry.rgba = ((sub_drop + 1) << 24) | (entry.rgba & 0x00FF_FFFF);
                            if let Some(pos) = out_palette.iter().position(|&e| e == entry) {
                                chosen = pos as u16;
                            } else if out_palette.len() < u16::MAX as usize {
                                chosen = out_palette.len() as u16;
                                out_palette.push(entry);
                            }
                        }
                    }
                    grid[(gy * dim + gz) * dim + gx] = chosen;
                }
            }
        }
    }

    greedy_mesh_grid(&grid, &out_palette, dim, scale)
}

#[inline]
fn is_solid(palette: &[VoxelPaletteEntry], id: u16) -> bool {
    id != 0
        && palette
            .get(id as usize)
            .map_or(false, |entry| (entry.rgba >> 24) != 0)
}

#[inline]
fn is_translucent(palette: &[VoxelPaletteEntry], id: u16) -> bool {
    id != 0
        && palette
            .get(id as usize)
            .map_or(false, |entry| (entry.flags & 4) != 0)
}

#[inline]
fn is_water(palette: &[VoxelPaletteEntry], id: u16) -> bool {
    id != 0
        && palette
            .get(id as usize)
            .map_or(false, |entry| ((entry.flags >> 3) & 0x7) == 1)
}

#[inline]
fn neighbor_occludes(palette: &[VoxelPaletteEntry], self_id: u16, neighbor_id: u16) -> bool {
    if !is_solid(palette, neighbor_id) {
        return false;
    }
    let self_trans = is_translucent(palette, self_id);
    let neighbor_trans = is_translucent(palette, neighbor_id);
    if !self_trans {
        // Translucent neighbors (water/glass) must not cull opaque terrain/shore faces.
        !neighbor_trans
    } else {
        // Translucent faces are culled against opaque blocks, identical translucent blocks,
        // or adjacent water voxels (even across biome-tint boundaries) to eliminate seam walls.
        !neighbor_trans
            || neighbor_id == self_id
            || (is_water(palette, self_id) && is_water(palette, neighbor_id))
    }
}

/// Binary-mask 2D greedy mesher across all 6 axis-aligned directions (no cross-node border).
pub(crate) fn greedy_mesh_grid(
    grid: &[u16],
    palette: &[VoxelPaletteEntry],
    dim: usize,
    voxel_scale: f32,
) -> LodMesh {
    let pdim = dim + 2;
    let mut padded = vec![0u16; pdim * pdim * pdim];
    for y in 0..dim {
        for z in 0..dim {
            let src = (y * dim + z) * dim;
            let dst = ((y + 1) * pdim + (z + 1)) * pdim + 1;
            padded[dst..dst + dim].copy_from_slice(&grid[src..src + dim]);
        }
    }
    greedy_mesh_grid_padded(&padded, palette, dim, voxel_scale)
}

/// Binary-mask 2D greedy mesher over a 1-voxel-padded `(dim + 2)^3` grid so faces
/// occluded by adjacent LOD nodes are culled across node boundaries.
pub(crate) fn greedy_mesh_grid_padded(
    padded: &[u16],
    palette: &[VoxelPaletteEntry],
    dim: usize,
    voxel_scale: f32,
) -> LodMesh {
    let pdim = dim + 2;
    debug_assert_eq!(padded.len(), pdim * pdim * pdim);
    let mut out = LodMesh::default();
    let pidx = |x: usize, y: usize, z: usize| -> usize { (y * pdim + z) * pdim + x };

    // 6 directions: (+X, -X, +Y, -Y, +Z, -Z)
    for axis in 0..3 {
        for sign in [false, true] {
            let (nx, ny, nz) = match (axis, sign) {
                (0, true) => (1.0f32, 0.0, 0.0),
                (0, false) => (-1.0, 0.0, 0.0),
                (1, true) => (0.0, 1.0, 0.0),
                (1, false) => (0.0, -1.0, 0.0),
                (2, true) => (0.0, 0.0, 1.0),
                (2, false) => (0.0, 0.0, -1.0),
                _ => unreachable!(),
            };

            for slice in 0..dim {
                // Build visibility bitmask for this slice (dim <= 16, fits in u16/u32 per row).
                let mut face_id = vec![0u16; dim * dim];
                let mut row_masks = vec![0u32; dim];

                for v in 0..dim {
                    let mut mask = 0u32;
                    for u in 0..dim {
                        let (x, y, z) = map_axes(axis, slice + 1, u + 1, v + 1);
                        let id = padded[pidx(x, y, z)];
                        if !is_solid(palette, id) {
                            continue;
                        }
                        // Never emit outer-boundary vertical water walls or -Y water bottoms:
                        // adjacent LOD nodes / real chunks meet along those boundaries, so emitting
                        // them creates visible dark grid walls across oceans and section seams.
                        if is_water(palette, id) {
                            if axis == 1 && !sign {
                                continue;
                            }
                            if axis != 1 && ((slice == 0 && !sign) || (slice + 1 == dim && sign)) {
                                continue;
                            }
                        }
                        let (ax, ay, az) = if sign {
                            map_axes(axis, slice + 2, u + 1, v + 1)
                        } else {
                            map_axes(axis, slice, u + 1, v + 1)
                        };
                        let neighbor_id = padded[pidx(ax, ay, az)];
                        if !neighbor_occludes(palette, id, neighbor_id) {
                            face_id[v * dim + u] = id;
                            mask |= 1u32 << u;
                        }
                    }
                    row_masks[v] = mask;
                }

                // Greedy merge using bit-scan (trailing_zeros) over row_masks.
                for v in 0..dim {
                    while row_masks[v] != 0 {
                        let u = row_masks[v].trailing_zeros() as usize;
                        let id = face_id[v * dim + u];
                        let mut w = 1usize;
                        while u + w < dim
                            && ((row_masks[v] >> (u + w)) & 1) != 0
                            && face_id[v * dim + u + w] == id
                        {
                            w += 1;
                        }

                        let width_mask = ((1u32 << w) - 1) << u;
                        let mut h = 1usize;
                        'height: while v + h < dim {
                            if (row_masks[v + h] & width_mask) != width_mask {
                                break;
                            }
                            for du in 0..w {
                                if face_id[(v + h) * dim + u + du] != id {
                                    break 'height;
                                }
                            }
                            h += 1;
                        }

                        for dv in 0..h {
                            row_masks[v + dv] &= !width_mask;
                        }

                        let entry = palette.get(id as usize).copied().unwrap_or_default();
                        let water_top_drop = if ((entry.flags >> 3) & 0x7) == 1 {
                            let tag = (entry.rgba >> 24) as u8;
                            let sub_drop = if tag >= 1 && tag <= 16 {
                                (tag - 1) as f32
                            } else {
                                0.0
                            };
                            // Match Minecraft's exact source water surface elevation
                            // (blockY + 8/9 - 0.001) across ALL LOD levels L0..L4.
                            let exact_drop = sub_drop + (1.0f32 / 9.0f32) + 0.001f32;
                            if axis == 1 && sign {
                                exact_drop
                            } else if axis != 1 {
                                let (tx, ty, tz) = map_axes(axis, slice + 1, u + 1, v + h + 1);
                                if !is_water(palette, padded[pidx(tx, ty, tz)]) {
                                    exact_drop
                                } else {
                                    0.0
                                }
                            } else {
                                0.0
                            }
                        } else {
                            0.0
                        };
                        emit_quad(
                            &mut out,
                            axis,
                            sign,
                            slice,
                            u,
                            v,
                            w,
                            h,
                            voxel_scale,
                            water_top_drop,
                            nx,
                            ny,
                            nz,
                            entry,
                        );
                    }
                }
            }
        }
    }

    out
}

#[inline]
fn map_axes(axis: usize, slice: usize, u: usize, v: usize) -> (usize, usize, usize) {
    match axis {
        0 => (slice, v, u),
        1 => (u, slice, v),
        2 => (u, v, slice),
        _ => unreachable!(),
    }
}

#[allow(clippy::too_many_arguments)]
fn emit_quad(
    out: &mut LodMesh,
    axis: usize,
    sign: bool,
    slice: usize,
    u: usize,
    v: usize,
    w: usize,
    h: usize,
    scale: f32,
    water_top_drop: f32,
    nx: f32,
    ny: f32,
    nz: f32,
    entry: VoxelPaletteEntry,
) {
    let mut s = (slice as f32 + if sign { 1.0 } else { 0.0 }) * scale;
    let u0 = u as f32 * scale;
    let u1 = (u + w) as f32 * scale;
    let v0 = v as f32 * scale;
    let mut v1 = (v + h) as f32 * scale;
    if water_top_drop > 0.0 {
        if axis == 1 && sign {
            s -= water_top_drop;
        } else if axis != 1 {
            v1 = (v1 - water_top_drop).max(v0 + 0.01);
        }
    }

    let (p0, p1, p2, p3) = match (axis, sign) {
        (0, true) => ([s, v0, u0], [s, v1, u0], [s, v1, u1], [s, v0, u1]),
        (0, false) => ([s, v0, u1], [s, v1, u1], [s, v1, u0], [s, v0, u0]),
        (1, true) => ([u0, s, v0], [u0, s, v1], [u1, s, v1], [u1, s, v0]),
        (1, false) => ([u0, s, v1], [u0, s, v0], [u1, s, v0], [u1, s, v1]),
        (2, true) => ([u0, v0, s], [u1, v0, s], [u1, v1, s], [u0, v1, s]),
        (2, false) => ([u1, v0, s], [u0, v0, s], [u0, v1, s], [u1, v1, s]),
        _ => unreachable!(),
    };

    push_tri(out, p0, p1, p2, nx, ny, nz, entry);
    push_tri(out, p0, p2, p3, nx, ny, nz, entry);
}

#[inline]
fn srgb_to_linear(c: f32) -> f32 {
    if c <= 0.04045 {
        c / 12.92
    } else {
        ((c + 0.055) / 1.055).powf(2.4)
    }
}

#[inline]
fn srgb_u24_to_linear_rec2020(rgb: u32) -> (f32, f32, f32) {
    let r = srgb_to_linear(((rgb >> 16) & 0xFF) as f32 / 255.0);
    let g = srgb_to_linear(((rgb >> 8) & 0xFF) as f32 / 255.0);
    let b = srgb_to_linear((rgb & 0xFF) as f32 / 255.0);
    // Exact ITU-R BT.709 (linear sRGB) -> ITU-R BT.2020 (linear Rec.2020) matrix,
    // matching RayTracingShaderStages materialLinearSrgbToWorking().
    let r2020 = (0.6274039 * r + 0.3292830 * g + 0.0433131 * b).max(0.0);
    let g2020 = (0.0690973 * r + 0.9195404 * g + 0.0113623 * b).max(0.0);
    let b2020 = (0.0163914 * r + 0.0880133 * g + 0.8955953 * b).max(0.0);
    (r2020, g2020, b2020)
}

#[allow(clippy::too_many_arguments)]
fn push_tri(
    out: &mut LodMesh,
    a: [f32; 3],
    b: [f32; 3],
    c: [f32; 3],
    nx: f32,
    ny: f32,
    nz: f32,
    entry: VoxelPaletteEntry,
) {
    out.vertices.extend_from_slice(&a);
    out.vertices.extend_from_slice(&b);
    out.vertices.extend_from_slice(&c);

    // flags[8..31] optionally carries a 24-bit side/bottom sRGB color (0 = same as top).
    let side_rgb = (entry.flags >> 8) & 0x00FF_FFFF;
    let face_rgb = if ny < 0.5 && side_rgb != 0 {
        side_rgb
    } else {
        entry.rgba & 0x00FF_FFFF
    };
    let (r, g, bl) = srgb_u24_to_linear_rec2020(face_rgb);
    let mat_class = (entry.flags >> 3) & 0x7;
    let is_water_mat = mat_class == 1;
    let translucent = (entry.flags & 4) != 0 || is_water_mat;
    let emissive = if (entry.flags & 2) != 0 { 1.0 } else { 0.0 };
    let (roughness, reflectivity) = match mat_class {
        1 => (0.12, 0.04),   // water: matches FluidGeometryCapture.surface("water")
        2 => (0.14, 0.04),   // ice / glazed
        3 => (0.82, 0.025),  // grass / foliage
        4 => (0.76, 0.03),   // snow / sand
        5 => (0.78, 0.03),   // wood / planks
        6 => (0.90, 0.025),  // dirt / terracotta
        7 => (0.36, 0.06),   // metal / polished / ore
        _ => (0.86, 0.035),  // default stone / mineral
    };
    // Match FluidGeometryCapture.surface("water") exactly:
    // opacity = 0.68, IOR = 1.333, linear Rec.2020 Beer-Lambert absorption = (0.13, 0.108, 0.021).
    let alpha = if is_water_mat { 0.68 } else { 1.0 };
    let (abs_r, abs_g, abs_b, ior) = if is_water_mat {
        (0.13, 0.108, 0.021, 1.333)
    } else if translucent {
        (0.02, 0.02, 0.02, 1.333)
    } else {
        (0.0, 0.0, 0.0, 1.0)
    };

    // Match RTest's 28-float (7 vec4) per-triangle material ABI.
    out.materials.extend_from_slice(&[
        r, g, bl, alpha,
        nx, ny, nz, 0.0,
        0.0, 0.0, 0.0, 0.0,
        0.0, 0.0, 0.0, 0.0,
        0.0, 0.0, 0.0, 0.0,
        roughness, 0.0, emissive, if translucent { 1.0 + reflectivity } else { reflectivity },
        abs_r, abs_g, abs_b, ior,
    ]);
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn solid_section_merges_into_six_faces_twelve_triangles() {
        let palette = [
            VoxelPaletteEntry { rgba: 0, flags: 0 },
            VoxelPaletteEntry {
                rgba: 0xFF808080,
                flags: 1,
            },
        ];
        let voxels = vec![1u16; SECTION_SIZE * SECTION_SIZE * SECTION_SIZE];
        let mesh = build_section_voxel_lod(&voxels, &palette, 0);
        assert_eq!(mesh.triangle_count(), 12);
        assert_eq!(mesh.materials.len(), 12 * MATERIAL_FLOATS_PER_TRIANGLE);
    }

    #[test]
    fn lod_level_two_downsamples_and_merges() {
        let palette = [
            VoxelPaletteEntry { rgba: 0, flags: 0 },
            VoxelPaletteEntry {
                rgba: 0xFF40A040,
                flags: 1,
            },
        ];
        let mut voxels = vec![0u16; SECTION_SIZE * SECTION_SIZE * SECTION_SIZE];
        // Fill bottom half (y < 8)
        for y in 0..8 {
            for z in 0..SECTION_SIZE {
                for x in 0..SECTION_SIZE {
                    voxels[(y * SECTION_SIZE + z) * SECTION_SIZE + x] = 1;
                }
            }
        }
        let mesh = build_section_voxel_lod(&voxels, &palette, 2);
        assert_eq!(mesh.triangle_count(), 12);
    }

    #[test]
    fn padded_neighbor_culls_boundary_face_and_preserves_opaque_under_water() {
        let palette = [
            VoxelPaletteEntry { rgba: 0, flags: 0 },
            VoxelPaletteEntry { rgba: 0xFF40A040, flags: 1 }, // opaque grass
            VoxelPaletteEntry { rgba: 0xA03060E0, flags: 4 }, // translucent water
        ];
        let dim = 2usize;
        let pdim = dim + 2;
        let mut padded = vec![0u16; pdim * pdim * pdim];
        let pidx = |x: usize, y: usize, z: usize| (y * pdim + z) * pdim + x;
        // Single opaque voxel at (1,1,1) with opaque neighbor at (2,1,1) and water neighbor at (1,2,1).
        padded[pidx(1, 1, 1)] = 1;
        padded[pidx(2, 1, 1)] = 1; // internal neighbor
        padded[pidx(0, 1, 1)] = 1; // border neighbor (-X) -> should cull -X face
        padded[pidx(1, 2, 1)] = 2; // water above -> must NOT cull +Y face of opaque voxel
        let mesh = greedy_mesh_grid_padded(&padded, &palette, dim, 1.0);
        // Without border culling, (1,1,1)+(2,1,1) would emit -X face; with border at x=0, -X is culled.
        // Verify no triangle has normal (-1, 0, 0) at x = 0.
        let mut has_opaque_neg_x_at_zero = false;
        for tri in 0..mesh.triangle_count() {
            let nx = mesh.materials[tri * MATERIAL_FLOATS_PER_TRIANGLE + 4];
            let g = mesh.materials[tri * MATERIAL_FLOATS_PER_TRIANGLE + 1];
            let vx = mesh.vertices[tri * 9];
            if nx < -0.5 && g > 0.25 && vx.abs() < 1e-4 {
                has_opaque_neg_x_at_zero = true;
            }
        }
        assert!(!has_opaque_neg_x_at_zero, "padded -X neighbor should have culled opaque boundary face");
        // Verify +Y face of opaque voxel at (1,1,1) was NOT culled by water above it.
        let mut has_opaque_top = false;
        for tri in 0..mesh.triangle_count() {
            let ny = mesh.materials[tri * MATERIAL_FLOATS_PER_TRIANGLE + 5];
            let g = mesh.materials[tri * MATERIAL_FLOATS_PER_TRIANGLE + 1];
            if ny > 0.5 && g > 0.25 {
                has_opaque_top = true;
            }
        }
        assert!(has_opaque_top, "water neighbor must not cull opaque top face");
    }

    #[test]
    fn encodes_linear_rec2020_top_side_split_and_water_roughness() {
        // Grass-like block: green top (0x5FA038), dirt side (0x866043), matClass=3 (grass)
        let grass_flags = 1u32 | (3u32 << 3) | (0x0086_6043u32 << 8);
        // Water-like block: matClass=1 (water, roughness 0.045)
        let water_flags = 1u32 | (1u32 << 3);
        let palette = [
            VoxelPaletteEntry { rgba: 0, flags: 0 },
            VoxelPaletteEntry { rgba: 0xFF5F_A038, flags: grass_flags },
            VoxelPaletteEntry { rgba: 0xFF28_5C9E, flags: water_flags },
        ];
        let mut voxels = vec![0u16; SECTION_SIZE * SECTION_SIZE * SECTION_SIZE];
        voxels[0] = 1;
        voxels[1] = 2;
        let mesh = build_section_voxel_lod(&voxels, &palette, 0);
        let mut saw_green_top = false;
        let mut saw_brown_side = false;
        let mut saw_glossy_water = false;
        for tri in 0..mesh.triangle_count() {
            let base = tri * MATERIAL_FLOATS_PER_TRIANGLE;
            let r = mesh.materials[base];
            let g = mesh.materials[base + 1];
            let ny = mesh.materials[base + 5];
            let rough = mesh.materials[base + 20];
            if ny > 0.5 && g > r * 1.4 {
                saw_green_top = true;
            }
            if ny.abs() < 0.5 && r > g * 1.2 && rough > 0.7 {
                saw_brown_side = true;
            }
            if rough < 0.15 && mesh.materials[base + 27] > 1.3 {
                saw_glossy_water = true;
            }
        }
        assert!(saw_green_top, "top face should use linear green top color");
        assert!(saw_brown_side, "side face should use packed dirt side color");
        assert!(saw_glossy_water, "water class should emit dielectric water optical ABI");
    }
}
