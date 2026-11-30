//! RTest native Rust scene engine: parallel voxel LOD meshing and 4x4x4 Region management.

pub mod delta;
pub mod light_tree;
pub mod lod;
pub mod lod_cache;
pub mod material;
pub mod mca;
pub mod region;
pub mod weather;

use lod::{build_section_voxel_lod, LodMesh, VoxelPaletteEntry};
use lod_cache::{CachedLodNodeRef, MAX_CACHE_NODES, MAX_MATERIAL_FLOATS, MAX_VERTEX_FLOATS};
use rayon::prelude::*;
use region::{RegionKey, RegionStore, SectionFragment};
use std::collections::HashMap;
use std::path::Path;
use std::sync::{Mutex, RwLock};

#[repr(C)]
pub struct RtestMeshOutput {
    pub vertices_ptr: *mut f32,
    pub vertices_len: usize,
    pub materials_ptr: *mut f32,
    pub materials_len: usize,
    pub _vertices_cap: usize,
    pub _materials_cap: usize,
}

#[repr(C)]
pub struct RtestMcaNodeOutput {
    pub level: i32,
    pub nx: i32,
    pub ny: i32,
    pub nz: i32,
    pub mesh: RtestMeshOutput,
}

fn empty_mesh_output() -> RtestMeshOutput {
    RtestMeshOutput {
        vertices_ptr: std::ptr::null_mut(),
        vertices_len: 0,
        materials_ptr: std::ptr::null_mut(),
        materials_len: 0,
        _vertices_cap: 0,
        _materials_cap: 0,
    }
}

fn pack_mesh_output(mut vertices: Vec<f32>, mut materials: Vec<f32>) -> RtestMeshOutput {
    let v_ptr = vertices.as_mut_ptr();
    let v_len = vertices.len();
    let v_cap = vertices.capacity();
    let m_ptr = materials.as_mut_ptr();
    let m_len = materials.len();
    let m_cap = materials.capacity();
    std::mem::forget(vertices);
    std::mem::forget(materials);
    RtestMeshOutput {
        vertices_ptr: v_ptr,
        vertices_len: v_len,
        materials_ptr: m_ptr,
        materials_len: m_len,
        _vertices_cap: v_cap,
        _materials_cap: m_cap,
    }
}

pub struct SceneEngine {
    pool: rayon::ThreadPool,
    regions: Mutex<RegionStore>,
    block_table: RwLock<HashMap<String, VoxelPaletteEntry>>,
    material_palette: Mutex<material::MaterialPaletteStore>,
}

#[no_mangle]
pub extern "C" fn rtest_scene_create(threads: u32) -> *mut SceneEngine {
    let count = if threads == 0 {
        std::thread::available_parallelism()
            .map(|n| n.get().clamp(2, 16))
            .unwrap_or(4)
    } else {
        (threads as usize).clamp(1, 32)
    };
    let pool = match rayon::ThreadPoolBuilder::new()
        .num_threads(count)
        .thread_name(|i| format!("rtest-rust-scene-{i}"))
        .build()
    {
        Ok(pool) => pool,
        Err(_) => return std::ptr::null_mut(),
    };
    Box::into_raw(Box::new(SceneEngine {
        pool,
        regions: Mutex::new(RegionStore::default()),
        block_table: RwLock::new(HashMap::new()),
        material_palette: Mutex::new(material::MaterialPaletteStore::new()),
    }))
}

/// # Safety
/// `engine` must be a valid pointer returned by `rtest_scene_create` or null.
#[no_mangle]
pub unsafe extern "C" fn rtest_scene_destroy(engine: *mut SceneEngine) {
    if !engine.is_null() {
        drop(Box::from_raw(engine));
    }
}

/// Builds a Binary Greedy Meshing voxel LOD mesh for one 16^3 section.
///
/// # Safety
/// `engine`, `voxels_ptr`, `palette_ptr`, and `out_mesh` must be valid non-null pointers.
#[no_mangle]
pub unsafe extern "C" fn rtest_scene_build_voxel_lod(
    engine: *mut SceneEngine,
    voxels_ptr: *const u16,
    voxels_len: usize,
    palette_ptr: *const VoxelPaletteEntry,
    palette_len: usize,
    lod_level: u32,
    out_mesh: *mut RtestMeshOutput,
) -> i32 {
    if engine.is_null()
        || voxels_ptr.is_null()
        || palette_ptr.is_null()
        || out_mesh.is_null()
        || voxels_len != lod::SECTION_SIZE * lod::SECTION_SIZE * lod::SECTION_SIZE
    {
        return -1;
    }
    let voxels = std::slice::from_raw_parts(voxels_ptr, voxels_len);
    let palette = std::slice::from_raw_parts(palette_ptr, palette_len);
    let mut mesh: LodMesh = (*engine)
        .pool
        .install(|| build_section_voxel_lod(voxels, palette, lod_level));

    let v_ptr = mesh.vertices.as_mut_ptr();
    let v_len = mesh.vertices.len();
    let v_cap = mesh.vertices.capacity();
    let m_ptr = mesh.materials.as_mut_ptr();
    let m_len = mesh.materials.len();
    let m_cap = mesh.materials.capacity();
    std::mem::forget(mesh);

    *out_mesh = RtestMeshOutput {
        vertices_ptr: v_ptr,
        vertices_len: v_len,
        materials_ptr: m_ptr,
        materials_len: m_len,
        _vertices_cap: v_cap,
        _materials_cap: m_cap,
    };
    0
}

