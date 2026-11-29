//! Native Rust Anvil (.mca) reader, streaming NBT `block_states` parser, and parallel
//! multi-section node-level Binary Greedy Meshing builder.

use crate::lod::{greedy_mesh_grid_padded, LodMesh, VoxelPaletteEntry, SECTION_SIZE};
use flate2::read::{GzDecoder, ZlibDecoder};
use rayon::prelude::*;
use std::collections::HashMap;
use std::io::Read;

#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub struct NodeKey {
    pub level: i32,
    pub x: i32,
    pub y: i32,
    pub z: i32,
}

pub struct BuiltNodeMesh {
    pub key: NodeKey,
    pub mesh: LodMesh,
}

struct DownsampledSection {
    cx: i32,
    sy: i32,
    cz: i32,
    level: i32,
    /// Packed `sub_dim^3` cells in `(y * sub_dim + z) * sub_dim + x` order.
    cells: Vec<VoxelPaletteEntry>,
}

/// Parses a Java-serialized block appearance table:
/// `[u32 count] { [u16 name_len] [utf8 name] [u32 rgba] [u32 flags] }*`
pub fn parse_block_table(bytes: &[u8]) -> Option<HashMap<String, VoxelPaletteEntry>> {
    if bytes.len() < 4 {
        return None;
    }
    let count = u32::from_le_bytes(bytes[0..4].try_into().ok()?) as usize;
    let mut off = 4usize;
    let mut map = HashMap::with_capacity(count);
    for _ in 0..count {
        if off + 2 > bytes.len() {
            return None;
        }
        let name_len = u16::from_le_bytes(bytes[off..off + 2].try_into().ok()?) as usize;
        off += 2;
        if off + name_len + 8 > bytes.len() {
            return None;
        }
        let name = std::str::from_utf8(&bytes[off..off + name_len]).ok()?.to_owned();
        off += name_len;
        let rgba = u32::from_le_bytes(bytes[off..off + 4].try_into().ok()?);
        let flags = u32::from_le_bytes(bytes[off + 4..off + 8].try_into().ok()?);
        off += 8;
        map.insert(name, VoxelPaletteEntry { rgba, flags });
    }
    Some(map)
}

/// Imports one `.mca` region file in parallel on `pool`, returning world-space node meshes.
pub fn import_mca_region(
    pool: &rayon::ThreadPool,
    mca_bytes: &[u8],
    rx: i32,
    rz: i32,
    cam_cx: i32,
    cam_cz: i32,
    far_radius_chunks: i32,
    target_level: i32,
    block_table: &HashMap<String, VoxelPaletteEntry>,
) -> Vec<BuiltNodeMesh> {
    if mca_bytes.len() < 8192 {
        return Vec::new();
    }
    let mut slots = Vec::with_capacity(1024);
    for idx in 0..1024usize {
        let local_cx = (idx & 31) as i32;
        let local_cz = ((idx >> 5) & 31) as i32;
        let cx = rx * 32 + local_cx;
        let cz = rz * 32 + local_cz;
        if (cx - cam_cx).abs() > far_radius_chunks || (cz - cam_cz).abs() > far_radius_chunks {
            continue;
        }
        let hdr = &mca_bytes[idx * 4..idx * 4 + 4];
        let meta = u32::from_be_bytes([hdr[0], hdr[1], hdr[2], hdr[3]]);
        if meta == 0 {
            continue;
        }
        let sector_offset = ((meta >> 8) as usize) * 4096;
        let sector_bytes = ((meta & 0xFF) as usize) * 4096;
        if sector_offset < 8192 || sector_bytes < 5 || sector_offset + 5 > mca_bytes.len() {
            continue;
        }
        let len_hdr = &mca_bytes[sector_offset..sector_offset + 4];
        let stream_len = u32::from_be_bytes([len_hdr[0], len_hdr[1], len_hdr[2], len_hdr[3]]) as usize;
        if stream_len <= 1
            || sector_offset + 4 + stream_len > mca_bytes.len()
            || stream_len > sector_bytes
        {
            continue;
        }
        let version_id = mca_bytes[sector_offset + 4];
        if (version_id & 128) != 0 {
            continue;
        }
        let payload = &mca_bytes[sector_offset + 5..sector_offset + 4 + stream_len];
        slots.push((cx, cz, version_id & 0x7F, payload));
    }

    if slots.is_empty() {
        return Vec::new();
    }

    pool.install(|| {
        let chunk_sections: Vec<Vec<DownsampledSection>> = slots
            .par_iter()
            .filter_map(|&(cx, cz, comp_type, payload)| {
                let mut decompressed = Vec::with_capacity(32 * 1024);
                match comp_type {
                    1 => {
                        let mut dec = GzDecoder::new(payload);
                        dec.read_to_end(&mut decompressed).ok()?;
                    }
                    2 => {
                        let mut dec = ZlibDecoder::new(payload);
                        dec.read_to_end(&mut decompressed).ok()?;
                    }
                    3 => {
                        decompressed.extend_from_slice(payload);
                    }
                    _ => return None,
                }
                let target_level = target_level.clamp(0, 4);
                parse_chunk_sections(&decompressed, cx, cz, target_level, block_table)
            })
            .collect();

        let mut buckets: HashMap<NodeKey, Vec<DownsampledSection>> = HashMap::new();
        for list in chunk_sections {
            for sec in list {
                let span = 1i32 << sec.level;
                let key = NodeKey {
                    level: sec.level,
                    x: sec.cx.div_euclid(span),
                    y: sec.sy.div_euclid(span),
                    z: sec.cz.div_euclid(span),
                };
                buckets.entry(key).or_default().push(sec);
            }
        }

        let keys: Vec<NodeKey> = buckets.keys().copied().collect();
        keys.into_par_iter()
            .filter_map(|key| {
                let secs = buckets.get(&key)?;
                let mesh = build_node_from_downsampled(key, secs, &buckets);
                if mesh.vertices.is_empty() {
                    None
                } else {
                    Some(BuiltNodeMesh { key, mesh })
                }
            })
            .collect()
    })
}

