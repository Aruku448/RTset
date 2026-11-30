//! Local power-weighted Morton-ordered binary light tree builder for emitting sections.
//!
//! Matches Java `RayTracingLightTree.extractSectionEmitters` + `buildLocalSubtree` word-for-word.

const MATERIAL_STRIDE: usize = 28;
const MATERIAL_TINT_OFFSET: usize = 0;
const MATERIAL_NORMAL_OFFSET: usize = 4;
const MATERIAL_TEXTURE_KIND_OFFSET: usize = 15;
const MATERIAL_EMISSION_OFFSET: usize = 22;
const HEADER_WORDS: usize = 8;
const NODE_WORDS: usize = 8;
const EMITTER_WORDS: usize = 16;
const SECTION_META_WORDS: usize = 16;
const LOCAL_HEADER_WORDS: usize = 4;
const LEAF_FLAG: u32 = 0x8000_0000;
pub const FULL_SPHERE_CONE: u32 = 0xFF00_0000;
const TWO_SIDED_EMITTER_AREA_THRESHOLD: f32 = 0.08;
const REFERENCE_EMITTER_AREA: f32 = 0.5;
const SECTION_EMITTER_STRIDE: usize = 15;
const MAX_SECTION_EMITTERS: usize = 65535;

/// Packed 32-bit Emitter Bounding Cone (Conty & Kulla 2018):
/// - bits 0..11:  octahedral axis X quantized in [0, 4095]
/// - bits 12..23: octahedral axis Y quantized in [0, 4095]
/// - bits 24..31: half-angle theta_o in [0, pi] quantized in [0, 255] (ceil for conservatism; 255 = full sphere)
#[inline]
pub fn pack_cone(nx: f32, ny: f32, nz: f32, theta_o: f32) -> u32 {
    if !theta_o.is_finite() || theta_o >= std::f32::consts::PI {
        return FULL_SPHERE_CONE;
    }
    let qt = ((theta_o.max(0.0) / std::f32::consts::PI).min(1.0) * 255.0).ceil() as u32;
    if qt >= 255 {
        return FULL_SPHERE_CONE;
    }
    let l1 = nx.abs() + ny.abs() + nz.abs();
    if !(l1 > 1.0e-8) || !l1.is_finite() {
        return FULL_SPHERE_CONE;
    }
    let mut px = nx / l1;
    let mut py = ny / l1;
    if nz < 0.0 {
        let tx = (1.0 - py.abs()) * if px >= 0.0 { 1.0 } else { -1.0 };
        let ty = (1.0 - px.abs()) * if py >= 0.0 { 1.0 } else { -1.0 };
        px = tx;
        py = ty;
    }
    let qx = (((px * 0.5 + 0.5).clamp(0.0, 1.0) * 4095.0) + 0.5).floor() as u32;
    let qy = (((py * 0.5 + 0.5).clamp(0.0, 1.0) * 4095.0) + 0.5).floor() as u32;
    qx.min(4095) | (qy.min(4095) << 12) | (qt << 24)
}

#[inline]
pub fn unpack_cone(packed: u32) -> ([f32; 3], f32) {
    let qt = (packed >> 24) & 0xFF;
    if qt >= 255 {
        return ([0.0, 1.0, 0.0], std::f32::consts::PI);
    }
    let theta_o = (qt as f32) * (std::f32::consts::PI / 255.0);
    let qx = (packed & 0xFFF) as f32;
    let qy = ((packed >> 12) & 0xFFF) as f32;
    let mut px = (qx / 4095.0) * 2.0 - 1.0;
    let mut py = (qy / 4095.0) * 2.0 - 1.0;
    let pz = 1.0 - px.abs() - py.abs();
    if pz < 0.0 {
        let tx = (1.0 - py.abs()) * if px >= 0.0 { 1.0 } else { -1.0 };
        let ty = (1.0 - px.abs()) * if py >= 0.0 { 1.0 } else { -1.0 };
        px = tx;
        py = ty;
    }
    let len = (px * px + py * py + pz * pz).sqrt();
    if len > 1.0e-8 {
        ([px / len, py / len, pz / len], theta_o)
    } else {
        ([0.0, 1.0, 0.0], std::f32::consts::PI)
    }
}