/// Frees buffers returned by `rtest_scene_build_voxel_lod`.
///
/// # Safety
/// `out_mesh` must have been populated by `rtest_scene_build_voxel_lod` and not yet freed.
#[no_mangle]
pub unsafe extern "C" fn rtest_scene_free_mesh(out_mesh: *mut RtestMeshOutput) {
    if out_mesh.is_null() {
        return;
    }
    let mesh = &mut *out_mesh;
    if !mesh.vertices_ptr.is_null() && mesh._vertices_cap > 0 {
        drop(Vec::from_raw_parts(
            mesh.vertices_ptr,
            mesh.vertices_len,
            mesh._vertices_cap,
        ));
    }
    if !mesh.materials_ptr.is_null() && mesh._materials_cap > 0 {
        drop(Vec::from_raw_parts(
            mesh.materials_ptr,
            mesh.materials_len,
            mesh._materials_cap,
        ));
    }
    mesh.vertices_ptr = std::ptr::null_mut();
    mesh.materials_ptr = std::ptr::null_mut();
    mesh.vertices_len = 0;
    mesh.materials_len = 0;
}

/// Parallel batch helper for `count` sections sharing a voxel palette.
pub fn build_voxel_lod_batch(
    engine: &SceneEngine,
    sections: &[&[u16]],
    palette: &[VoxelPaletteEntry],
    lod_level: u32,
) -> Vec<LodMesh> {
    engine.pool.install(|| {
        sections
            .par_iter()
            .map(|voxels| build_section_voxel_lod(voxels, palette, lod_level))
            .collect()
    })
}

#[repr(C)]
pub struct RtestBatchSectionInput {
    pub voxels_ptr: *const u16,
    pub palette_ptr: *const VoxelPaletteEntry,
    pub palette_len: usize,
    pub lod_level: u32,
}

/// Compiles `count` sections in parallel across the Rayon pool in a single FFI call.
///
/// # Safety
/// `engine`, `inputs_ptr` (`count` elements), and `outputs_ptr` (`count` elements) must be valid.
#[no_mangle]
pub unsafe extern "C" fn rtest_scene_build_voxel_batch(
    engine: *mut SceneEngine,
    inputs_ptr: *const RtestBatchSectionInput,
    count: usize,
    outputs_ptr: *mut RtestMeshOutput,
) -> i32 {
    if engine.is_null() || (count > 0 && (inputs_ptr.is_null() || outputs_ptr.is_null())) {
        return -1;
    }
    if count == 0 {
        return 0;
    }
    let inputs = std::slice::from_raw_parts(inputs_ptr, count);
    let outputs = std::slice::from_raw_parts_mut(outputs_ptr, count);
    let section_len = lod::SECTION_SIZE * lod::SECTION_SIZE * lod::SECTION_SIZE;

    // Validate pointers before entering parallel region.
    let mut slices: Vec<(&[u16], &[VoxelPaletteEntry], u32)> = Vec::with_capacity(count);
    for item in inputs {
        if item.voxels_ptr.is_null() || item.palette_ptr.is_null() {
            return -1;
        }
        slices.push((
            std::slice::from_raw_parts(item.voxels_ptr, section_len),
            std::slice::from_raw_parts(item.palette_ptr, item.palette_len),
            item.lod_level,
        ));
    }

    let meshes: Vec<LodMesh> = (*engine).pool.install(|| {
        slices
            .par_iter()
            .map(|(voxels, palette, lod_level)| build_section_voxel_lod(voxels, palette, *lod_level))
            .collect()
    });

    for (dst, mut mesh) in outputs.iter_mut().zip(meshes) {
        let v_ptr = mesh.vertices.as_mut_ptr();
        let v_len = mesh.vertices.len();
        let v_cap = mesh.vertices.capacity();
        let m_ptr = mesh.materials.as_mut_ptr();
        let m_len = mesh.materials.len();
        let m_cap = mesh.materials.capacity();
        std::mem::forget(mesh);
        *dst = RtestMeshOutput {
            vertices_ptr: v_ptr,
            vertices_len: v_len,
            materials_ptr: m_ptr,
            materials_len: m_len,
            _vertices_cap: v_cap,
            _materials_cap: m_cap,
        };
    }
    0
}

/// Frees `count` mesh outputs produced by `rtest_scene_build_voxel_batch`.
///
/// # Safety
/// `outputs_ptr` must point to `count` valid `RtestMeshOutput` items.
#[no_mangle]
pub unsafe extern "C" fn rtest_scene_free_batch(outputs_ptr: *mut RtestMeshOutput, count: usize) {
    if outputs_ptr.is_null() {
        return;
    }
    let outputs = std::slice::from_raw_parts_mut(outputs_ptr, count);
    for out in outputs {
        rtest_scene_free_mesh(out);
    }
}

/// Clears all cached 4x4x4 Region fragments in `engine`.
///
/// # Safety
/// `engine` must be a valid pointer returned by `rtest_scene_create` or null.
#[no_mangle]
pub unsafe extern "C" fn rtest_scene_clear_regions(engine: *mut SceneEngine) {
    if let Some(engine) = engine.as_ref() {
        if let Ok(mut regions) = engine.regions.lock() {
            regions.clear();
        }
    }
}