fn intern_palette_entry(
    mut entry: VoxelPaletteEntry,
    level: i32,
    palette: &mut Vec<VoxelPaletteEntry>,
    lookup: &mut HashMap<(u32, u32), u16>,
) -> u16 {
    if (entry.rgba >> 24) == 0 {
        return 0;
    }
    if level >= 3 {
        // Gentle rounded 5-bit quantization only on far L3/L4 so greedy quads merge
        // cleanly without darkening or banding L1/L2.
        let r = (((entry.rgba >> 16) & 0xFF).saturating_add(4) & 0xF8).min(0xFF);
        let g = (((entry.rgba >> 8) & 0xFF).saturating_add(4) & 0xF8).min(0xFF);
        let b = ((entry.rgba & 0xFF).saturating_add(4) & 0xF8).min(0xFF);
        entry.rgba = (entry.rgba & 0xFF00_0000) | (r << 16) | (g << 8) | b;
    }
    if let Some(&existing) = lookup.get(&(entry.rgba, entry.flags)) {
        existing
    } else if palette.len() < u16::MAX as usize {
        let new_id = palette.len() as u16;
        palette.push(entry);
        lookup.insert((entry.rgba, entry.flags), new_id);
        new_id
    } else {
        0
    }
}

fn build_node_from_downsampled(
    key: NodeKey,
    secs: &[DownsampledSection],
    all_buckets: &HashMap<NodeKey, Vec<DownsampledSection>>,
) -> LodMesh {
    let span = 1usize << key.level;
    let sub_dim = SECTION_SIZE >> key.level;
    let node_dim = span * sub_dim; // 16 for both level 1 (2*8) and level 2 (4*4)
    let pdim = node_dim + 2;
    let scale = (1usize << key.level) as f32;

    let mut padded = vec![0u16; pdim * pdim * pdim];
    let mut palette = Vec::with_capacity(64);
    palette.push(VoxelPaletteEntry { rgba: 0, flags: 0 });
    let mut lookup: HashMap<(u32, u32), u16> = HashMap::with_capacity(64);
    let pidx = |x: usize, y: usize, z: usize| -> usize { (y * pdim + z) * pdim + x };

    for sec in secs {
        let lx = sec.cx.rem_euclid(span as i32) as usize;
        let ly = sec.sy.rem_euclid(span as i32) as usize;
        let lz = sec.cz.rem_euclid(span as i32) as usize;
        let bx = lx * sub_dim;
        let by = ly * sub_dim;
        let bz = lz * sub_dim;

        for gy in 0..sub_dim {
            for gz in 0..sub_dim {
                for gx in 0..sub_dim {
                    let entry = sec.cells[(gy * sub_dim + gz) * sub_dim + gx];
                    let id = intern_palette_entry(entry, key.level, &mut palette, &mut lookup);
                    if id != 0 {
                        padded[pidx(bx + gx + 1, by + gy + 1, bz + gz + 1)] = id;
                    }
                }
            }
        }
    }

    // Populate the 1-voxel border from the 6 neighboring LOD nodes in the same region
    // so hidden interior faces between adjacent nodes are culled.
    let neighbor_dirs: [(i32, i32, i32); 6] = [
        (-1, 0, 0),
        (1, 0, 0),
        (0, -1, 0),
        (0, 1, 0),
        (0, 0, -1),
        (0, 0, 1),
    ];
    for (dx, dy, dz) in neighbor_dirs {
        let nkey = NodeKey {
            level: key.level,
            x: key.x + dx,
            y: key.y + dy,
            z: key.z + dz,
        };
        let Some(nsecs) = all_buckets.get(&nkey) else {
            continue;
        };
        for sec in nsecs {
            let lx = sec.cx.rem_euclid(span as i32) as usize;
            let ly = sec.sy.rem_euclid(span as i32) as usize;
            let lz = sec.cz.rem_euclid(span as i32) as usize;
            if dx == -1 && lx != span - 1 { continue; }
            if dx == 1 && lx != 0 { continue; }
            if dy == -1 && ly != span - 1 { continue; }
            if dy == 1 && ly != 0 { continue; }
            if dz == -1 && lz != span - 1 { continue; }
            if dz == 1 && lz != 0 { continue; }

            let bx = lx * sub_dim;
            let by = ly * sub_dim;
            let bz = lz * sub_dim;

            if dx != 0 {
                let src_x = if dx == -1 { sub_dim - 1 } else { 0 };
                let dst_x = if dx == -1 { 0 } else { node_dim + 1 };
                for gy in 0..sub_dim {
                    for gz in 0..sub_dim {
                        let entry = sec.cells[(gy * sub_dim + gz) * sub_dim + src_x];
                        let id = intern_palette_entry(entry, key.level, &mut palette, &mut lookup);
                        if id != 0 {
                            padded[pidx(dst_x, by + gy + 1, bz + gz + 1)] = id;
                        }
                    }
                }
            } else if dy != 0 {
                let src_y = if dy == -1 { sub_dim - 1 } else { 0 };
                let dst_y = if dy == -1 { 0 } else { node_dim + 1 };
                for gz in 0..sub_dim {
                    for gx in 0..sub_dim {
                        let entry = sec.cells[(src_y * sub_dim + gz) * sub_dim + gx];
                        let id = intern_palette_entry(entry, key.level, &mut palette, &mut lookup);
                        if id != 0 {
                            padded[pidx(bx + gx + 1, dst_y, bz + gz + 1)] = id;
                        }
                    }
                }
            } else {
                let src_z = if dz == -1 { sub_dim - 1 } else { 0 };
                let dst_z = if dz == -1 { 0 } else { node_dim + 1 };
                for gy in 0..sub_dim {
                    for gx in 0..sub_dim {
                        let entry = sec.cells[(gy * sub_dim + src_z) * sub_dim + gx];
                        let id = intern_palette_entry(entry, key.level, &mut palette, &mut lookup);
                        if id != 0 {
                            padded[pidx(bx + gx + 1, by + gy + 1, dst_z)] = id;
                        }
                    }
                }
            }
        }
    }

    let mut mesh = greedy_mesh_grid_padded(&padded, &palette, node_dim, scale);
    if !mesh.vertices.is_empty() {
        let world_size = (span * SECTION_SIZE) as f32;
        let ox = key.x as f32 * world_size;
        let oy = key.y as f32 * world_size;
        let oz = key.z as f32 * world_size;
        for chunk in mesh.vertices.chunks_exact_mut(3) {
            chunk[0] += ox;
            chunk[1] += oy;
            chunk[2] += oz;
        }
    }
    mesh
}