/// Conty & Kulla (2018) bounding cone union of two packed cones.
#[inline]
pub fn merge_cones(packed_a: u32, packed_b: u32) -> u32 {
    let qt_a = (packed_a >> 24) & 0xFF;
    let qt_b = (packed_b >> 24) & 0xFF;
    if qt_a >= 255 || qt_b >= 255 {
        return FULL_SPHERE_CONE;
    }
    if packed_a == packed_b {
        return packed_a;
    }
    let (pa, pb) = if qt_a >= qt_b {
        (packed_a, packed_b)
    } else {
        (packed_b, packed_a)
    };
    let (ax, theta_a) = unpack_cone(pa);
    let (bx, theta_b) = unpack_cone(pb);
    let cos_d = (ax[0] * bx[0] + ax[1] * bx[1] + ax[2] * bx[2]).clamp(-1.0, 1.0);
    let theta_d = cos_d.acos();
    if (theta_d + theta_b).min(std::f32::consts::PI) <= theta_a {
        return pa;
    }
    let theta_o = (theta_a + theta_d + theta_b) * 0.5;
    if theta_o >= std::f32::consts::PI {
        return FULL_SPHERE_CONE;
    }
    let theta_r = theta_o - theta_a;
    let ox = bx[0] - ax[0] * cos_d;
    let oy = bx[1] - ax[1] * cos_d;
    let oz = bx[2] - ax[2] * cos_d;
    let olen = (ox * ox + oy * oy + oz * oz).sqrt();
    let (ux, uy, uz) = if olen > 1.0e-6 {
        (ox / olen, oy / olen, oz / olen)
    } else {
        let (px, py, pz) = if ax[0].abs() < 0.9 {
            (1.0f32, 0.0, 0.0)
        } else {
            (0.0, 1.0, 0.0)
        };
        let cx = ax[1] * pz - ax[2] * py;
        let cy = ax[2] * px - ax[0] * pz;
        let cz = ax[0] * py - ax[1] * px;
        let clen = (cx * cx + cy * cy + cz * cz).sqrt();
        if clen > 1.0e-8 {
            (cx / clen, cy / clen, cz / clen)
        } else {
            return FULL_SPHERE_CONE;
        }
    };
    let cr = theta_r.cos();
    let sr = theta_r.sin();
    let mx = ax[0] * cr + ux * sr;
    let my = ax[1] * cr + uy * sr;
    let mz = ax[2] * cr + uz * sr;
    let mlen = (mx * mx + my * my + mz * mz).sqrt();
    if !(mlen > 1.0e-8) {
        return FULL_SPHERE_CONE;
    }
    pack_cone(mx / mlen, my / mlen, mz / mlen, theta_o)
}

#[repr(C)]
#[derive(Clone, Copy, Debug)]
pub struct RtestTopSectionInput {
    pub min_x: f32,
    pub min_y: f32,
    pub min_z: f32,
    pub max_x: f32,
    pub max_y: f32,
    pub max_z: f32,
    pub total_power: f32,
    pub packed_cone: u32,
    pub sx: f32,
    pub sy: f32,
    pub sz: f32,
    pub emitter_count: u32,
    pub material_base: u32,
    pub triangle_count: u32,
    pub section_index: u32,
    pub local_word_len: u32,
}

pub struct TopLightTreeOutput {
    pub words: Vec<u32>,
    pub packed_src: Vec<u32>,
    pub total_emitters: u32,
}

pub struct SectionEmittersOutput {
    pub count: u32,
    pub local_words: Vec<u32>,
    /// `[minX, minY, minZ, maxX, maxY, maxZ, totalPower]`
    pub bounds: [f32; 7],
}

impl SectionEmittersOutput {
    pub fn empty() -> Self {
        Self {
            count: 0,
            local_words: Vec::new(),
            bounds: [0.0; 7],
        }
    }
}

#[inline]
fn finite_non_negative(value: f32) -> f32 {
    if value.is_finite() {
        value.max(0.0)
    } else {
        0.0
    }
}

#[inline]
fn decode_srgb(encoded: f32) -> f32 {
    let encoded = encoded.min(1.0);
    if encoded <= 0.04045 {
        encoded / 12.92
    } else {
        (((encoded + 0.055) / 1.055) as f64).powf(2.4f32 as f64) as f32
    }
}

#[inline]
fn emitter_importance(materials: &[f32], material_offset: usize) -> f32 {
    let mut red = finite_non_negative(materials[material_offset + MATERIAL_TINT_OFFSET]);
    let mut green = finite_non_negative(materials[material_offset + MATERIAL_TINT_OFFSET + 1]);
    let mut blue = finite_non_negative(materials[material_offset + MATERIAL_TINT_OFFSET + 2]);
    if materials[material_offset + MATERIAL_TEXTURE_KIND_OFFSET] > 0.5 {
        red = decode_srgb(red);
        green = decode_srgb(green);
        blue = decode_srgb(blue);
        let working_red = 0.6274039 * red + 0.3292830 * green + 0.0433131 * blue;
        let working_green = 0.0690973 * red + 0.9195404 * green + 0.0113623 * blue;
        let working_blue = 0.0163914 * red + 0.0880133 * green + 0.8955953 * blue;
        red = working_red;
        green = working_green;
        blue = working_blue;
    }
    red.max(green.max(blue)).max(1.0e-5)
}