/// Upserts one 16^3 section's packed geometry fragment into the 4x4x4 Region store.
///
/// # Safety
/// `engine` must be valid. If `vertices_len > 0`, `vertices_ptr` must be valid for `vertices_len`
/// floats; if `materials_len > 0`, `materials_ptr` must be valid for `materials_len` floats.
/// `out_rx`, `out_ry`, `out_rz` may be null or valid writable pointers.
#[no_mangle]
pub unsafe extern "C" fn rtest_scene_upsert_region_section(
    engine: *mut SceneEngine,
    sx: i32,
    sy: i32,
    sz: i32,
    vertices_ptr: *const f32,
    vertices_len: usize,
    materials_ptr: *const f32,
    materials_len: usize,
    out_rx: *mut i32,
    out_ry: *mut i32,
    out_rz: *mut i32,
) -> i32 {
    if engine.is_null()
        || (vertices_len > 0 && vertices_ptr.is_null())
        || (materials_len > 0 && materials_ptr.is_null())
    {
        return -1;
    }
    let fragment = if vertices_len == 0 && materials_len == 0 {
        None
    } else {
        let vertices = if vertices_len == 0 {
            Vec::new()
        } else {
            std::slice::from_raw_parts(vertices_ptr, vertices_len).to_vec()
        };
        let materials = if materials_len == 0 {
            Vec::new()
        } else {
            std::slice::from_raw_parts(materials_ptr, materials_len).to_vec()
        };
        Some(SectionFragment {
            vertices,
            materials,
        })
    };
    let Ok(mut regions) = (*engine).regions.lock() else {
        return -1;
    };
    let key = regions.upsert_section(sx, sy, sz, fragment);
    if !out_rx.is_null() {
        *out_rx = key.rx;
    }
    if !out_ry.is_null() {
        *out_ry = key.ry;
    }
    if !out_rz.is_null() {
        *out_rz = key.rz;
    }
    0
}

/// Removes one 16^3 section's fragment from the 4x4x4 Region store.
///
/// # Safety
/// `engine` must be a valid pointer returned by `rtest_scene_create`.
#[no_mangle]
pub unsafe extern "C" fn rtest_scene_remove_region_section(
    engine: *mut SceneEngine,
    sx: i32,
    sy: i32,
    sz: i32,
) -> i32 {
    if engine.is_null() {
        return -1;
    }
    let Ok(mut regions) = (*engine).regions.lock() else {
        return -1;
    };
    regions.remove_section(sx, sy, sz);
    0
}

/// Merges all non-empty sections in the 4x4x4 Region `(rx, ry, rz)` into a single packed mesh.
/// Returns 0 on success (caller must free `out_mesh` via `rtest_scene_free_mesh`),
/// 1 if the region is missing or empty, or -1 on error.
///
/// # Safety
/// `engine` and `out_mesh` must be valid non-null pointers.
#[no_mangle]
pub unsafe extern "C" fn rtest_scene_merge_region(
    engine: *mut SceneEngine,
    rx: i32,
    ry: i32,
    rz: i32,
    out_mesh: *mut RtestMeshOutput,
) -> i32 {
    if engine.is_null() || out_mesh.is_null() {
        return -1;
    }
    *out_mesh = empty_mesh_output();
    let Ok(regions) = (*engine).regions.lock() else {
        return -1;
    };
    let Some(bucket) = regions.get(&RegionKey { rx, ry, rz }) else {
        return 1;
    };
    let (vertices, materials) = bucket.merge_packed();
    if vertices.is_empty() && materials.is_empty() {
        return 1;
    }
    *out_mesh = pack_mesh_output(vertices, materials);
    0
}

/// Reads a zlib-compressed `.lod` region cache file if it exists and matches `expected_mtime`.
/// Returns 0 on cache hit (caller must free non-null `*out_nodes_ptr` via `rtest_scene_free_mca_nodes`),
/// 1 on miss / mtime mismatch / corrupt data, or -1 on invalid arguments.
///
/// # Safety
/// `path_ptr`, `out_nodes_ptr`, and `out_nodes_len` must be valid non-null pointers.
#[no_mangle]
pub unsafe extern "C" fn rtest_scene_read_lod_cache(
    path_ptr: *const u8,
    path_len: usize,
    expected_mtime: i64,
    out_nodes_ptr: *mut *mut RtestMcaNodeOutput,
    out_nodes_len: *mut usize,
) -> i32 {
    if path_ptr.is_null()
        || path_len == 0
        || out_nodes_ptr.is_null()
        || out_nodes_len.is_null()
    {
        return -1;
    }
    *out_nodes_ptr = std::ptr::null_mut();
    *out_nodes_len = 0;

    let path_bytes = std::slice::from_raw_parts(path_ptr, path_len);
    let Ok(path_str) = std::str::from_utf8(path_bytes) else {
        return -1;
    };
    let Some(nodes) = lod_cache::read_lod_cache(Path::new(path_str), expected_mtime) else {
        return 1;
    };
    if nodes.is_empty() {
        return 0;
    }

    let mut out_vec: Vec<RtestMcaNodeOutput> = Vec::with_capacity(nodes.len());
    for node in nodes {
        out_vec.push(RtestMcaNodeOutput {
            level: node.level,
            nx: node.nx,
            ny: node.ny,
            nz: node.nz,
            mesh: pack_mesh_output(node.vertices, node.materials),
        });
    }
    let len = out_vec.len();
    let boxed = out_vec.into_boxed_slice();
    *out_nodes_ptr = Box::into_raw(boxed) as *mut RtestMcaNodeOutput;
    *out_nodes_len = len;
    0
}