// --- Zero-allocation streaming NBT scanner for chunk `sections[].block_states` ---

struct NbtCursor<'a> {
    data: &'a [u8],
    pos: usize,
}

impl<'a> NbtCursor<'a> {
    fn new(data: &'a [u8]) -> Self {
        Self { data, pos: 0 }
    }

    #[inline]
    fn read_u8(&mut self) -> Option<u8> {
        let b = *self.data.get(self.pos)?;
        self.pos += 1;
        Some(b)
    }

    #[inline]
    fn read_u16(&mut self) -> Option<u16> {
        let s = self.data.get(self.pos..self.pos + 2)?;
        self.pos += 2;
        Some(u16::from_be_bytes([s[0], s[1]]))
    }

    #[inline]
    fn read_i32(&mut self) -> Option<i32> {
        let s = self.data.get(self.pos..self.pos + 4)?;
        self.pos += 4;
        Some(i32::from_be_bytes([s[0], s[1], s[2], s[3]]))
    }

    #[inline]
    fn read_str(&mut self) -> Option<&'a str> {
        let len = self.read_u16()? as usize;
        let s = self.data.get(self.pos..self.pos + len)?;
        self.pos += len;
        std::str::from_utf8(s).ok()
    }

    #[inline]
    fn skip(&mut self, n: usize) -> Option<()> {
        if self.pos + n > self.data.len() {
            return None;
        }
        self.pos += n;
        Some(())
    }

    fn skip_payload(&mut self, tag_id: u8) -> Option<()> {
        match tag_id {
            0 => Some(()),
            1 => self.skip(1),
            2 => self.skip(2),
            3 | 5 => self.skip(4),
            4 | 6 => self.skip(8),
            7 => {
                let len = self.read_i32()? as usize;
                self.skip(len)
            }
            8 => {
                let len = self.read_u16()? as usize;
                self.skip(len)
            }
            9 => {
                let elem_tag = self.read_u8()?;
                let count = self.read_i32()?;
                if count < 0 {
                    return None;
                }
                for _ in 0..count {
                    self.skip_payload(elem_tag)?;
                }
                Some(())
            }
            10 => loop {
                let child_tag = self.read_u8()?;
                if child_tag == 0 {
                    return Some(());
                }
                let name_len = self.read_u16()? as usize;
                self.skip(name_len)?;
                self.skip_payload(child_tag)?;
            },
            11 => {
                let len = self.read_i32()? as usize;
                self.skip(len.checked_mul(4)?)
            }
            12 => {
                let len = self.read_i32()? as usize;
                self.skip(len.checked_mul(8)?)
            }
            _ => None,
        }
    }
}