#[inline]
fn quantize(v: f32, min: f32, max: f32) -> u32 {
    if max > min {
        (((v - min) / (max - min) * 1023.0) as i32).clamp(0, 1023) as u32
    } else {
        0
    }
}

#[inline]
fn spread(v: u32) -> u32 {
    let mut v = (v | (v << 16)) & 0x0300_00FF;
    v = (v | (v << 8)) & 0x0300_F00F;
    v = (v | (v << 4)) & 0x030C_30C3;
    v = (v | (v << 2)) & 0x0924_9249;
    v
}

#[inline]
fn morton(x: f32, y: f32, z: f32, min: &[f32; 3], max: &[f32; 3]) -> u32 {
    spread(quantize(x, min[0], max[0]))
        | (spread(quantize(y, min[1], max[1])) << 1)
        | (spread(quantize(z, min[2], max[2])) << 2)
}

fn radix_sort_by_keys(keys: &[u32], order: &mut [usize]) {
    let n = order.len();
    let mut scratch = vec![0usize; n];
    let mut counts = [0usize; 256];
    let mut from_is_order = true;

    for shift in (0..32).step_by(8) {
        counts.fill(0);
        let (from, to): (&[usize], &mut [usize]) = if from_is_order {
            (&*order, &mut scratch)
        } else {
            (&scratch, &mut *order)
        };
        for &idx in from {
            counts[((keys[idx] >> shift) & 255) as usize] += 1;
        }
        let mut cursor = 0usize;
        for c in &mut counts {
            let count = *c;
            *c = cursor;
            cursor += count;
        }
        for &idx in from {
            let b = ((keys[idx] >> shift) & 255) as usize;
            let dst = counts[b];
            counts[b] = dst + 1;
            to[dst] = idx;
        }
        from_is_order = !from_is_order;
    }
    // 4 passes -> from_is_order is true again, so `order` holds the sorted result.
    debug_assert!(from_is_order);
}

#[allow(clippy::too_many_arguments)]
fn pack_local_leaves(
    floats: &[f32],
    local_triangles: &[u32],
    order: &[usize],
    k: usize,
    node: usize,
    rank: usize,
    words: &mut [u32],
    emitters_off: usize,
    packed_by_source: &mut [u32],
) -> usize {
    if node < k - 1 {
        let rank = pack_local_leaves(
            floats,
            local_triangles,
            order,
            k,
            2 * node + 1,
            rank,
            words,
            emitters_off,
            packed_by_source,
        );
        return pack_local_leaves(
            floats,
            local_triangles,
            order,
            k,
            2 * node + 2,
            rank,
            words,
            emitters_off,
            packed_by_source,
        );
    }
    let packed = node - (k - 1);
    let src = order[rank];
    packed_by_source[src] = packed as u32;
    let f = src * SECTION_EMITTER_STRIDE;
    let c = emitters_off + packed * EMITTER_WORDS;
    words[c] = floats[f].to_bits();
    words[c + 1] = floats[f + 1].to_bits();
    words[c + 2] = floats[f + 2].to_bits();
    words[c + 3] = floats[f + 12].to_bits();
    words[c + 4] = floats[f + 3].to_bits();
    words[c + 5] = floats[f + 4].to_bits();
    words[c + 6] = floats[f + 5].to_bits();
    words[c + 7] = floats[f + 13].to_bits();
    words[c + 8] = floats[f + 6].to_bits();
    words[c + 9] = floats[f + 7].to_bits();
    words[c + 10] = floats[f + 8].to_bits();
    words[c + 11] = floats[f + 14].to_bits();
    words[c + 12] = floats[f + 9].to_bits();
    words[c + 13] = floats[f + 10].to_bits();
    words[c + 14] = floats[f + 11].to_bits();
    words[c + 15] = local_triangles[src];
    rank + 1
}

