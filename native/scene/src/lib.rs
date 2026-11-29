//! RTest native Rust scene engine: parallel voxel LOD meshing and 4x4x4 Region management.

pub mod lod;
pub mod mca;
pub mod region;
pub mod weather;

use lod::{build_section_voxel_lod, LodMesh, VoxelPaletteEntry};
use rayon::prelude::*;
use region::RegionStore;
use std::collections::HashMap;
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

pub struct SceneEngine {
    pool: rayon::ThreadPool,
    regions: Mutex<RegionStore>,
    block_table: RwLock<HashMap<String, VoxelPaletteEntry>>,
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