/// Writes a zlib-compressed `.lod` region cache file atomically via `.tmp` + rename.
/// Returns 0 on success, -1 on invalid arguments or I/O failure.
///
/// # Safety
/// `path_ptr` must be valid for `path_len` bytes. If `nodes_len > 0`, `nodes_ptr` must point to
/// `nodes_len` valid `RtestMcaNodeOutput` entries whose vertex/material pointers are valid.
#[no_mangle]
pub unsafe extern "C" fn rtest_scene_write_lod_cache(
    path_ptr: *const u8,
    path_len: usize,
    mtime: i64,
    nodes_ptr: *const RtestMcaNodeOutput,
    nodes_len: usize,
) -> i32 {
    if path_ptr.is_null()
        || path_len == 0
        || nodes_len > MAX_CACHE_NODES
        || (nodes_len > 0 && nodes_ptr.is_null())
    {
        return -1;
    }
    let path_bytes = std::slice::from_raw_parts(path_ptr, path_len);
    let Ok(path_str) = std::str::from_utf8(path_bytes) else {
        return -1;
    };

    let mut refs: Vec<CachedLodNodeRef<'_>> = Vec::with_capacity(nodes_len);
    if nodes_len > 0 {
        let nodes = std::slice::from_raw_parts(nodes_ptr, nodes_len);
        for item in nodes {
            let v_len = item.mesh.vertices_len;
            let m_len = item.mesh.materials_len;
            if v_len > MAX_VERTEX_FLOATS
                || m_len > MAX_MATERIAL_FLOATS
                || (v_len > 0 && item.mesh.vertices_ptr.is_null())
                || (m_len > 0 && item.mesh.materials_ptr.is_null())
            {
                return -1;
            }
            let vertices = if v_len == 0 {
                &[]
            } else {
                std::slice::from_raw_parts(item.mesh.vertices_ptr, v_len)
            };
            let materials = if m_len == 0 {
                &[]
            } else {
                std::slice::from_raw_parts(item.mesh.materials_ptr, m_len)
            };
            refs.push(CachedLodNodeRef {
                level: item.level,
                nx: item.nx,
                ny: item.ny,
                nz: item.nz,
                vertices,
                materials,
            });
        }
    }

    match lod_cache::write_lod_cache(Path::new(path_str), mtime, &refs) {
        Ok(()) => 0,
        Err(_) => -1,
    }
}

/// Uploads the block-name -> (rgba, flags) appearance lookup table into `engine`.
///
/// # Safety
/// `engine` and `data_ptr` must be valid non-null pointers.
#[no_mangle]
pub unsafe extern "C" fn rtest_scene_set_block_table(
    engine: *mut SceneEngine,
    data_ptr: *const u8,
    data_len: usize,
) -> i32 {
    if engine.is_null() || data_ptr.is_null() || data_len < 4 {
        return -1;
    }
    let bytes = std::slice::from_raw_parts(data_ptr, data_len);
    let Some(parsed) = mca::parse_block_table(bytes) else {
        return -1;
    };
    if let Ok(mut guard) = (*engine).block_table.write() {
        *guard = parsed;
        0
    } else {
        -1
    }
}

/// Imports an `.mca` region file directly in Rust across `engine.pool` threads,
/// returning multi-section node-level Binary Greedy Meshing outputs.
///
/// # Safety
/// All pointer arguments must be valid non-null pointers.
#[no_mangle]
pub unsafe extern "C" fn rtest_scene_import_mca_region(
    engine: *mut SceneEngine,
    path_ptr: *const u8,
    path_len: usize,
    rx: i32,
    rz: i32,
    cam_cx: i32,
    cam_cz: i32,
    far_radius_chunks: i32,
    max_level: i32,
    out_nodes_ptr: *mut *mut RtestMcaNodeOutput,
    out_nodes_len: *mut usize,
) -> i32 {
    if engine.is_null()
        || path_ptr.is_null()
        || out_nodes_ptr.is_null()
        || out_nodes_len.is_null()
    {
        return -1;
    }
    *out_nodes_ptr = std::ptr::null_mut();
    *out_nodes_len = 0;

    let path_bytes = std::slice::from_raw_parts(path_ptr, path_len);
    let Ok(path_str) = std::str::from_utf8(path_bytes) else {
        return -1;
    };
    let Ok(mca_bytes) = std::fs::read(path_str) else {
        return 0;
    };
    let Ok(table_guard) = (*engine).block_table.read() else {
        return -1;
    };

    let built = mca::import_mca_region(
        &(*engine).pool,
        &mca_bytes,
        rx,
        rz,
        cam_cx,
        cam_cz,
        far_radius_chunks,
        max_level,
        &table_guard,
    );
    if built.is_empty() {
        return 0;
    }

    let mut out_vec: Vec<RtestMcaNodeOutput> = Vec::with_capacity(built.len());
    for node in built {
        let mut mesh = node.mesh;
        let v_ptr = mesh.vertices.as_mut_ptr();
        let v_len = mesh.vertices.len();
        let v_cap = mesh.vertices.capacity();
        let m_ptr = mesh.materials.as_mut_ptr();
        let m_len = mesh.materials.len();
        let m_cap = mesh.materials.capacity();
        std::mem::forget(mesh);
        out_vec.push(RtestMcaNodeOutput {
            level: node.key.level,
            nx: node.key.x,
            ny: node.key.y,
            nz: node.key.z,
            mesh: RtestMeshOutput {
                vertices_ptr: v_ptr,
                vertices_len: v_len,
                materials_ptr: m_ptr,
                materials_len: m_len,
                _vertices_cap: v_cap,
                _materials_cap: m_cap,
            },
        });
    }
    let len = out_vec.len();
    let boxed = out_vec.into_boxed_slice();
    *out_nodes_ptr = Box::into_raw(boxed) as *mut RtestMcaNodeOutput;
    *out_nodes_len = len;
    0
}

