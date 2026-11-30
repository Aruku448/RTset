//! Binary `.lod` region cache encoder/decoder compatible with `SaveRegionLodLoader`.
//!
//! File format (zlib-compressed via `flate2::ZlibEncoder` / `ZlibDecoder`, matching Java's
//! `DeflaterOutputStream` / `InflaterInputStream`):
//! - `magic`: i32 big-endian (`0x52544D39`, ASCII `"RTM9"`)
//! - `mtime`: i64 big-endian
//! - `count`: i32 big-endian (`0..=65536`)
//! - `count` nodes, each:
//!   - `level`, `nx`, `ny`, `nz`: 4x i32 big-endian
//!   - `v_len`: i32 big-endian (`0..=8_000_000`)
//!   - `m_len`: i32 big-endian (`0..=32_000_000`)
//!   - `vertices`: `v_len` x f32 little-endian
//!   - `materials`: `m_len` x f32 little-endian

use flate2::read::ZlibDecoder;
use flate2::write::ZlibEncoder;
use flate2::Compression;
use std::fs::{self, File};
use std::io::{self, BufReader, BufWriter, Read, Write};
use std::path::{Path, PathBuf};

pub const CACHE_MAGIC: i32 = 0x5254_4D39;
pub const MAX_CACHE_NODES: usize = 65_536;
pub const MAX_VERTEX_FLOATS: usize = 8_000_000;
pub const MAX_MATERIAL_FLOATS: usize = 32_000_000;

#[derive(Clone, Debug, PartialEq)]
pub struct CachedLodNode {
    pub level: i32,
    pub nx: i32,
    pub ny: i32,
    pub nz: i32,
    pub vertices: Vec<f32>,
    pub materials: Vec<f32>,
}

pub struct CachedLodNodeRef<'a> {
    pub level: i32,
    pub nx: i32,
    pub ny: i32,
    pub nz: i32,
    pub vertices: &'a [f32],
    pub materials: &'a [f32],
}

fn read_be_i32<R: Read>(reader: &mut R) -> io::Result<i32> {
    let mut buf = [0u8; 4];
    reader.read_exact(&mut buf)?;
    Ok(i32::from_be_bytes(buf))
}

fn read_be_i64<R: Read>(reader: &mut R) -> io::Result<i64> {
    let mut buf = [0u8; 8];
    reader.read_exact(&mut buf)?;
    Ok(i64::from_be_bytes(buf))
}

fn read_le_f32_vec<R: Read>(reader: &mut R, len: usize) -> io::Result<Vec<f32>> {
    if len == 0 {
        return Ok(Vec::new());
    }
    let byte_len = len
        .checked_mul(4)
        .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidData, "float length overflow"))?;
    let mut bytes = vec![0u8; byte_len];
    reader.read_exact(&mut bytes)?;
    let mut out = Vec::with_capacity(len);
    for chunk in bytes.chunks_exact(4) {
        out.push(f32::from_le_bytes([chunk[0], chunk[1], chunk[2], chunk[3]]));
    }
    Ok(out)
}

fn write_le_f32_slice<W: Write>(writer: &mut W, data: &[f32]) -> io::Result<()> {
    let mut buf = [0u8; 4096];
    for chunk in data.chunks(1024) {
        let mut offset = 0;
        for &val in chunk {
            let b = val.to_le_bytes();
            buf[offset..offset + 4].copy_from_slice(&b);
            offset += 4;
        }
        writer.write_all(&buf[..offset])?;
    }
    Ok(())
}

/// Reads and validates a `.lod` region cache file.
/// Returns `Ok(Some(nodes))` on hit, `Ok(None)` on miss/mtime mismatch/corrupt data.
pub fn read_lod_cache(path: &Path, expected_mtime: i64) -> Option<Vec<CachedLodNode>> {
    let file = File::open(path).ok()?;
    let decoder = ZlibDecoder::new(BufReader::new(file));
    let mut reader = BufReader::new(decoder);

    let magic = read_be_i32(&mut reader).ok()?;
    if magic != CACHE_MAGIC {
        return None;
    }
    let cached_mtime = read_be_i64(&mut reader).ok()?;
    if cached_mtime != expected_mtime {
        return None;
    }
    let count_raw = read_be_i32(&mut reader).ok()?;
    if count_raw < 0 || (count_raw as usize) > MAX_CACHE_NODES {
        return None;
    }
    let count = count_raw as usize;
    let mut nodes = Vec::with_capacity(count);
    for _ in 0..count {
        let level = read_be_i32(&mut reader).ok()?;
        let nx = read_be_i32(&mut reader).ok()?;
        let ny = read_be_i32(&mut reader).ok()?;
        let nz = read_be_i32(&mut reader).ok()?;
        let v_len_raw = read_be_i32(&mut reader).ok()?;
        let m_len_raw = read_be_i32(&mut reader).ok()?;
        if v_len_raw < 0
            || m_len_raw < 0
            || (v_len_raw as usize) > MAX_VERTEX_FLOATS
            || (m_len_raw as usize) > MAX_MATERIAL_FLOATS
        {
            return None;
        }
        let vertices = read_le_f32_vec(&mut reader, v_len_raw as usize).ok()?;
        let materials = read_le_f32_vec(&mut reader, m_len_raw as usize).ok()?;
        nodes.push(CachedLodNode {
            level,
            nx,
            ny,
            nz,
            vertices,
            materials,
        });
    }
    Some(nodes)
}

