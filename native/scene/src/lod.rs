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

/// Downsamples a 16^3 section voxel grid into a `grid_size^3` (`grid_size` in {4, 8, 16}) grid
/// by majority/first-solid-voxel occupancy, then runs Binary Greedy Meshing.
pub fn build_section_voxel_lod(
    voxels_16: &[u16],
    palette: &[VoxelPaletteEntry],
    lod_level: u32,
) -> LodMesh {
    assert_eq!(voxels_16.len(), SECTION_SIZE * SECTION_SIZE * SECTION_SIZE);
    let step = match lod_level {
        0 => 1usize,
        1 => 2usize,
        _ => 4usize,
    };
    let dim = SECTION_SIZE / step;
    let scale = step as f32;
    let mut grid = vec![0u16; dim * dim * dim];

    if step == 1 {
        grid.copy_from_slice(voxels_16);
    } else {
        for gz in 0..dim {
            for gy in 0..dim {
                for gx in 0..dim {
                    let mut chosen = 0u16;
                    'cell: for dz in 0..step {
                        for dy in 0..step {
                            for dx in 0..step {
                                let sx = gx * step + dx;
                                let sy = gy * step + dy;
                                let sz = gz * step + dz;
                                let id = voxels_16[(sy * SECTION_SIZE + sz) * SECTION_SIZE + sx];
                                if id != 0 && is_solid(palette, id) {
                                    chosen = id;
                                    break 'cell;
                                }
                            }
                        }
                    }
                    grid[(gy * dim + gz) * dim + gx] = chosen;
                }
            }
        }
    }

    greedy_mesh_grid(&grid, palette, dim, scale)
}

#[inline]
fn is_solid(palette: &[VoxelPaletteEntry], id: u16) -> bool {
    id != 0
        && palette
            .get(id as usize)
            .map_or(false, |entry| (entry.rgba >> 24) != 0)
}

/// Binary-mask 2D greedy mesher across all 6 axis-aligned directions.
pub(crate) fn greedy_mesh_grid(
    grid: &[u16],
    palette: &[VoxelPaletteEntry],
    dim: usize,
    voxel_scale: f32,
) -> LodMesh {
    let mut out = LodMesh::default();
    let idx = |x: usize, y: usize, z: usize| -> usize { (y * dim + z) * dim + x };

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
                        let (x, y, z) = map_axes(axis, slice, u, v);
                        let id = grid[idx(x, y, z)];
                        if !is_solid(palette, id) {
                            continue;
                        }
                        let neighbor_solid = if sign {
                            if slice + 1 < dim {
                                let (ax, ay, az) = map_axes(axis, slice + 1, u, v);
                                is_solid(palette, grid[idx(ax, ay, az)])
                            } else {
                                false
                            }
                        } else if slice > 0 {
                            let (ax, ay, az) = map_axes(axis, slice - 1, u, v);
                            is_solid(palette, grid[idx(ax, ay, az)])
                        } else {
                            false
                        };
                        if !neighbor_solid {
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
    nx: f32,
    ny: f32,
    nz: f32,
    entry: VoxelPaletteEntry,
) {
    let s = (slice as f32 + if sign { 1.0 } else { 0.0 }) * scale;
    let u0 = u as f32 * scale;
    let u1 = (u + w) as f32 * scale;
    let v0 = v as f32 * scale;
    let v1 = (v + h) as f32 * scale;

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

    let r = ((entry.rgba >> 16) & 0xFF) as f32 / 255.0;
    let g = ((entry.rgba >> 8) & 0xFF) as f32 / 255.0;
    let bl = (entry.rgba & 0xFF) as f32 / 255.0;
    let translucent = (entry.flags & 4) != 0;
    let emissive = if (entry.flags & 2) != 0 { 1.0 } else { 0.0 };

    // Match RTest's 28-float (7 vec4) per-triangle material ABI.
    out.materials.extend_from_slice(&[
        r, g, bl, 1.0,
        nx, ny, nz, 0.0,
        0.0, 0.0, 0.0, 0.0,
        0.0, 0.0, if translucent { 0.0 } else { 1.0 }, 0.0,
        0.0, 0.0, 0.0, 0.0,
        0.92, 0.0, emissive, if translucent { 1.04 } else { 0.04 },
        if translucent { 0.02 } else { 0.0 },
        if translucent { 0.02 } else { 0.0 },
        if translucent { 0.02 } else { 0.0 },
        if translucent { 1.5 } else { 1.0 },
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
}