/// Frees node outputs returned by `rtest_scene_import_mca_region`.
///
/// # Safety
/// `nodes_ptr` and `len` must match the values returned by `rtest_scene_import_mca_region`.
#[no_mangle]
pub unsafe extern "C" fn rtest_scene_free_mca_nodes(nodes_ptr: *mut RtestMcaNodeOutput, len: usize) {
    if nodes_ptr.is_null() || len == 0 {
        return;
    }
    let slice = Box::from_raw(std::ptr::slice_from_raw_parts_mut(nodes_ptr, len));
    for mut item in slice.into_vec() {
        rtest_scene_free_mesh(&mut item.mesh);
    }
}

/// Frees a `u32` buffer returned by `rtest_scene_pack_section_materials`,
/// `rtest_scene_extract_section_emitters`, or `rtest_scene_diff_words`.
///
/// # Safety
/// `ptr` and `len` must match the allocated `u32` element count returned by the FFI producer
/// (for `rtest_scene_diff_words`, pass `range_count * 2`).
#[no_mangle]
pub unsafe extern "C" fn rtest_scene_free_u32_buf(ptr: *mut u32, len: usize) {
    if ptr.is_null() || len == 0 {
        return;
    }
    drop(Box::from_raw(std::ptr::slice_from_raw_parts_mut(ptr, len)));
}

fn export_u32_vec(vec: Vec<u32>) -> (*mut u32, usize) {
    if vec.is_empty() {
        return (std::ptr::null_mut(), 0);
    }
    let len = vec.len();
    let boxed = vec.into_boxed_slice();
    (Box::into_raw(boxed) as *mut u32, len)
}

/// Packs section material floats into compact GPU words (32 B/tri fine or 16 B/tri coarse)
/// while deduplicating into `engine`'s material palette.
/// Returns 0 on success, 1 if `coarse != 0` falls back because UV/flag is out of range, or -1 on error.
///
/// # Safety
/// `engine`, `out_packed_ptr`, and `out_packed_len` must be valid non-null pointers.
/// If `float_len > 0`, `material_floats_ptr` must be valid for `float_len` floats.
#[no_mangle]
pub unsafe extern "C" fn rtest_scene_pack_section_materials(
    engine: *mut SceneEngine,
    material_floats_ptr: *const f32,
    float_len: usize,
    coarse: u32,
    out_packed_ptr: *mut *mut u32,
    out_packed_len: *mut usize,
) -> i32 {
    if engine.is_null()
        || out_packed_ptr.is_null()
        || out_packed_len.is_null()
        || (float_len > 0 && material_floats_ptr.is_null())
    {
        return -1;
    }
    *out_packed_ptr = std::ptr::null_mut();
    *out_packed_len = 0;

    let floats = if float_len == 0 {
        &[]
    } else {
        std::slice::from_raw_parts(material_floats_ptr, float_len)
    };
    let Ok(mut palette) = (*engine).material_palette.lock() else {
        return -1;
    };
    if coarse != 0 {
        match palette.pack_section_coarse(floats) {
            Ok(Some(packed)) => {
                let (ptr, len) = export_u32_vec(packed);
                *out_packed_ptr = ptr;
                *out_packed_len = len;
                0
            }
            Ok(None) => 1,
            Err(()) => -1,
        }
    } else {
        match palette.pack_section_fine(floats) {
            Ok(packed) => {
                let (ptr, len) = export_u32_vec(packed);
                *out_packed_ptr = ptr;
                *out_packed_len = len;
                0
            }
            Err(()) => -1,
        }
    }
}

/// Returns the number of deduplicated entries in `engine`'s material palette.
///
/// # Safety
/// `engine` must be a valid pointer returned by `rtest_scene_create` or null.
#[no_mangle]
pub unsafe extern "C" fn rtest_scene_palette_count(engine: *mut SceneEngine) -> usize {
    let Some(engine) = engine.as_ref() else {
        return 0;
    };
    engine
        .material_palette
        .lock()
        .map(|p| p.entry_count())
        .unwrap_or(0)
}

/// Copies palette entries `[start_entry, end_entry)` (20 `u32` words each) into `dst_words_ptr`.
/// Returns 0 on success, -1 on invalid arguments or range.
///
/// # Safety
/// `engine` must be valid. If `end_entry > start_entry`, `dst_words_ptr` must be valid for
/// at least `(end_entry - start_entry) * 20` writable `u32` words.
#[no_mangle]
pub unsafe extern "C" fn rtest_scene_palette_copy_range(
    engine: *mut SceneEngine,
    start_entry: usize,
    end_entry: usize,
    dst_words_ptr: *mut u32,
    dst_words_len: usize,
) -> i32 {
    if engine.is_null() {
        return -1;
    }
    let Some(entries_count) = end_entry.checked_sub(start_entry) else {
        return -1;
    };
    let Some(needed_words) = entries_count.checked_mul(material::PALETTE_WORDS_PER_ENTRY) else {
        return -1;
    };
    if dst_words_len < needed_words || (needed_words > 0 && dst_words_ptr.is_null()) {
        return -1;
    }
    let Ok(palette) = (*engine).material_palette.lock() else {
        return -1;
    };
    let dst = if needed_words == 0 {
        &mut []
    } else {
        std::slice::from_raw_parts_mut(dst_words_ptr, needed_words)
    };
    match palette.copy_range(start_entry, end_entry, dst) {
        Ok(()) => 0,
        Err(()) => -1,
    }
}