fn reduce_local_heap(
    words: &mut [u32],
    nodes_off: usize,
    forward_off: usize,
    reverse_off: usize,
    emitters_off: usize,
    leaf_nodes_off: usize,
    n: usize,
) {
    let node_count = 2 * n - 1;
    for node in (0..node_count).rev() {
        let b = nodes_off + node * NODE_WORDS;
        if node >= n - 1 {
            let packed = node - (n - 1);
            let e = emitters_off + packed * EMITTER_WORDS;
            for a in 0..3 {
                let p = f32::from_bits(words[e + a]);
                let q = p + f32::from_bits(words[e + 4 + a]);
                let r = p + f32::from_bits(words[e + 8 + a]);
                words[b + a] = p.min(q.min(r)).to_bits();
                words[b + 4 + a] = p.max(q.max(r)).to_bits();
            }
            words[b + 3] = words[e + 11];
            let area = f32::from_bits(words[e + 3]);
            words[b + 7] = if area < TWO_SIDED_EMITTER_AREA_THRESHOLD {
                FULL_SPHERE_CONE
            } else {
                pack_cone(
                    f32::from_bits(words[e + 12]),
                    f32::from_bits(words[e + 13]),
                    f32::from_bits(words[e + 14]),
                    0.0,
                )
            };
            words[forward_off + node] = (packed as u32) | LEAF_FLAG;
            words[leaf_nodes_off + packed] = node as u32;
        } else {
            let left = 2 * node + 1;
            let right = left + 1;
            let l = nodes_off + left * NODE_WORDS;
            let r = nodes_off + right * NODE_WORDS;
            for a in 0..3 {
                let min_v = f32::from_bits(words[l + a]).min(f32::from_bits(words[r + a]));
                let max_v = f32::from_bits(words[l + 4 + a]).max(f32::from_bits(words[r + 4 + a]));
                words[b + a] = min_v.to_bits();
                words[b + 4 + a] = max_v.to_bits();
            }
            let sum_power = f32::from_bits(words[l + 3]) + f32::from_bits(words[r + 3]);
            words[b + 3] = sum_power.to_bits();
            words[b + 7] = merge_cones(words[l + 7], words[r + 7]);
            words[forward_off + node] = left as u32;
        }
        words[reverse_off + node] = if node == 0 {
            u32::MAX
        } else {
            ((node - 1) / 2) as u32
        };
    }
}

#[allow(clippy::too_many_arguments)]
fn pack_top_sections(
    sections: &[RtestTopSectionInput],
    order: &[usize],
    section_count: usize,
    node: usize,
    rank: usize,
    words: &mut [u32],
    section_meta_off: usize,
    section_cones_off: usize,
    packed_by_source: &mut [u32],
    packed_src: &mut [u32],
    cumulative: &mut u32,
    local_cursor: &mut u32,
    top_level_only: bool,
) -> usize {
    if node < section_count - 1 {
        let rank = pack_top_sections(
            sections,
            order,
            section_count,
            2 * node + 1,
            rank,
            words,
            section_meta_off,
            section_cones_off,
            packed_by_source,
            packed_src,
            cumulative,
            local_cursor,
            top_level_only,
        );
        return pack_top_sections(
            sections,
            order,
            section_count,
            2 * node + 2,
            rank,
            words,
            section_meta_off,
            section_cones_off,
            packed_by_source,
            packed_src,
            cumulative,
            local_cursor,
            top_level_only,
        );
    }
    let packed = node - (section_count - 1);
    let src = order[rank];
    packed_by_source[src] = packed as u32;
    packed_src[packed] = src as u32;
    let sec = &sections[src];
    let local_base = if top_level_only {
        0
    } else {
        let base = *local_cursor;
        *local_cursor = base.wrapping_add(sec.local_word_len);
        base
    };
    let sm = section_meta_off + packed * SECTION_META_WORDS;
    words[sm] = (sec.sx + sec.min_x).to_bits();
    words[sm + 1] = (sec.sy + sec.min_y).to_bits();
    words[sm + 2] = (sec.sz + sec.min_z).to_bits();
    words[sm + 3] = sec.total_power.to_bits();
    words[sm + 4] = (sec.sx + sec.max_x).to_bits();
    words[sm + 5] = (sec.sy + sec.max_y).to_bits();
    words[sm + 6] = (sec.sz + sec.max_z).to_bits();
    words[sm + 7] = local_base;
    words[sm + 8] = sec.sx.to_bits();
    words[sm + 9] = sec.sy.to_bits();
    words[sm + 10] = sec.sz.to_bits();
    words[sm + 11] = sec.emitter_count;
    words[sm + 12] = sec.material_base;
    words[sm + 13] = sec.triangle_count;
    words[sm + 14] = *cumulative;
    words[sm + 15] = sec.section_index;
    words[section_cones_off + packed] = sec.packed_cone;
    *cumulative = cumulative.wrapping_add(sec.emitter_count);
    rank + 1
}