/// Writes a `.lod` region cache file atomically via `<path>.tmp` + rename.
pub fn write_lod_cache(path: &Path, mtime: i64, nodes: &[CachedLodNodeRef<'_>]) -> io::Result<()> {
    if nodes.len() > MAX_CACHE_NODES {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "too many cache nodes",
        ));
    }
    for node in nodes {
        if node.vertices.len() > MAX_VERTEX_FLOATS || node.materials.len() > MAX_MATERIAL_FLOATS {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "node mesh exceeds cache limits",
            ));
        }
    }
    if let Some(parent) = path.parent() {
        if !parent.as_os_str().is_empty() {
            fs::create_dir_all(parent)?;
        }
    }
    let mut tmp_os = path.as_os_str().to_os_string();
    tmp_os.push(".tmp");
    let tmp_path = PathBuf::from(tmp_os);

    let write_result = (|| -> io::Result<()> {
        let file = File::create(&tmp_path)?;
        let encoder = ZlibEncoder::new(BufWriter::new(file), Compression::default());
        let mut writer = BufWriter::new(encoder);

        writer.write_all(&CACHE_MAGIC.to_be_bytes())?;
        writer.write_all(&mtime.to_be_bytes())?;
        writer.write_all(&(nodes.len() as i32).to_be_bytes())?;
        for node in nodes {
            writer.write_all(&node.level.to_be_bytes())?;
            writer.write_all(&node.nx.to_be_bytes())?;
            writer.write_all(&node.ny.to_be_bytes())?;
            writer.write_all(&node.nz.to_be_bytes())?;
            writer.write_all(&(node.vertices.len() as i32).to_be_bytes())?;
            writer.write_all(&(node.materials.len() as i32).to_be_bytes())?;
            write_le_f32_slice(&mut writer, node.vertices)?;
            write_le_f32_slice(&mut writer, node.materials)?;
        }
        let encoder = writer.into_inner().map_err(|e| e.into_error())?;
        let mut buf_file = encoder.finish()?;
        buf_file.flush()?;
        Ok(())
    })();

    if let Err(err) = write_result {
        let _ = fs::remove_file(&tmp_path);
        return Err(err);
    }

    if let Err(err) = fs::rename(&tmp_path, path) {
        let _ = fs::remove_file(&tmp_path);
        return Err(err);
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::{SystemTime, UNIX_EPOCH};

    fn temp_cache_path(tag: &str) -> PathBuf {
        let nanos = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_nanos();
        std::env::temp_dir().join(format!(
            "rtest_lod_cache_{}_{}_{}.lod",
            tag,
            std::process::id(),
            nanos
        ))
    }

    #[test]
    fn roundtrip_and_validation() {
        let path = temp_cache_path("roundtrip");
        let verts = vec![1.25f32, -2.5, 3.75, 4.0, 5.0, 6.0, 7.0, 8.0, 9.0];
        let mats = vec![0.5f32; 28];
        let nodes = [CachedLodNodeRef {
            level: 2,
            nx: -3,
            ny: 4,
            nz: -5,
            vertices: &verts,
            materials: &mats,
        }];
        write_lod_cache(&path, 1_700_000_000_123, &nodes).unwrap();

        let hit = read_lod_cache(&path, 1_700_000_000_123).unwrap();
        assert_eq!(hit.len(), 1);
        assert_eq!(hit[0].level, 2);
        assert_eq!(hit[0].nx, -3);
        assert_eq!(hit[0].ny, 4);
        assert_eq!(hit[0].nz, -5);
        assert_eq!(hit[0].vertices, verts);
        assert_eq!(hit[0].materials, mats);

        // mtime mismatch -> None
        assert!(read_lod_cache(&path, 999).is_none());

        // corrupt file -> None
        fs::write(&path, b"not valid zlib").unwrap();
        assert!(read_lod_cache(&path, 1_700_000_000_123).is_none());

        let _ = fs::remove_file(&path);
        // missing file -> None
        assert!(read_lod_cache(&path, 1_700_000_000_123).is_none());
    }
}