/// Extracts emitting triangles from one section and builds its local Morton-ordered light subtree.
/// Returns 0 on success, -1 on invalid arguments or out-of-bounds triangle indices.
/// Caller must free non-null `*out_words_ptr` via `rtest_scene_free_u32_buf(*out_words_ptr, *out_words_len)`.
///
/// # Safety
/// `out_words_ptr`, `out_words_len`, `out_bounds`, and `out_count` must be valid non-null pointers.
/// Non-empty input slices must have valid pointers.
#[no_mangle]
pub unsafe extern "C" fn rtest_scene_extract_section_emitters(
    vertices_ptr: *const f32,
    vertices_len: usize,
    materials_ptr: *const f32,
    materials_len: usize,
    emissive_tris_ptr: *const i32,
    emissive_tris_len: usize,
    out_words_ptr: *mut *mut u32,
    out_words_len: *mut usize,
    out_bounds: *mut [f32; 7],
    out_count: *mut u32,
) -> i32 {
    if out_words_ptr.is_null()
        || out_words_len.is_null()
        || out_bounds.is_null()
        || out_count.is_null()
        || (vertices_len > 0 && vertices_ptr.is_null())
        || (materials_len > 0 && materials_ptr.is_null())
        || (emissive_tris_len > 0 && emissive_tris_ptr.is_null())
    {
        return -1;
    }
    *out_words_ptr = std::ptr::null_mut();
    *out_words_len = 0;
    *out_bounds = [0.0; 7];
    *out_count = 0;

    let vertices = if vertices_len == 0 {
        &[]
    } else {
        std::slice::from_raw_parts(vertices_ptr, vertices_len)
    };
    let materials = if materials_len == 0 {
        &[]
    } else {
        std::slice::from_raw_parts(materials_ptr, materials_len)
    };
    let emissive_tris = if emissive_tris_len == 0 {
        &[]
    } else {
        std::slice::from_raw_parts(emissive_tris_ptr, emissive_tris_len)
    };

    match light_tree::extract_section_emitters(vertices, materials, emissive_tris) {
        Ok(out) => {
            let (ptr, len) = export_u32_vec(out.local_words);
            *out_words_ptr = ptr;
            *out_words_len = len;
            *out_bounds = out.bounds;
            *out_count = out.count;
            0
        }
        Err(()) => -1,
    }
}

/// Builds the top-level Morton-ordered light tree words (excluding inline local subtrees) in Rust.
/// Returns 0 on success, -1 on invalid arguments.
/// Caller must free non-null `*out_words_ptr` via `rtest_scene_free_u32_buf(*out_words_ptr, *out_words_len)`
/// and `*out_packed_src_ptr` via `rtest_scene_free_u32_buf(*out_packed_src_ptr, *out_packed_src_len)`.
///
/// # Safety
/// All `out_*` pointers must be valid non-null pointers. When `section_count > 0`,
/// `sections_ptr` must be valid for `section_count` elements.
#[no_mangle]
pub unsafe extern "C" fn rtest_scene_build_top_light_tree(
    sections_ptr: *const light_tree::RtestTopSectionInput,
    section_count: usize,
    gpu_build: i32,
    top_level_only: i32,
    out_words_ptr: *mut *mut u32,
    out_words_len: *mut usize,
    out_packed_src_ptr: *mut *mut u32,
    out_packed_src_len: *mut usize,
    out_total_emitters: *mut u32,
) -> i32 {
    if out_words_ptr.is_null()
        || out_words_len.is_null()
        || out_packed_src_ptr.is_null()
        || out_packed_src_len.is_null()
        || out_total_emitters.is_null()
        || (section_count > 0 && sections_ptr.is_null())
    {
        return -1;
    }
    *out_words_ptr = std::ptr::null_mut();
    *out_words_len = 0;
    *out_packed_src_ptr = std::ptr::null_mut();
    *out_packed_src_len = 0;
    *out_total_emitters = 0;

    let sections = if section_count == 0 {
        &[]
    } else {
        std::slice::from_raw_parts(sections_ptr, section_count)
    };
    let out = light_tree::build_top_light_tree(sections, gpu_build != 0, top_level_only != 0);
    let (w_ptr, w_len) = export_u32_vec(out.words);
    let (p_ptr, p_len) = export_u32_vec(out.packed_src);
    *out_words_ptr = w_ptr;
    *out_words_len = w_len;
    *out_packed_src_ptr = p_ptr;
    *out_packed_src_len = p_len;
    *out_total_emitters = out.total_emitters;
    0
}