#[allow(clippy::too_many_arguments)]
fn reduce_top_heap(
    words: &mut [u32],
    nodes_off: usize,
    forward_off: usize,
    reverse_off: usize,
    section_meta_off: usize,
    leaf_nodes_off: usize,
    section_cones_off: usize,
    n: usize,
) {
    let node_count = 2 * n - 1;
    for node in (0..node_count).rev() {
        let b = nodes_off + node * NODE_WORDS;
        if node >= n - 1 {
            let packed = node - (n - 1);
            let e = section_meta_off + packed * SECTION_META_WORDS;
            words[b] = words[e];
            words[b + 1] = words[e + 1];
            words[b + 2] = words[e + 2];
            words[b + 3] = words[e + 3];
            words[b + 4] = words[e + 4];
            words[b + 5] = words[e + 5];
            words[b + 6] = words[e + 6];
            words[b + 7] = words[section_cones_off + packed];
            words[forward_off + node] = (packed as u32) | LEAF_FLAG;
            words[leaf_nodes_off + packed] = node as u32;
        } else {
            let left = 2 * node + 1;
            let right = left + 1;
            let l = nodes_off + left * NODE_WORDS;
            let r = nodes_off + right * NODE_WORDS;
            for a in 0..3 {
                let min_v = f32::from_bits(words[l + a]).min(f32::from_bits(words[r + a]));
                let max_v = f32::from_bits(words[l + 4 + a]).max(f32::from_bits(words[r + 4 + a]));
                words[b + a] = min_v.to_bits();
                words[b + 4 + a] = max_v.to_bits();
            }
            let sum_power = f32::from_bits(words[l + 3]) + f32::from_bits(words[r + 3]);
            words[b + 3] = sum_power.to_bits();
            words[b + 7] = merge_cones(words[l + 7], words[r + 7]);
            words[forward_off + node] = left as u32;
        }
        words[reverse_off + node] = if node == 0 {
            u32::MAX
        } else {
            ((node - 1) / 2) as u32
        };
    }
}

/// Builds the top-level Morton-ordered light tree words (excluding inline local subtrees),
/// returning `words`, `packed_src` (mapping packedSectionIdx -> input index), and `total_emitters`.
pub fn build_top_light_tree(
    sections: &[RtestTopSectionInput],
    gpu_build: bool,
    top_level_only: bool,
) -> TopLightTreeOutput {
    let section_count = sections.len();
    if section_count == 0 {
        let mut words = vec![0u32; HEADER_WORDS];
        words[5] = HEADER_WORDS as u32;
        words[7] = HEADER_WORDS as u32;
        return TopLightTreeOutput {
            words,
            packed_src: Vec::new(),
            total_emitters: 0,
        };
    }

    let mut min = [f32::INFINITY; 3];
    let mut max = [f32::NEG_INFINITY; 3];
    let mut total_emitters = 0u32;
    for sec in sections {
        let cx = sec.sx + 0.5 * (sec.min_x + sec.max_x);
        let cy = sec.sy + 0.5 * (sec.min_y + sec.max_y);
        let cz = sec.sz + 0.5 * (sec.min_z + sec.max_z);
        min[0] = min[0].min(cx);
        max[0] = max[0].max(cx);
        min[1] = min[1].min(cy);
        max[1] = max[1].max(cy);
        min[2] = min[2].min(cz);
        max[2] = max[2].max(cz);
        total_emitters = total_emitters.wrapping_add(sec.emitter_count);
    }

    let mut keys = vec![0u32; section_count];
    let mut order: Vec<usize> = (0..section_count).collect();
    for (i, sec) in sections.iter().enumerate() {
        let cx = sec.sx + 0.5 * (sec.min_x + sec.max_x);
        let cy = sec.sy + 0.5 * (sec.min_y + sec.max_y);
        let cz = sec.sz + 0.5 * (sec.min_z + sec.max_z);
        keys[i] = morton(cx, cy, cz, &min, &max);
    }
    if section_count > 1 {
        radix_sort_by_keys(&keys, &mut order);
    }

    let top_nodes = 2 * section_count - 1;
    let top_forward_off = HEADER_WORDS + top_nodes * NODE_WORDS;
    let top_reverse_off = top_forward_off + top_nodes;
    let section_meta_off = top_reverse_off + top_nodes;
    let section_lookup_off = section_meta_off + section_count * SECTION_META_WORDS;
    let top_leaf_off = section_lookup_off + section_count * 2;
    let section_cones_off = top_leaf_off + section_count;
    let section_bda_off = section_cones_off + section_count;
    let local_start = section_bda_off + section_count * 2;
    let mut words = vec![0u32; local_start];

    words[0] = top_nodes as u32;
    words[1] = section_count as u32;
    words[2] = top_forward_off as u32;
    words[3] = top_reverse_off as u32;
    words[4] = section_meta_off as u32;
    words[5] = section_lookup_off as u32;
    words[6] = total_emitters;
    words[7] = top_leaf_off as u32;

    let mut packed_by_source = vec![0u32; section_count];
    let mut packed_src = vec![0u32; section_count];
    let mut cumulative = 0u32;
    let mut local_cursor = local_start as u32;
    pack_top_sections(
        sections,
        &order,
        section_count,
        0,
        0,
        &mut words,
        section_meta_off,
        section_cones_off,
        &mut packed_by_source,
        &mut packed_src,
        &mut cumulative,
        &mut local_cursor,
        top_level_only,
    );

    // Sort sectionLookup pairs [materialBase, packedSectionIdx] by signed-i32 materialBase
    // matching Java `Arrays.sort(long[])` where high 32 bits are materialBase.
    let mut lookup_pairs: Vec<i64> = (0..section_count)
        .map(|i| {
            let mat_base = sections[i].material_base as i32 as i64;
            let packed = packed_by_source[i] as i64 & 0xffff_ffff;
            (mat_base << 32) | packed
        })
        .collect();
    lookup_pairs.sort_unstable();
    for (i, &pair) in lookup_pairs.iter().enumerate() {
        words[section_lookup_off + i * 2] = ((pair as u64) >> 32) as u32;
        words[section_lookup_off + i * 2 + 1] = pair as u32;
    }

    if !gpu_build {
        reduce_top_heap(
            &mut words,
            HEADER_WORDS,
            top_forward_off,
            top_reverse_off,
            section_meta_off,
            top_leaf_off,
            section_cones_off,
            section_count,
        );
    }

    TopLightTreeOutput {
        words,
        packed_src,
        total_emitters,
    }
}