fn parse_chunk_sections(
    nbt: &[u8],
    cx: i32,
    cz: i32,
    target_level: i32,
    block_table: &HashMap<String, VoxelPaletteEntry>,
) -> Option<Vec<DownsampledSection>> {
    let mut cur = NbtCursor::new(nbt);
    let root_tag = cur.read_u8()?;
    if root_tag != 10 {
        return None;
    }
    let _root_name = cur.read_str()?;

    let mut out = Vec::new();
    loop {
        let tag = cur.read_u8()?;
        if tag == 0 {
            break;
        }
        let name = cur.read_str()?;
        if name == "sections" && tag == 9 {
            let elem_tag = cur.read_u8()?;
            let count = cur.read_i32()?;
            if elem_tag == 10 && count > 0 {
                for _ in 0..count {
                    if let Some(sec) =
                        parse_single_section(&mut cur, cx, cz, target_level, block_table)
                    {
                        out.push(sec);
                    }
                }
            } else if count > 0 {
                for _ in 0..count {
                    cur.skip_payload(elem_tag)?;
                }
            }
            break;
        } else {
            cur.skip_payload(tag)?;
        }
    }
    if out.is_empty() {
        None
    } else {
        Some(out)
    }
}

fn parse_single_section(
    cur: &mut NbtCursor<'_>,
    cx: i32,
    cz: i32,
    target_level: i32,
    block_table: &HashMap<String, VoxelPaletteEntry>,
) -> Option<DownsampledSection> {
    let mut sy: Option<i32> = None;
    let mut palette: Vec<VoxelPaletteEntry> = Vec::new();
    let mut data_longs_offset: Option<(usize, usize)> = None;

    loop {
        let tag = cur.read_u8()?;
        if tag == 0 {
            break;
        }
        let name = cur.read_str()?;
        if name == "Y" && tag == 1 {
            sy = Some(cur.read_u8()? as i8 as i32);
        } else if name == "block_states" && tag == 10 {
            parse_block_states(cur, block_table, &mut palette, &mut data_longs_offset)?;
        } else {
            cur.skip_payload(tag)?;
        }
    }

    let sy = sy?;
    if palette.is_empty() || !palette.iter().any(|e| (e.rgba >> 24) != 0) {
        return None;
    }

    let step = 1usize << target_level;
    let sub_dim = SECTION_SIZE >> target_level;
    let mut cells = vec![VoxelPaletteEntry::default(); sub_dim * sub_dim * sub_dim];

    if palette.len() == 1 {
        let only = palette[0];
        if (only.rgba >> 24) == 0 {
            return None;
        }
        cells.fill(only);
        return Some(DownsampledSection {
            cx,
            sy,
            cz,
            level: target_level,
            cells,
        });
    }

    let (long_start, long_count) = data_longs_offset?;
    let bits = (32 - ((palette.len() - 1) as u32).leading_zeros()).max(4) as usize;
    let per_long = 64 / bits;
    let mask = (1u64 << bits) - 1;
    let raw_longs = cur.data.get(long_start..long_start + long_count * 8)?;

    let mut any_solid = false;
    let min_solid = if step >= 4 { (step * step) / 4 } else { 1 };
    let mut counts_idx = [0usize; 16];
    let mut counts_wt = [0u32; 16];
    for gy in 0..sub_dim {
        for gz in 0..sub_dim {
            for gx in 0..sub_dim {
                // Voxy-style surface-weighted majority vote across the top occupied layers.
                let mut used = 0usize;
                let mut total_solid = 0usize;
                let mut top_y = usize::MAX;
                for dy in (0..step).rev() {
                    let y = gy * step + dy;
                    let mut layer_solid = 0usize;
                    for dz in 0..step {
                        let z = gz * step + dz;
                        for dx in 0..step {
                            let x = gx * step + dx;
                            let idx = (y * SECTION_SIZE + z) * SECTION_SIZE + x;
                            let long_idx = idx / per_long;
                            if long_idx >= long_count {
                                continue;
                            }
                            let word_off = long_idx * 8;
                            let word = u64::from_be_bytes([
                                raw_longs[word_off],
                                raw_longs[word_off + 1],
                                raw_longs[word_off + 2],
                                raw_longs[word_off + 3],
                                raw_longs[word_off + 4],
                                raw_longs[word_off + 5],
                                raw_longs[word_off + 6],
                                raw_longs[word_off + 7],
                            ]);
                            let bit_off = (idx % per_long) * bits;
                            let pal_idx = ((word >> bit_off) & mask) as usize;
                            if let Some(&entry) = palette.get(pal_idx) {
                                if (entry.rgba >> 24) != 0 {
                                    layer_solid += 1;
                                    total_solid += 1;
                                    if top_y == usize::MAX {
                                        top_y = dy;
                                    }
                                    let w = if dy == top_y { 3u32 } else { 1u32 };
                                    let mut found = false;
                                    for k in 0..used {
                                        if counts_idx[k] == pal_idx {
                                            counts_wt[k] += w;
                                            found = true;
                                            break;
                                        }
                                    }
                                    if !found && used < counts_idx.len() {
                                        counts_idx[used] = pal_idx;
                                        counts_wt[used] = w;
                                        used += 1;
                                    }
                                }
                            }
                        }
                    }
                    if top_y != usize::MAX && top_y.saturating_sub(dy) >= 1 && layer_solid > 0 {
                        break;
                    }
                }
                if total_solid >= min_solid {
                    let mut best_wt = 0u32;
                    let mut best_pal = 0usize;
                    for k in 0..used {
                        if counts_wt[k] > best_wt {
                            best_wt = counts_wt[k];
                            best_pal = counts_idx[k];
                        }
                    }
                    if best_wt > 0 {
                        let mut chosen = palette[best_pal];
                        // Record the exact top-most occupied sub-voxel layer for water so L1..L4
                        // ocean/lake surfaces align to the exact real blockY + 8/9 elevation.
                        if ((chosen.flags >> 3) & 0x7) == 1 && top_y < step {
                            let sub_drop = (step - 1 - top_y).min(15) as u32;
                            chosen.rgba = ((sub_drop + 1) << 24) | (chosen.rgba & 0x00FF_FFFF);
                        }
                        cells[(gy * sub_dim + gz) * sub_dim + gx] = chosen;
                        any_solid = true;
                    }
                }
            }
        }
    }

    if !any_solid {
        return None;
    }

    Some(DownsampledSection {
        cx,
        sy,
        cz,
        level: target_level,
        cells,
    })
}