/// Scans two `u32` word slices of length `len` for differing spans `[start, end)`, merging gaps
/// of at most `max_gap_words` equal words. Writes `[start0, end0, start1, end1, ...]` into
/// `*out_ranges_ptr` and the number of ranges into `*out_range_count`.
/// Caller must free non-null `*out_ranges_ptr` via `rtest_scene_free_u32_buf(ptr, range_count * 2)`.
///
/// # Safety
/// `out_ranges_ptr` and `out_range_count` must be valid non-null pointers.
/// If `len > 0`, `curr_ptr` must be valid for `len` words, and `prev_ptr` may be null (meaning all dirty)
/// or valid for `len` words.
#[no_mangle]
pub unsafe extern "C" fn rtest_scene_diff_words(
    prev_ptr: *const u32,
    curr_ptr: *const u32,
    len: usize,
    max_gap_words: u32,
    out_ranges_ptr: *mut *mut u32,
    out_range_count: *mut usize,
) -> i32 {
    if out_ranges_ptr.is_null()
        || out_range_count.is_null()
        || (len > 0 && curr_ptr.is_null())
    {
        return -1;
    }
    *out_ranges_ptr = std::ptr::null_mut();
    *out_range_count = 0;

    if len == 0 {
        return 0;
    }
    let curr = std::slice::from_raw_parts(curr_ptr, len);
    let prev = if prev_ptr.is_null() {
        None
    } else {
        Some(std::slice::from_raw_parts(prev_ptr, len))
    };
    let ranges = delta::diff_words(prev, curr, max_gap_words);
    let range_count = ranges.len() / 2;
    let (ptr, _word_len) = export_u32_vec(ranges);
    *out_ranges_ptr = ptr;
    *out_range_count = range_count;
    0
}

#[no_mangle]
pub extern "C" fn rtest_weather_create() -> *mut weather::WeatherSolver {
    Box::into_raw(Box::new(weather::WeatherSolver::default()))
}

/// # Safety
/// `solver` must be a pointer returned by `rtest_weather_create` or null.
#[no_mangle]
pub unsafe extern "C" fn rtest_weather_destroy(solver: *mut weather::WeatherSolver) {
    if !solver.is_null() {
        drop(Box::from_raw(solver));
    }
}

/// # Safety
/// `solver` must be a valid pointer returned by `rtest_weather_create`.
#[no_mangle]
pub unsafe extern "C" fn rtest_weather_reset(solver: *mut weather::WeatherSolver) {
    if !solver.is_null() {
        (*solver).reset();
    }
}

/// # Safety
/// `solver`, `input`, and `output` must be valid non-null pointers.
#[no_mangle]
pub unsafe extern "C" fn rtest_weather_step(
    solver: *mut weather::WeatherSolver,
    input: *const weather::RtestWeatherInput,
    output: *mut weather::RtestWeatherOutput,
) -> i32 {
    if solver.is_null() || input.is_null() || output.is_null() {
        return -1;
    }
    *output = (*solver).step(&*input);
    0
}

#[cfg(test)]
mod ffi_tests {
    use super::*;
    use std::time::{SystemTime, UNIX_EPOCH};

    #[test]
    fn region_ffi_upsert_merge_remove_roundtrip() {
        let engine = rtest_scene_create(2);
        assert!(!engine.is_null());
        unsafe {
            let v1 = [1.0f32; 9];
            let m1 = [2.0f32; 28];
            let v2 = [3.0f32; 9];
            let m2 = [4.0f32; 28];
            let (mut rx, mut ry, mut rz) = (0, 0, 0);
            assert_eq!(
                rtest_scene_upsert_region_section(
                    engine,
                    -1,
                    0,
                    -1,
                    v1.as_ptr(),
                    v1.len(),
                    m1.as_ptr(),
                    m1.len(),
                    &mut rx,
                    &mut ry,
                    &mut rz,
                ),
                0
            );
            assert_eq!((rx, ry, rz), (-1, 0, -1));
            assert_eq!(
                rtest_scene_upsert_region_section(
                    engine,
                    -4,
                    3,
                    -4,
                    v2.as_ptr(),
                    v2.len(),
                    m2.as_ptr(),
                    m2.len(),
                    &mut rx,
                    &mut ry,
                    &mut rz,
                ),
                0
            );
            assert_eq!((rx, ry, rz), (-1, 0, -1));

            let mut out = empty_mesh_output();
            assert_eq!(rtest_scene_merge_region(engine, -1, 0, -1, &mut out), 0);
            assert_eq!(out.vertices_len, 18);
            assert_eq!(out.materials_len, 56);
            rtest_scene_free_mesh(&mut out);

            assert_eq!(rtest_scene_remove_region_section(engine, -1, 0, -1), 0);
            assert_eq!(rtest_scene_merge_region(engine, -1, 0, -1, &mut out), 0);
            assert_eq!(out.vertices_len, 9);
            assert_eq!(out.materials_len, 28);
            rtest_scene_free_mesh(&mut out);

            assert_eq!(rtest_scene_remove_region_section(engine, -4, 3, -4), 0);
            assert_eq!(rtest_scene_merge_region(engine, -1, 0, -1, &mut out), 1);

            rtest_scene_destroy(engine);
        }
    }

