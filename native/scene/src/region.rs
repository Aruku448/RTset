//! 4x4x4 section (64x64x64m) Region cache & incremental dirty-section merger.

use std::collections::HashMap;

pub const REGION_SECTIONS_PER_AXIS: i32 = 4;
pub const SECTIONS_PER_REGION: usize = 64;

#[derive(Clone, Copy, Debug, Hash, PartialEq, Eq)]
pub struct RegionKey {
    pub rx: i32,
    pub ry: i32,
    pub rz: i32,
}

impl RegionKey {
    pub fn from_section(sx: i32, sy: i32, sz: i32) -> (Self, usize) {
        let rx = sx.div_euclid(REGION_SECTIONS_PER_AXIS);
        let ry = sy.div_euclid(REGION_SECTIONS_PER_AXIS);
        let rz = sz.div_euclid(REGION_SECTIONS_PER_AXIS);
        let lx = sx.rem_euclid(REGION_SECTIONS_PER_AXIS) as usize;
        let ly = sy.rem_euclid(REGION_SECTIONS_PER_AXIS) as usize;
        let lz = sz.rem_euclid(REGION_SECTIONS_PER_AXIS) as usize;
        let slot = (ly * 4 + lz) * 4 + lx;
        (Self { rx, ry, rz }, slot)
    }
}

#[derive(Clone, Debug, Default)]
pub struct SectionFragment {
    pub vertices: Vec<f32>,
    pub materials: Vec<f32>,
}

#[derive(Default)]
pub struct RegionBucket {
    pub slots: Vec<Option<SectionFragment>>,
    pub revision: u64,
}

impl RegionBucket {
    pub fn new() -> Self {
        Self {
            slots: vec![None; SECTIONS_PER_REGION],
            revision: 0,
        }
    }

    pub fn set_slot(&mut self, slot: usize, fragment: Option<SectionFragment>) {
        if slot < SECTIONS_PER_REGION {
            self.slots[slot] = fragment;
            self.revision = self.revision.wrapping_add(1);
        }
    }

    pub fn merge_packed(&self) -> (Vec<f32>, Vec<f32>) {
        let mut total_verts = 0usize;
        let mut total_mats = 0usize;
        for frag in self.slots.iter().flatten() {
            total_verts += frag.vertices.len();
            total_mats += frag.materials.len();
        }
        let mut vertices = Vec::with_capacity(total_verts);
        let mut materials = Vec::with_capacity(total_mats);
        for frag in self.slots.iter().flatten() {
            vertices.extend_from_slice(&frag.vertices);
            materials.extend_from_slice(&frag.materials);
        }
        (vertices, materials)
    }
}

#[derive(Default)]
pub struct RegionStore {
    regions: HashMap<RegionKey, RegionBucket>,
}

impl RegionStore {
    pub fn upsert_section(
        &mut self,
        sx: i32,
        sy: i32,
        sz: i32,
        fragment: Option<SectionFragment>,
    ) -> RegionKey {
        let (key, slot) = RegionKey::from_section(sx, sy, sz);
        if fragment.is_none() {
            self.remove_section(sx, sy, sz);
            return key;
        }
        let bucket = self.regions.entry(key).or_insert_with(RegionBucket::new);
        bucket.set_slot(slot, fragment);
        key
    }

    pub fn remove_section(&mut self, sx: i32, sy: i32, sz: i32) -> bool {
        let (key, slot) = RegionKey::from_section(sx, sy, sz);
        let Some(bucket) = self.regions.get_mut(&key) else {
            return false;
        };
        if slot >= SECTIONS_PER_REGION || bucket.slots[slot].is_none() {
            return false;
        }
        bucket.set_slot(slot, None);
        if bucket.slots.iter().all(Option::is_none) {
            self.regions.remove(&key);
        }
        true
    }

    pub fn get(&self, key: &RegionKey) -> Option<&RegionBucket> {
        self.regions.get(key)
    }

    pub fn clear(&mut self) {
        self.regions.clear();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn region_key_maps_negative_sections_and_merges_fragments() {
        let mut store = RegionStore::default();
        let k1 = store.upsert_section(
            -1,
            0,
            -1,
            Some(SectionFragment {
                vertices: vec![0.0; 9],
                materials: vec![1.0; 28],
            }),
        );
        let k2 = store.upsert_section(
            -4,
            3,
            -4,
            Some(SectionFragment {
                vertices: vec![2.0; 9],
                materials: vec![3.0; 28],
            }),
        );
        assert_eq!(k1, k2);
        let (verts, mats) = store.get(&k1).unwrap().merge_packed();
        assert_eq!(verts.len(), 18);
        assert_eq!(mats.len(), 56);
    }

    #[test]
    fn remove_section_updates_and_prunes_empty_region() {
        let mut store = RegionStore::default();
        let key = store.upsert_section(
            1,
            2,
            3,
            Some(SectionFragment {
                vertices: vec![1.0; 9],
                materials: vec![2.0; 28],
            }),
        );
        store.upsert_section(
            2,
            2,
            3,
            Some(SectionFragment {
                vertices: vec![3.0; 9],
                materials: vec![4.0; 28],
            }),
        );
        assert!(store.remove_section(1, 2, 3));
        assert!(!store.remove_section(1, 2, 3));
        let (verts, mats) = store.get(&key).unwrap().merge_packed();
        assert_eq!(verts.len(), 9);
        assert_eq!(mats.len(), 28);
        assert_eq!(verts[0], 3.0);

        assert!(store.remove_section(2, 2, 3));
        assert!(store.get(&key).is_none());
    }
}
