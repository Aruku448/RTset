//! Deduplicated static-terrain GPU material palette and compact 32B/16B packer.
//!
//! Matches Java `MaterialPalette.java` bit-for-bit:
//! - `MATERIAL_FLOATS_PER_TRIANGLE = 28`
//! - `GPU_INTS_PER_TRIANGLE = 8` (fine, 32 B/tri)
//! - `COARSE_GPU_INTS_PER_TRIANGLE = 4` (coarse, 16 B/tri)
//! - `PALETTE_WORDS_PER_ENTRY = 20` (80 B/entry, 5 `uvec4`s on GPU)

use std::collections::HashMap;

pub const MATERIAL_FLOATS_PER_TRIANGLE: usize = 28;
pub const GPU_INTS_PER_TRIANGLE: usize = 8;
pub const COARSE_GPU_INTS_PER_TRIANGLE: usize = 4;
pub const PALETTE_WORDS_PER_ENTRY: usize = 20;

#[inline]
fn quantize8(v: f32) -> u32 {
    if !(v > 0.0) {
        return 0;
    }
    if v >= 1.0 {
        return 255;
    }
    ((v * 255.0f32).round() as u32) & 0xFF
}

#[inline]
fn quantize16(v: f32) -> u32 {
    if !(v > 0.0) {
        return 0;
    }
    if v >= 1.0 {
        return 65535;
    }
    ((v * 65535.0f32).round() as u32) & 0xFFFF
}

#[inline]
pub fn pack_unorm4x8(r: f32, g: f32, b: f32, a: f32) -> u32 {
    quantize8(r) | (quantize8(g) << 8) | (quantize8(b) << 16) | (quantize8(a) << 24)
}

#[inline]
pub fn pack_unorm2x16(u: f32, v: f32) -> u32 {
    quantize16(u) | (quantize16(v) << 16)
}

#[inline]
fn fill_key18(tri: &[f32]) -> [u32; 18] {
    let mut k = [0u32; 18];
    k[0] = tri[4].to_bits();
    k[1] = tri[5].to_bits();
    k[2] = tri[6].to_bits();
    k[3] = tri[7].to_bits();
    for i in 0..14 {
        k[4 + i] = tri[14 + i].to_bits();
    }
    k
}

#[inline]
fn fill_key19(tri: &[f32], tint_rgba: u32) -> [u32; 19] {
    let mut k = [0u32; 19];
    k[0] = tri[4].to_bits();
    k[1] = tri[5].to_bits();
    k[2] = tri[6].to_bits();
    k[3] = tri[7].to_bits();
    for i in 0..14 {
        k[4 + i] = tri[14 + i].to_bits();
    }
    k[18] = tint_rgba;
    k
}

/// Thread-safe (under external Mutex) deduplicating GPU material palette store.
///
/// Fine (18-word) and coarse (19-word) keys live in separate maps so they never
/// collide, matching Java `MaterialPalette` where `int[18]` and `int[19]` keys
/// are distinct even when `tintRgba == 0`.
pub struct MaterialPaletteStore {
    fine_index: HashMap<[u32; 18], u32>,
    coarse_index: HashMap<[u32; 19], u32>,
    entries: Vec<u32>,
    count: usize,
}

impl Default for MaterialPaletteStore {
    fn default() -> Self {
        Self::new()
    }
}

impl MaterialPaletteStore {
    pub fn new() -> Self {
        Self {
            fine_index: HashMap::with_capacity(1024),
            coarse_index: HashMap::with_capacity(256),
            entries: Vec::with_capacity(1024 * PALETTE_WORDS_PER_ENTRY),
            count: 0,
        }
    }

    pub fn entry_count(&self) -> usize {
        self.count
    }

    pub fn copy_range(&self, start_entry: usize, end_entry: usize, dst: &mut [u32]) -> Result<(), ()> {
        if start_entry > end_entry || end_entry > self.count {
            return Err(());
        }
        let start_word = start_entry.checked_mul(PALETTE_WORDS_PER_ENTRY).ok_or(())?;
        let end_word = end_entry.checked_mul(PALETTE_WORDS_PER_ENTRY).ok_or(())?;
        let word_count = end_word - start_word;
        if dst.len() < word_count {
            return Err(());
        }
        dst[..word_count].copy_from_slice(&self.entries[start_word..end_word]);
        Ok(())
    }

    fn intern_fine(&mut self, key: [u32; 18]) -> u32 {
        if let Some(&idx) = self.fine_index.get(&key) {
            return idx;
        }
        let idx = self.count as u32;
        self.count += 1;
        self.entries.extend_from_slice(&key);
        self.entries.push(0);
        self.entries.push(0);
        self.fine_index.insert(key, idx);
        idx
    }