fn build_local_subtree(k: usize, local_triangles: &[u32], floats: &[f32]) -> SectionEmittersOutput {
    let mut min = [f32::INFINITY; 3];
    let mut max = [f32::NEG_INFINITY; 3];
    for i in 0..k {
        let f = i * SECTION_EMITTER_STRIDE;
        let cx = floats[f] + 0.5 * (floats[f + 3] + floats[f + 6]);
        let cy = floats[f + 1] + 0.5 * (floats[f + 4] + floats[f + 7]);
        let cz = floats[f + 2] + 0.5 * (floats[f + 5] + floats[f + 8]);
        min[0] = min[0].min(cx);
        max[0] = max[0].max(cx);
        min[1] = min[1].min(cy);
        max[1] = max[1].max(cy);
        min[2] = min[2].min(cz);
        max[2] = max[2].max(cz);
    }

    let mut keys = vec![0u32; k];
    let mut order: Vec<usize> = (0..k).collect();
    for i in 0..k {
        let f = i * SECTION_EMITTER_STRIDE;
        let cx = floats[f] + 0.5 * (floats[f + 3] + floats[f + 6]);
        let cy = floats[f + 1] + 0.5 * (floats[f + 4] + floats[f + 7]);
        let cz = floats[f + 2] + 0.5 * (floats[f + 5] + floats[f + 8]);
        keys[i] = morton(cx, cy, cz, &min, &max);
    }
    if k > 1 {
        radix_sort_by_keys(&keys, &mut order);
    }

    let local_node_count = 2 * k - 1;
    let local_nodes_off = LOCAL_HEADER_WORDS;
    let local_forward_off = local_nodes_off + local_node_count * NODE_WORDS;
    let local_reverse_off = local_forward_off + local_node_count;
    let local_emitters_off = local_reverse_off + local_node_count;
    let local_leaf_off = local_emitters_off + k * EMITTER_WORDS;
    let sorted_tri_off = local_leaf_off + k;
    let sorted_packed_off = sorted_tri_off + k;
    let mut words = vec![0u32; sorted_packed_off + k];

    words[0] = local_node_count as u32;
    words[1] = k as u32;
    words[2] = local_forward_off as u32;
    words[3] = local_reverse_off as u32;

    let mut packed_by_source = vec![0u32; k];
    pack_local_leaves(
        floats,
        local_triangles,
        &order,
        k,
        0,
        0,
        &mut words,
        local_emitters_off,
        &mut packed_by_source,
    );
    reduce_local_heap(
        &mut words,
        local_nodes_off,
        local_forward_off,
        local_reverse_off,
        local_emitters_off,
        local_leaf_off,
        k,
    );

    for i in 0..k {
        words[sorted_tri_off + i] = local_triangles[i];
        words[sorted_packed_off + i] = packed_by_source[i];
    }

    let bounds = [
        f32::from_bits(words[local_nodes_off]),
        f32::from_bits(words[local_nodes_off + 1]),
        f32::from_bits(words[local_nodes_off + 2]),
        f32::from_bits(words[local_nodes_off + 4]),
        f32::from_bits(words[local_nodes_off + 5]),
        f32::from_bits(words[local_nodes_off + 6]),
        f32::from_bits(words[local_nodes_off + 3]),
    ];

    SectionEmittersOutput {
        count: k as u32,
        local_words: words,
        bounds,
    }
}