fn parse_block_states(
    cur: &mut NbtCursor<'_>,
    block_table: &HashMap<String, VoxelPaletteEntry>,
    palette: &mut Vec<VoxelPaletteEntry>,
    data_longs_offset: &mut Option<(usize, usize)>,
) -> Option<()> {
    loop {
        let tag = cur.read_u8()?;
        if tag == 0 {
            return Some(());
        }
        let name = cur.read_str()?;
        if name == "palette" && tag == 9 {
            let elem_tag = cur.read_u8()?;
            let count = cur.read_i32()?;
            if elem_tag == 10 && count > 0 {
                palette.reserve(count as usize);
                for _ in 0..count {
                    let mut block_name: Option<&str> = None;
                    loop {
                        let ctag = cur.read_u8()?;
                        if ctag == 0 {
                            break;
                        }
                        let cname = cur.read_str()?;
                        if cname == "Name" && ctag == 8 {
                            block_name = cur.read_str();
                        } else {
                            cur.skip_payload(ctag)?;
                        }
                    }
                    let entry = block_name
                        .and_then(|n| block_table.get(n).copied())
                        .unwrap_or_default();
                    palette.push(entry);
                }
            } else if count > 0 {
                for _ in 0..count {
                    cur.skip_payload(elem_tag)?;
                }
            }
        } else if name == "data" && tag == 12 {
            let count = cur.read_i32()?;
            if count > 0 {
                let start = cur.pos;
                cur.skip((count as usize).checked_mul(8)?)?;
                *data_longs_offset = Some((start, count as usize));
            }
        } else {
            cur.skip_payload(tag)?;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use flate2::write::ZlibEncoder;
    use flate2::Compression;
    use std::io::Write;

    fn write_str(buf: &mut Vec<u8>, s: &str) {
        buf.extend_from_slice(&(s.len() as u16).to_be_bytes());
        buf.extend_from_slice(s.as_bytes());
    }

    #[test]
    fn parses_synthetic_mca_region_and_meshes_node() {
        // Build minimal NBT chunk with 1 solid section at Y=0.
        let mut nbt = Vec::new();
        nbt.push(10); // root compound
        write_str(&mut nbt, "");
        nbt.push(9); // list "sections"
        write_str(&mut nbt, "sections");
        nbt.push(10); // element type: compound
        nbt.extend_from_slice(&1i32.to_be_bytes());
        // section 0:
        nbt.push(1); // byte Y
        write_str(&mut nbt, "Y");
        nbt.push(0);
        nbt.push(10); // compound block_states
        write_str(&mut nbt, "block_states");
        nbt.push(9); // list palette
        write_str(&mut nbt, "palette");
        nbt.push(10); // compound
        nbt.extend_from_slice(&1i32.to_be_bytes());
        nbt.push(8); // string Name
        write_str(&mut nbt, "Name");
        write_str(&mut nbt, "minecraft:stone");
        nbt.push(0); // end palette entry
        nbt.push(0); // end block_states
        nbt.push(0); // end section
        nbt.push(0); // end root

        let mut encoder = ZlibEncoder::new(Vec::new(), Compression::fast());
        encoder.write_all(&nbt).unwrap();
        let compressed = encoder.finish().unwrap();

        let mut mca = vec![0u8; 8192 + 4096];
        // Chunk (0, 0) at sector 2, count 1
        let meta = (2u32 << 8) | 1u32;
        mca[0..4].copy_from_slice(&meta.to_be_bytes());
        let stream_len = (compressed.len() + 1) as u32;
        mca[8192..8196].copy_from_slice(&stream_len.to_be_bytes());
        mca[8196] = 2; // zlib
        mca[8197..8197 + compressed.len()].copy_from_slice(&compressed);

        let mut table = HashMap::new();
        table.insert(
            "minecraft:stone".to_owned(),
            VoxelPaletteEntry {
                rgba: 0xFF808080,
                flags: 1,
            },
        );

        let pool = rayon::ThreadPoolBuilder::new().num_threads(2).build().unwrap();
        let nodes = import_mca_region(&pool, &mca, 0, 0, 0, 0, 32, 0, &table);
        assert_eq!(nodes.len(), 1);
        assert_eq!(nodes[0].key, NodeKey { level: 0, x: 0, y: 0, z: 0 });
        assert_eq!(nodes[0].mesh.triangle_count(), 12);
    }
}