    fn intern_coarse(&mut self, key: [u32; 19]) -> u32 {
        if let Some(&idx) = self.coarse_index.get(&key) {
            return idx;
        }
        let idx = self.count as u32;
        self.count += 1;
        self.entries.extend_from_slice(&key[..18]);
        self.entries.push(key[18]);
        self.entries.push(0);
        self.coarse_index.insert(key, idx);
        idx
    }

    /// Packs fine section materials into 8 `u32` words (32 B) per triangle.
    pub fn pack_section_fine(&mut self, material_floats: &[f32]) -> Result<Vec<u32>, ()> {
        if material_floats.is_empty() {
            return Ok(Vec::new());
        }
        if material_floats.len() % MATERIAL_FLOATS_PER_TRIANGLE != 0 {
            return Err(());
        }
        let triangles = material_floats.len() / MATERIAL_FLOATS_PER_TRIANGLE;
        let mut packed = vec![0u32; triangles * GPU_INTS_PER_TRIANGLE];
        let mut last_key = [0u32; 18];
        let mut last_idx = 0u32;
        let mut has_last = false;

        for t in 0..triangles {
            let s = t * MATERIAL_FLOATS_PER_TRIANGLE;
            let tri = &material_floats[s..s + MATERIAL_FLOATS_PER_TRIANGLE];
            let d = t * GPU_INTS_PER_TRIANGLE;
            packed[d] = tri[8].to_bits();
            packed[d + 1] = tri[9].to_bits();
            packed[d + 2] = tri[10].to_bits();
            packed[d + 3] = tri[11].to_bits();
            packed[d + 4] = tri[12].to_bits();
            packed[d + 5] = tri[13].to_bits();
            packed[d + 6] = pack_unorm4x8(tri[0], tri[1], tri[2], tri[3]);

            let key = fill_key18(tri);
            if has_last && key == last_key {
                packed[d + 7] = last_idx;
                continue;
            }
            let idx = self.intern_fine(key);
            packed[d + 7] = idx;
            last_key = key;
            last_idx = idx;
            has_last = true;
        }
        Ok(packed)
    }