/// Extracts emitting triangles from a section and builds its Morton-ordered local light subtree.
/// Returns `Err(())` if any triangle index in `emissive_tris` is negative or out of bounds.
pub fn extract_section_emitters(
    vertices: &[f32],
    materials: &[f32],
    emissive_tris: &[i32],
) -> Result<SectionEmittersOutput, ()> {
    if emissive_tris.is_empty() {
        return Ok(SectionEmittersOutput::empty());
    }
    let max_count = emissive_tris.len().min(MAX_SECTION_EMITTERS);
    let mut local_triangles = Vec::with_capacity(max_count);
    let mut floats = Vec::with_capacity(max_count * SECTION_EMITTER_STRIDE);

    for &tri_i32 in emissive_tris {
        if local_triangles.len() >= max_count {
            break;
        }
        if tri_i32 < 0 {
            return Err(());
        }
        let triangle = tri_i32 as usize;
        let material_offset = triangle.checked_mul(MATERIAL_STRIDE).ok_or(())?;
        let vertex_offset = triangle.checked_mul(9).ok_or(())?;
        if material_offset + MATERIAL_STRIDE > materials.len() || vertex_offset + 9 > vertices.len()
        {
            return Err(());
        }

        let emission = materials[material_offset + MATERIAL_EMISSION_OFFSET];
        if !(emission > 0.0) || !emission.is_finite() {
            continue;
        }
        let ax = vertices[vertex_offset];
        let ay = vertices[vertex_offset + 1];
        let az = vertices[vertex_offset + 2];
        let bx = vertices[vertex_offset + 3];
        let by = vertices[vertex_offset + 4];
        let bz = vertices[vertex_offset + 5];
        let cx = vertices[vertex_offset + 6];
        let cy = vertices[vertex_offset + 7];
        let cz = vertices[vertex_offset + 8];
        let e1x = bx - ax;
        let e1y = by - ay;
        let e1z = bz - az;
        let e2x = cx - ax;
        let e2y = cy - ay;
        let e2z = cz - az;
        let nx = e1y * e2z - e1z * e2y;
        let ny = e1z * e2x - e1x * e2z;
        let nz = e1x * e2y - e1y * e2x;
        let twice_area = ((nx * nx + ny * ny + nz * nz) as f64).sqrt() as f32;
        if !(twice_area > 1.0e-8) || !twice_area.is_finite() {
            continue;
        }
        let area = twice_area * 0.5;
        let inverse = 1.0 / twice_area;
        let area_scale = (((REFERENCE_EMITTER_AREA / area) as f64).sqrt() as f32).clamp(1.0, 4.0);
        let emitter_emission = emission * area_scale;
        let power = area
            * (std::f64::consts::PI as f32)
            * emitter_emission
            * emitter_importance(materials, material_offset);
        if !(power > 0.0) || !power.is_finite() {
            continue;
        }
        let mut enx = materials[material_offset + MATERIAL_NORMAL_OFFSET];
        let mut eny = materials[material_offset + MATERIAL_NORMAL_OFFSET + 1];
        let mut enz = materials[material_offset + MATERIAL_NORMAL_OFFSET + 2];
        let normal_length = ((enx * enx + eny * eny + enz * enz) as f64).sqrt() as f32;
        if !(normal_length > 1.0e-8) || !normal_length.is_finite() {
            enx = nx * inverse;
            eny = ny * inverse;
            enz = nz * inverse;
        } else {
            let normal_inverse = 1.0 / normal_length;
            enx *= normal_inverse;
            eny *= normal_inverse;
            enz *= normal_inverse;
        }

        local_triangles.push(triangle as u32);
        floats.extend_from_slice(&[
            ax,
            ay,
            az,
            e1x,
            e1y,
            e1z,
            e2x,
            e2y,
            e2z,
            enx,
            eny,
            enz,
            area,
            emitter_emission,
            power,
        ]);
    }

    if local_triangles.is_empty() {
        return Ok(SectionEmittersOutput::empty());
    }
    Ok(build_local_subtree(
        local_triangles.len(),
        &local_triangles,
        &floats,
    ))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn single_and_multi_emitter_tree() {
        let vertices: Vec<f32> = vec![
            // Tri 0: unit right triangle in XY at z=0
            0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0, 0.0,
            // Tri 1: degenerate (zero area) -> skipped
            1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0,
            // Tri 2: shifted triangle at (4, 5, 6)
            4.0, 5.0, 6.0, 5.0, 5.0, 6.0, 4.0, 6.0, 6.0,
        ];
        let mut materials = vec![0.0f32; 3 * 28];
        // Tri 0: linear tint (1, 0.5, 0.25), normal (0, 0, 1), emission 2.0
        materials[0] = 1.0;
        materials[1] = 0.5;
        materials[2] = 0.25;
        materials[4] = 0.0;
        materials[5] = 0.0;
        materials[6] = 1.0;
        materials[15] = 0.0;
        materials[22] = 2.0;

        // Tri 1: emission 1.0 (degenerate geometry)
        materials[28 + 22] = 1.0;

        // Tri 2: sRGB tint (0.8, 0.4, 0.2), zero normal (fallback to geometric), emission 4.0
        materials[56] = 0.8;
        materials[57] = 0.4;
        materials[58] = 0.2;
        materials[56 + 15] = 1.0;
        materials[56 + 22] = 4.0;

        let out = extract_section_emitters(&vertices, &materials, &[0, 1, 2]).unwrap();
        assert_eq!(out.count, 2);
        assert_eq!(out.local_words[0], 3); // 2*2 - 1 nodes
        assert_eq!(out.local_words[1], 2);
        // Bounds should span [0,0,0]..[5,6,6]
        assert_eq!(out.bounds[0], 0.0);
        assert_eq!(out.bounds[1], 0.0);
        assert_eq!(out.bounds[2], 0.0);
        assert_eq!(out.bounds[3], 5.0);
        assert_eq!(out.bounds[4], 6.0);
        assert_eq!(out.bounds[5], 6.0);
        assert!(out.bounds[6] > 0.0);
    }

    #[test]
    fn empty_and_oob() {
        let empty = extract_section_emitters(&[], &[], &[]).unwrap();
        assert_eq!(empty.count, 0);
        assert!(empty.local_words.is_empty());
        assert!(extract_section_emitters(&[0.0; 9], &[0.0; 28], &[1]).is_err());
        assert!(extract_section_emitters(&[0.0; 9], &[0.0; 28], &[-1]).is_err());
    }

    #[test]
    fn cone_pack_unpack_and_union() {
        let c_up = pack_cone(0.0, 1.0, 0.0, 0.0);
        let (ax_up, th_up) = unpack_cone(c_up);
        assert!((ax_up[1] - 1.0).abs() < 1e-3);
        assert_eq!(th_up, 0.0);

        let c_right = pack_cone(1.0, 0.0, 0.0, 0.0);
        let merged = merge_cones(c_up, c_right);
        let (ax_m, th_m) = unpack_cone(merged);
        let inv_sqrt2 = std::f32::consts::FRAC_1_SQRT_2;
        assert!((ax_m[0] - inv_sqrt2).abs() < 2e-3);
        assert!((ax_m[1] - inv_sqrt2).abs() < 2e-3);
        assert!(th_m >= std::f32::consts::FRAC_PI_4 - 1e-4);
        assert!(th_m <= std::f32::consts::FRAC_PI_4 + 0.02);

        // Antipodal single-sided emitters -> half-angle ~ pi/2
        let c_down = pack_cone(0.0, -1.0, 0.0, 0.0);
        let antipodal = merge_cones(c_up, c_down);
        let (_, th_anti) = unpack_cone(antipodal);
        assert!(th_anti >= std::f32::consts::FRAC_PI_2 - 1e-4);
        assert!(th_anti <= std::f32::consts::FRAC_PI_2 + 0.02);

        // Full sphere absorbs anything
        assert_eq!(merge_cones(FULL_SPHERE_CONE, c_up), FULL_SPHERE_CONE);
        assert_eq!(merge_cones(c_up, FULL_SPHERE_CONE), FULL_SPHERE_CONE);
    }

    #[test]
    fn top_light_tree_builder_basic() {
        let c_up = pack_cone(0.0, 1.0, 0.0, 0.0);
        let c_right = pack_cone(1.0, 0.0, 0.0, 0.0);
        let inputs = [
            RtestTopSectionInput {
                min_x: 0.0, min_y: 0.0, min_z: 0.0,
                max_x: 1.0, max_y: 1.0, max_z: 1.0,
                total_power: 2.0, packed_cone: c_up,
                sx: 0.0, sy: 0.0, sz: 0.0,
                emitter_count: 1, material_base: 10, triangle_count: 4,
                section_index: 1, local_word_len: 32,
            },
            RtestTopSectionInput {
                min_x: 0.0, min_y: 0.0, min_z: 0.0,
                max_x: 2.0, max_y: 2.0, max_z: 2.0,
                total_power: 3.0, packed_cone: c_right,
                sx: 16.0, sy: 0.0, sz: 0.0,
                emitter_count: 2, material_base: 2, triangle_count: 8,
                section_index: 0, local_word_len: 48,
            },
        ];
        let out = build_top_light_tree(&inputs, false, false);
        assert_eq!(out.total_emitters, 3);
        assert_eq!(out.words[0], 3); // 2*2 - 1
        assert_eq!(out.words[1], 2);
        assert_eq!(f32::from_bits(out.words[8 + 3]), 5.0);
        assert_eq!(out.words[8 + 7], merge_cones(c_up, c_right));
        // Lookup sorted by material_base: 2 comes before 10
        let lookup_off = out.words[5] as usize;
        assert_eq!(out.words[lookup_off], 2);
        assert_eq!(out.words[lookup_off + 2], 10);
    }
}