    #[test]
    fn lod_cache_ffi_roundtrip() {
        let nanos = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_nanos();
        let path = std::env::temp_dir().join(format!(
            "rtest_ffi_lod_{}_{}.lod",
            std::process::id(),
            nanos
        ));
        let path_str = path.to_string_lossy().to_string();
        let mut verts = vec![1.0f32, 2.0, 3.0, 4.0, 5.0, 6.0, 7.0, 8.0, 9.0];
        let mut mats = vec![0.25f32; 28];
        let node = RtestMcaNodeOutput {
            level: 1,
            nx: -2,
            ny: 3,
            nz: -4,
            mesh: RtestMeshOutput {
                vertices_ptr: verts.as_mut_ptr(),
                vertices_len: verts.len(),
                materials_ptr: mats.as_mut_ptr(),
                materials_len: mats.len(),
                _vertices_cap: 0,
                _materials_cap: 0,
            },
        };
        unsafe {
            assert_eq!(
                rtest_scene_write_lod_cache(path_str.as_ptr(), path_str.len(), 42_000, &node, 1),
                0
            );

            let mut out_ptr: *mut RtestMcaNodeOutput = std::ptr::null_mut();
            let mut out_len: usize = 0;
            assert_eq!(
                rtest_scene_read_lod_cache(
                    path_str.as_ptr(),
                    path_str.len(),
                    42_000,
                    &mut out_ptr,
                    &mut out_len,
                ),
                0
            );
            assert_eq!(out_len, 1);
            assert!(!out_ptr.is_null());
            let read_node = &*out_ptr;
            assert_eq!((read_node.level, read_node.nx, read_node.ny, read_node.nz), (1, -2, 3, -4));
            assert_eq!(read_node.mesh.vertices_len, 9);
            assert_eq!(read_node.mesh.materials_len, 28);
            rtest_scene_free_mca_nodes(out_ptr, out_len);

            assert_eq!(
                rtest_scene_read_lod_cache(
                    path_str.as_ptr(),
                    path_str.len(),
                    99_999,
                    &mut out_ptr,
                    &mut out_len,
                ),
                1
            );
            assert_eq!(out_len, 0);
            assert!(out_ptr.is_null());
        }
        let _ = std::fs::remove_file(&path);
    }

    #[test]
    fn wave3_ffi_material_light_tree_delta_roundtrip() {
        let engine = rtest_scene_create(2);
        assert!(!engine.is_null());
        unsafe {
            // 1. Material palette FFI
            let mut mat = [0.0f32; 28];
            mat[0] = 1.0;
            mat[1] = 0.5;
            mat[2] = 0.25;
            mat[3] = 1.0;
            mat[5] = 1.0;
            mat[8] = 0.1;
            mat[9] = 0.2;
            mat[10] = 0.3;
            mat[11] = 0.4;
            mat[12] = 0.5;
            mat[13] = 0.6;
            mat[14] = 1.0;
            mat[22] = 3.0;

            let mut packed_ptr: *mut u32 = std::ptr::null_mut();
            let mut packed_len: usize = 0;
            assert_eq!(
                rtest_scene_pack_section_materials(
                    engine,
                    mat.as_ptr(),
                    mat.len(),
                    0,
                    &mut packed_ptr,
                    &mut packed_len,
                ),
                0
            );
            assert_eq!(packed_len, 8);
            assert_eq!(rtest_scene_palette_count(engine), 1);
            rtest_scene_free_u32_buf(packed_ptr, packed_len);

            assert_eq!(
                rtest_scene_pack_section_materials(
                    engine,
                    mat.as_ptr(),
                    mat.len(),
                    1,
                    &mut packed_ptr,
                    &mut packed_len,
                ),
                0
            );
            assert_eq!(packed_len, 4);
            assert_eq!(rtest_scene_palette_count(engine), 2);
            rtest_scene_free_u32_buf(packed_ptr, packed_len);

            let mut pal_words = [0u32; 40];
            assert_eq!(
                rtest_scene_palette_copy_range(engine, 0, 2, pal_words.as_mut_ptr(), pal_words.len()),
                0
            );
            assert_eq!(pal_words[18], 0);
            assert_eq!(pal_words[20 + 18], material::pack_unorm4x8(1.0, 0.5, 0.25, 1.0));

            // 2. Light tree FFI
            let verts = [0.0f32, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0, 0.0];
            let tris = [0i32];
            let mut words_ptr: *mut u32 = std::ptr::null_mut();
            let mut words_len: usize = 0;
            let mut bounds = [0.0f32; 7];
            let mut count = 0u32;
            assert_eq!(
                rtest_scene_extract_section_emitters(
                    verts.as_ptr(),
                    verts.len(),
                    mat.as_ptr(),
                    mat.len(),
                    tris.as_ptr(),
                    tris.len(),
                    &mut words_ptr,
                    &mut words_len,
                    &mut bounds,
                    &mut count,
                ),
                0
            );
            assert_eq!(count, 1);
            assert!(words_len > 0);
            assert!(bounds[6] > 0.0);
            rtest_scene_free_u32_buf(words_ptr, words_len);

            // 3. Delta FFI
            let prev = [1u32, 2, 3, 4, 5, 6, 7, 8];
            let curr = [1u32, 9, 3, 4, 10, 6, 7, 8];
            let mut ranges_ptr: *mut u32 = std::ptr::null_mut();
            let mut range_count: usize = 0;
            assert_eq!(
                rtest_scene_diff_words(
                    prev.as_ptr(),
                    curr.as_ptr(),
                    prev.len(),
                    0,
                    &mut ranges_ptr,
                    &mut range_count,
                ),
                0
            );
            assert_eq!(range_count, 2);
            let slice = std::slice::from_raw_parts(ranges_ptr, range_count * 2);
            assert_eq!(slice, &[1, 2, 4, 5]);
            rtest_scene_free_u32_buf(ranges_ptr, range_count * 2);

            rtest_scene_destroy(engine);
        }
    }
}