    /// Packs coarse LOD section materials into 4 `u32` words (16 B) per triangle.
    /// Returns `Ok(None)` if any UV is out of `[0, 1]` or non-finite, or flag `s[14] > 1.5` or non-finite.
    pub fn pack_section_coarse(&mut self, material_floats: &[f32]) -> Result<Option<Vec<u32>>, ()> {
        if material_floats.is_empty() {
            return Ok(Some(Vec::new()));
        }
        if material_floats.len() % MATERIAL_FLOATS_PER_TRIANGLE != 0 {
            return Err(());
        }
        let triangles = material_floats.len() / MATERIAL_FLOATS_PER_TRIANGLE;
        for t in 0..triangles {
            let s = t * MATERIAL_FLOATS_PER_TRIANGLE;
            let tri = &material_floats[s..s + MATERIAL_FLOATS_PER_TRIANGLE];
            for &uv in &tri[8..14] {
                if !uv.is_finite() || !(0.0..=1.0).contains(&uv) {
                    return Ok(None);
                }
            }
            if !tri[14].is_finite() || tri[14] > 1.5 {
                return Ok(None);
            }
        }

        let mut packed = vec![0u32; triangles * COARSE_GPU_INTS_PER_TRIANGLE];
        let mut last_key = [0u32; 19];
        let mut last_idx = 0u32;
        let mut has_last = false;

        for t in 0..triangles {
            let s = t * MATERIAL_FLOATS_PER_TRIANGLE;
            let tri = &material_floats[s..s + MATERIAL_FLOATS_PER_TRIANGLE];
            let d = t * COARSE_GPU_INTS_PER_TRIANGLE;
            packed[d] = pack_unorm2x16(tri[8], tri[9]);
            packed[d + 1] = pack_unorm2x16(tri[10], tri[11]);
            packed[d + 2] = pack_unorm2x16(tri[12], tri[13]);

            let tint_rgba = pack_unorm4x8(tri[0], tri[1], tri[2], tri[3]);
            let key = fill_key19(tri, tint_rgba);
            if has_last && key == last_key {
                packed[d + 3] = last_idx;
                continue;
            }
            let idx = self.intern_coarse(key);
            packed[d + 3] = idx;
            last_key = key;
            last_idx = idx;
            has_last = true;
        }
        Ok(Some(packed))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sample_tri(tint: [f32; 4], uv: [f32; 6], flag14: f32, emission: f32) -> [f32; 28] {
        let mut m = [0.0f32; 28];
        m[0..4].copy_from_slice(&tint);
        m[4] = 0.0;
        m[5] = 1.0;
        m[6] = 0.0;
        m[7] = 0.0;
        m[8..14].copy_from_slice(&uv);
        m[14] = flag14;
        m[15] = 1.0;
        m[22] = emission;
        m
    }

    #[test]
    fn pack_unorm_edge_cases() {
        assert_eq!(pack_unorm4x8(0.0, 1.0, 0.5, -1.0), 0x0080_FF00);
        assert_eq!(pack_unorm4x8(f32::NAN, f32::INFINITY, f32::NEG_INFINITY, 1.5), 0xFF00_FF00);
        assert_eq!(pack_unorm2x16(0.0, 1.0), 0xFFFF_0000);
        assert_eq!(pack_unorm2x16(0.5, 0.25), (32768u32) | (16384u32 << 16));
    }

    #[test]
    fn fine_pack_and_dedup() {
        let mut store = MaterialPaletteStore::new();
        let t0 = sample_tri([1.0, 0.5, 0.0, 1.0], [0.1, 0.2, 0.3, 0.4, 0.5, 0.6], 0.0, 0.0);
        let t1 = sample_tri([0.25, 0.75, 1.0, 1.0], [0.9, 0.8, 0.7, 0.6, 0.5, 0.4], 0.0, 0.0);
        let t2 = sample_tri([1.0, 0.5, 0.0, 1.0], [0.0, 0.0, 1.0, 0.0, 0.0, 1.0], 0.0, 2.0);
        let mut floats = Vec::with_capacity(28 * 3);
        floats.extend_from_slice(&t0);
        floats.extend_from_slice(&t1);
        floats.extend_from_slice(&t2);

        let packed = store.pack_section_fine(&floats).unwrap();
        assert_eq!(packed.len(), 24);
        // t0 and t1 share the same 18-word palette key (tint differs, but fine stores tint per-triangle)
        assert_eq!(packed[7], 0);
        assert_eq!(packed[15], 0);
        // t2 has different emission -> new palette entry 1
        assert_eq!(packed[23], 1);
        assert_eq!(store.entry_count(), 2);

        // Verify raw UV bits and tint
        assert_eq!(packed[0], 0.1f32.to_bits());
        assert_eq!(packed[6], pack_unorm4x8(1.0, 0.5, 0.0, 1.0));

        // Verify copy_range
        let mut buf = vec![0u32; 40];
        store.copy_range(0, 2, &mut buf).unwrap();
        assert_eq!(buf[1], 1.0f32.to_bits()); // normal.y
        assert_eq!(buf[18], 0);
        assert_eq!(buf[19], 0);
        assert_eq!(buf[20 + 4 + 8], 2.0f32.to_bits()); // entry 1, emission at scratch[12] (s+22 -> 4+(22-14)=12)
    }

    #[test]
    fn coarse_pack_and_fallback() {
        let mut store = MaterialPaletteStore::new();
        let t0 = sample_tri([1.0, 1.0, 1.0, 1.0], [0.0, 0.0, 1.0, 0.0, 0.0, 1.0], 1.0, 0.0);
        let t1 = sample_tri([1.0, 1.0, 1.0, 1.0], [0.5, 0.5, 0.5, 0.5, 0.5, 0.5], 1.0, 0.0);
        let mut floats = Vec::with_capacity(56);
        floats.extend_from_slice(&t0);
        floats.extend_from_slice(&t1);

        let packed = store.pack_section_coarse(&floats).unwrap().unwrap();
        assert_eq!(packed.len(), 8);
        assert_eq!(packed[0], pack_unorm2x16(0.0, 0.0));
        assert_eq!(packed[1], pack_unorm2x16(1.0, 0.0));
        assert_eq!(packed[2], pack_unorm2x16(0.0, 1.0));
        assert_eq!(packed[3], 0);
        assert_eq!(packed[7], 0);
        assert_eq!(store.entry_count(), 1);

        // Verify tint word stored at word 18 of palette entry
        let mut buf = vec![0u32; 20];
        store.copy_range(0, 1, &mut buf).unwrap();
        assert_eq!(buf[18], 0xFFFF_FFFF);

        // Fine key with same 18 words must NOT collide with coarse key
        let fine_packed = store.pack_section_fine(&t0).unwrap();
        assert_eq!(fine_packed[7], 1);
        assert_eq!(store.entry_count(), 2);

        // Out-of-range UV -> fallback None
        let bad_uv = sample_tri([1.0; 4], [0.0, 0.0, 1.1, 0.0, 0.0, 1.0], 1.0, 0.0);
        assert!(store.pack_section_coarse(&bad_uv).unwrap().is_none());

        // Flag > 1.5 -> fallback None
        let bad_flag = sample_tri([1.0; 4], [0.0, 0.0, 1.0, 0.0, 0.0, 1.0], 2.0, 0.0);
        assert!(store.pack_section_coarse(&bad_flag).unwrap().is_none());
    }
}
