#!/usr/bin/env python3
"""
Local web server for live HDR Rec.2020 AgX curve tuning using real in-game
LabPBR textures (零雾构想 v5003), real RTest screenshots, active instance
config (rtest-client.toml), and DP-3 display EDID/KWin metadata.
"""

from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
import pathlib
import re
import subprocess
import sys
import urllib.parse
import zipfile

REPO_DIR = pathlib.Path(__file__).resolve().parent.parent
SHADER_PATH = REPO_DIR / "src/main/resources/rtest/shaders/post_processing.comp"
SHADER_SDR_SPV = REPO_DIR / "src/main/resources/rtest/shaders/post_processing.comp.spv"
SHADER_HDR_SPV = REPO_DIR / "src/main/resources/rtest/shaders/post_processing_hdr.comp.spv"
RTEST_DIR = pathlib.Path("/home/aruku/.minecraft/versions/RTest")
RTEST_CONFIG = RTEST_DIR / "config/rtest-client.toml"
RTEST_MODS_JAR = RTEST_DIR / "mods/rtest-0.1.0.jar"
SCREENSHOTS_DIR = RTEST_DIR / "screenshots"
RESOURCE_PACK_ZIP = RTEST_DIR / "resourcepacks/!!§r§f§l 零雾构想 v5003 §7- 2025-10-02 §0.zip"
PORT = int(os.environ.get("HDR_STUDIO_PORT", "8765"))


def read_rtest_config():
    defaults = {
        "hdrEnabled": True,
        "hdrWideGamutEnabled": True,
        "agxLook": 2,
        "toneMapping": "agx",
        "exposureEV": -1.04,
        "autoExposureStrength": 0.6,
        "bloomIntensity": 1.53,
        "saturation": 0.88,
        "gamma": 1.0,
        "colorTemperature": 6500.0,
        "agxMinEV": -9.05,
        "agxMaxEV": 7.51,
    }
    if not RTEST_CONFIG.exists():
        return defaults
    text = RTEST_CONFIG.read_text(encoding="utf-8", errors="replace")
    for key in list(defaults):
        m = re.search(rf"^\s*{re.escape(key)}\s*=\s*([^\s#]+)", text, re.MULTILINE)
        if not m:
            continue
        raw = m.group(1).strip().strip('"')
        if isinstance(defaults[key], bool):
            defaults[key] = raw.lower() == "true"
        elif isinstance(defaults[key], int):
            try:
                defaults[key] = int(float(raw))
            except ValueError:
                pass
        elif isinstance(defaults[key], float):
            try:
                defaults[key] = float(raw)
            except ValueError:
                pass
        else:
            defaults[key] = raw
    return defaults


def read_shader_params():
    defaults = {
        "insetMix": 0.16,
        "hdrPeak": 2.87,
        "shoulderStart": 0.85,
        "exponent": 1.20,
        "sat": 1.28,
    }
    if not SHADER_PATH.exists():
        return defaults
    text = SHADER_PATH.read_text(encoding="utf-8", errors="replace")
    m = re.search(r"vec3 agxHdrRec2020\(vec3 x\)\s*\{(.*?)\n\}", text, re.DOTALL)
    if not m:
        return defaults
    body = m.group(1)
    for key, pat in [
        ("insetMix", r"const float insetMix\s*=\s*([0-9.]+);"),
        ("hdrPeak", r"const float hdrPeak\s*=\s*([0-9.]+);"),
        ("shoulderStart", r"const float shoulderStart\s*=\s*([0-9.]+);"),
        ("exponent", r"float exponent\s*=\s*golden \? [0-9.]+ : ([0-9.]+);"),
        ("sat", r"float sat\s*=\s*golden \? [0-9.]+ : ([0-9.]+);"),
    ]:
        km = re.search(pat, body)
        if km:
            defaults[key] = float(km.group(1))
    return defaults


def read_display_info():
    info = {
        "name": "DP-3",
        "mode": "2560x1440@180Hz",
        "sdrNits": 500,
        "peakNits": 1436,
        "maxAvgNits": 1375,
        "minNits": 0.0565,
        "wcg": True,
        "edid": {"R": [0.6855, 0.3057], "G": [0.2295, 0.6777], "B": [0.1504, 0.0371], "W": [0.3154, 0.3320]},
    }
    try:
        out = subprocess.check_output(["kscreen-doctor", "-o"], text=True, stderr=subprocess.DEVNULL, timeout=3)
        m = re.search(r"Output:\s*\d+\s+(\S+).*?Modes:.*?(\d+x\d+@[0-9.]+)\*.*?SDR brightness:\s*(\d+)\s*nits.*?Peak brightness:\s*(\d+)\s*nits.*?Max average brightness:\s*(\d+)\s*nits", out, re.DOTALL)
        if m:
            info["name"] = m.group(1)
            info["mode"] = m.group(2) + "Hz"
            info["sdrNits"] = int(m.group(3))
            info["peakNits"] = int(m.group(4))
            info["maxAvgNits"] = int(m.group(5))
    except Exception:
        pass
    edid_path = pathlib.Path(f"/sys/class/drm/card1-{info['name']}/edid")
    if edid_path.exists():
        try:
            data = edid_path.read_bytes()
            if len(data) >= 35:
                rx = (data[27] << 2) | ((data[25] >> 6) & 3)
                ry = (data[28] << 2) | ((data[25] >> 4) & 3)
                gx = (data[29] << 2) | ((data[25] >> 2) & 3)
                gy = (data[30] << 2) | (data[25] & 3)
                bx = (data[31] << 2) | ((data[26] >> 6) & 3)
                by = (data[32] << 2) | ((data[26] >> 4) & 3)
                wx = (data[33] << 2) | ((data[26] >> 2) & 3)
                wy = (data[34] << 2) | (data[26] & 3)
                info["edid"] = {
                    "R": [round(rx / 1024.0, 4), round(ry / 1024.0, 4)],
                    "G": [round(gx / 1024.0, 4), round(gy / 1024.0, 4)],
                    "B": [round(bx / 1024.0, 4), round(by / 1024.0, 4)],
                    "W": [round(wx / 1024.0, 4), round(wy / 1024.0, 4)],
                }
        except Exception:
            pass
    return info


def list_screenshots():
    if not SCREENSHOTS_DIR.exists():
        return []
    files = sorted(SCREENSHOTS_DIR.glob("*.png"), key=lambda p: p.stat().st_mtime, reverse=True)
    return [f.name for f in files[:20]]


def apply_and_deploy(params):
    inset_mix = max(0.0, min(0.35, float(params["insetMix"])))
    hdr_peak = max(1.5, min(32.0, float(params["hdrPeak"])))
    shoulder_start = max(0.5, min(2.5, float(params["shoulderStart"])))
    exponent = max(0.5, min(1.8, float(params["exponent"])))
    sat = max(0.5, min(1.8, float(params["sat"])))

    text = SHADER_PATH.read_text(encoding="utf-8")
    new_fn = f"""vec3 agxHdrRec2020(vec3 x) {{
  const float insetMix = {inset_mix:.2f};
  const float hdrPeak = {hdr_peak:.2f};
  const float shoulderStart = {shoulder_start:.2f};
  vec3 v = max(mix(x, vec3(dot(x, REC2020_LUMA)), insetMix), vec3(0.0));
  vec3 head = max(v - shoulderStart, vec3(0.0));
  float span = max(0.1, hdrPeak - shoulderStart);
  vec3 shoulder = shoulderStart + span * head / (span + head);
  v = mix(v, shoulder, step(vec3(shoulderStart), v));
  if (p.options.x > 0.5) {{
    bool golden = p.options.x < 1.5;
    if (golden)
      v *= vec3(1.0, 0.85, 0.42);
    float exponent = golden ? 0.88 : {exponent:.2f};
    float sat = golden ? 0.85 : {sat:.2f};
    vec3 base = pow(clamp(v, vec3(0.0), vec3(1.0)), vec3(exponent));
    v = base + max(v - 1.0, vec3(0.0));
    v = max(mix(vec3(dot(v, REC2020_LUMA)), v, sat), vec3(0.0));
  }}
  v = (v - insetMix * vec3(dot(v, REC2020_LUMA))) / (1.0 - insetMix);
  return max(v, vec3(0.0));
}}"""
    updated, count = re.subn(r"vec3 agxHdrRec2020\(vec3 x\)\s*\{.*?\n\}", new_fn, text, count=1, flags=re.DOTALL)
    if count != 1:
        raise RuntimeError("Could not locate agxHdrRec2020 in post_processing.comp")
    SHADER_PATH.write_text(updated, encoding="utf-8")

    env = os.environ.copy()
    env["LC_ALL"] = "C.UTF-8"
    cmds = [
        ["glslangValidator", "-V", "--target-env", "vulkan1.2", str(SHADER_PATH), "-o", str(SHADER_SDR_SPV)],
        ["glslangValidator", "-V", "--target-env", "vulkan1.2", "-DHDR_OUTPUT=1", str(SHADER_PATH), "-o", str(SHADER_HDR_SPV)],
        ["./gradlew", "jar"],
    ]
    logs = []
    for cmd in cmds:
        proc = subprocess.run(cmd, cwd=str(REPO_DIR), env=env, capture_output=True, text=True, timeout=120)
        logs.append(f"$ {' '.join(cmd)}\n{proc.stdout}{proc.stderr}")
        if proc.returncode != 0:
            raise RuntimeError("\n".join(logs))

    built_jar = REPO_DIR / "build/libs/rtest-0.1.0.jar"
    RTEST_MODS_JAR.parent.mkdir(parents=True, exist_ok=True)
    RTEST_MODS_JAR.write_bytes(built_jar.read_bytes())
    return "\n".join(logs) + f"\nDeployed -> {RTEST_MODS_JAR}"


HTML_PAGE = r"""<!DOCTYPE html>
<html lang="zh-CN">
<head>
  <meta charset="UTF-8" />
  <meta name="viewport" content="width=device-width, initial-scale=1.0" />
  <title>RTest HDR 实时调校工作室 (游戏内 PBR 资源 + SDR 对照)</title>
  <style>
    :root {
      --bg: #0b0f17; --card: #131a26; --panel: #0f1520; --border: #243044;
      --fg: #e6edf7; --muted: #8fa1bc; --accent: #38bdf8; --accent2: #34d399;
    }
    * { box-sizing: border-box; }
    body { margin: 0; font-family: system-ui, -apple-system, sans-serif; background: var(--bg); color: var(--fg); font-size: 13px; }
    .wrap { max-width: 1460px; margin: 0 auto; padding: 14px 18px; display: grid; gap: 12px; }
    .topbar { display: flex; flex-wrap: wrap; justify-content: space-between; align-items: center; gap: 10px; border-bottom: 1px solid var(--border); padding-bottom: 10px; }
    .title { font-size: 16px; font-weight: 600; }
    .sub { font-size: 12px; color: var(--muted); font-family: ui-monospace, monospace; margin-top: 2px; }
    .btns { display: flex; flex-wrap: wrap; gap: 8px; align-items: center; }
    button, select { background: var(--card); color: var(--fg); border: 1px solid var(--border); border-radius: 6px; padding: 6px 10px; cursor: pointer; font-size: 12px; }
    button:hover { border-color: var(--accent); }
    button.primary { background: var(--accent); color: #06121e; border-color: var(--accent); font-weight: 600; }
    button.deploy { background: var(--accent2); color: #052015; border-color: var(--accent2); font-weight: 600; }
    .grid { display: grid; grid-template-columns: 340px 1fr; gap: 12px; }
    @media (max-width: 1024px) { .grid { grid-template-columns: 1fr; } }
    .card { background: var(--card); border: 1px solid var(--border); border-radius: 8px; padding: 12px; }
    .sec-title { font-weight: 600; margin-bottom: 8px; padding-bottom: 6px; border-bottom: 1px solid var(--border); display: flex; justify-content: space-between; align-items: center; }
    .slider-row { margin-bottom: 9px; }
    .slider-head { display: flex; justify-content: space-between; color: var(--muted); font-size: 12px; margin-bottom: 3px; }
    .slider-head span:last-child { color: var(--fg); font-family: ui-monospace, monospace; }
    input[type="range"] { width: 100%; accent-color: var(--accent); }
    .canvas-box { position: relative; background: #000; border-radius: 6px; overflow: hidden; border: 1px solid var(--border); }
    #previewCanvas { width: 100%; height: 450px; display: block; }
    .hud { position: absolute; top: 8px; left: 8px; right: 8px; display: flex; justify-content: space-between; pointer-events: none; font-family: ui-monospace, monospace; font-size: 11px; }
    .badge { background: rgba(11, 15, 23, 0.82); border: 1px solid var(--border); padding: 3px 8px; border-radius: 4px; }
    .charts { display: grid; grid-template-columns: 1fr 1fr; gap: 12px; margin-top: 12px; }
    @media (max-width: 820px) { .charts { grid-template-columns: 1fr; } }
    canvas.plot { width: 100%; height: auto; background: var(--panel); border-radius: 6px; border: 1px solid var(--border); }
    .status { font-family: ui-monospace, monospace; font-size: 11px; color: var(--muted); white-space: pre-wrap; max-height: 115px; overflow: auto; background: var(--panel); padding: 8px; border-radius: 6px; border: 1px solid var(--border); margin-top: 8px; }
    .toggles { display: flex; flex-wrap: wrap; gap: 12px; font-size: 12px; color: var(--muted); margin-top: 8px; align-items: center; }
    .toggles label { display: flex; align-items: center; gap: 5px; cursor: pointer; }
  </style>
</head>
<body>
  <div class="wrap">
    <div class="topbar">
      <div>
        <div class="title">RTest HDR 实时调校工作室 · 游戏内 LabPBR 资源 &amp; SDR AgX 对照</div>
        <div id="envBanner" class="sub">正在读取本机显示器、零雾构想 LabPBR 贴图与 RTest 实例配置...</div>
      </div>
      <div class="btns">
        <button data-preset="dp3" class="primary">本机 DP-3 最佳 (2.87×)</button>
        <button data-preset="punchy">AgX Punchy (16×)</button>
        <button data-preset="golden">AgX Golden</button>
        <button data-preset="base">AgX Base</button>
        <button id="deployBtn" class="deploy">编译着色器并部署到 RTest</button>
      </div>
    </div>

    <div class="grid">
      <div class="card">
        <div class="sec-title"><span>HDR 曲线与游戏后处理参数</span><span id="gamutCap" style="font-size:11px;color:var(--accent2)"></span></div>
        <div id="sliders"></div>
        <div class="sec-title" style="margin-top:10px"><span>部署日志</span></div>
        <div id="deployLog" class="status">左侧为游戏内 SDR AgX 曲线参考（agx），右侧为 HDR Rec.2020 AgX 实时效果。拖动分屏对比，可调出与 SDR 一致风格且吃满广色域的曲线。</div>
      </div>

      <div>
        <div class="card">
          <div class="sec-title">
            <span>实时对照预览</span>
            <div class="btns">
              <select id="viewMode">
                <option value="pbr">场景 1：零雾构想 LabPBR 方块阵 (SDR AgX vs HDR AgX)</option>
                <option value="screenshot">场景 2：游戏内真实截图对照 (原图 SDR vs 扩展 HDR)</option>
              </select>
              <select id="shotSelect" style="display:none"></select>
            </div>
          </div>
          <div class="canvas-box">
            <canvas id="previewCanvas" width="960" height="450"></canvas>
            <div class="hud">
              <div class="badge" id="leftBadge">左：SDR AgX 原生风格参考 (0..1)</div>
              <div class="badge" id="rightBadge">右：HDR Rec.2020 AgX (DP-3 1436 nit)</div>
            </div>
          </div>
          <div class="toggles">
            <label><input id="splitToggle" type="checkbox" checked /> 分屏对照（左 SDR / 右 HDR）</label>
            <label><input id="gamutMask" type="checkbox" /> 标出超出 sRGB 的广色域像素</label>
            <label><input id="animateSun" type="checkbox" checked /> 动态日光方向</label>
            <label>分屏位置 <input id="splitPos" type="range" min="0.05" max="0.95" step="0.01" value="0.50" style="width:130px" /></label>
          </div>
        </div>

        <div class="charts">
          <div class="card">
            <div class="sec-title"><span>亮度响应曲线 (蓝=HDR AgX · 橙=SDR AgX)</span><span id="headroomLabel" style="font-size:11px;color:var(--accent2)"></span></div>
            <canvas id="curveCanvas" class="plot" width="460" height="220"></canvas>
          </div>
          <div class="card">
            <div class="sec-title"><span>CIE 1931 xy 色域 (BT.2020 / DP-3 / BT.709)</span><span style="font-size:11px;color:var(--muted)">中灰全色域 + 高光向白</span></div>
            <canvas id="gamutCanvas" class="plot" width="460" height="220"></canvas>
          </div>
        </div>
      </div>
    </div>
  </div>

  <script>
    const REC2020_LUMA = [0.2627, 0.6780, 0.0593];
    let envData = null;
    const state = {
      insetMix: 0.16, hdrPeak: 2.87, shoulderStart: 0.85, exponent: 1.20, sat: 1.28,
      exposureEV: -1.04, saturation: 0.88, bloomIntensity: 1.53, colorTemperature: 6500,
      gamma: 1.0, agxLook: 2, agxMinEV: -9.05, agxMaxEV: 7.51
    };

    const SLIDERS = [
      { key: 'insetMix', label: 'Inset 内收 (高光向白)', min: 0.0, max: 0.35, step: 0.01, fmt: v => v.toFixed(2) },
      { key: 'hdrPeak', label: 'HDR 峰值上限 (×参考白)', min: 1.5, max: 32.0, step: 0.05, fmt: v => v.toFixed(2) + '×' },
      { key: 'shoulderStart', label: '高光肩部起点', min: 0.5, max: 2.0, step: 0.05, fmt: v => v.toFixed(2) },
      { key: 'exponent', label: 'AgX 对比度 (Exponent)', min: 0.5, max: 1.8, step: 0.01, fmt: v => v.toFixed(2) },
      { key: 'sat', label: 'AgX Rec.2020 饱和度', min: 0.5, max: 1.8, step: 0.01, fmt: v => v.toFixed(2) },
      { key: 'exposureEV', label: '游戏曝光 EV (rtest-client)', min: -4.0, max: 2.0, step: 0.05, fmt: v => v.toFixed(2) },
      { key: 'saturation', label: '后处理饱和度 (rtest-client)', min: 0.0, max: 2.0, step: 0.02, fmt: v => v.toFixed(2) },
      { key: 'bloomIntensity', label: 'Bloom 强度 (rtest-client)', min: 0.0, max: 4.0, step: 0.05, fmt: v => v.toFixed(2) },
      { key: 'colorTemperature', label: '色温 K (rtest-client)', min: 2500, max: 12000, step: 100, fmt: v => Math.round(v) + 'K' },
      { key: 'gamma', label: '输出 Gamma', min: 0.6, max: 1.4, step: 0.02, fmt: v => v.toFixed(2) },
    ];

    const PRESETS = {
      dp3:    { insetMix: 0.16, hdrPeak: 2.87, shoulderStart: 0.85, exponent: 1.20, sat: 1.28, agxLook: 2 },
      punchy: { insetMix: 0.16, hdrPeak: 16.0, shoulderStart: 1.00, exponent: 1.25, sat: 1.28, agxLook: 2 },
      golden: { insetMix: 0.16, hdrPeak: 2.87, shoulderStart: 0.85, exponent: 0.88, sat: 0.85, agxLook: 1 },
      base:   { insetMix: 0.16, hdrPeak: 2.87, shoulderStart: 0.85, exponent: 1.00, sat: 1.00, agxLook: 0 },
    };

    function buildSliders() {
      const box = document.getElementById('sliders');
      box.innerHTML = '';
      for (const s of SLIDERS) {
        const row = document.createElement('div');
        row.className = 'slider-row';
        row.innerHTML = `<div class="slider-head"><span>${s.label}</span><span id="v_${s.key}">${s.fmt(state[s.key])}</span></div>
          <input id="i_${s.key}" type="range" min="${s.min}" max="${s.max}" step="${s.step}" value="${state[s.key]}" />`;
        box.appendChild(row);
        row.querySelector('input').addEventListener('input', e => {
          state[s.key] = parseFloat(e.target.value);
          document.getElementById('v_' + s.key).textContent = s.fmt(state[s.key]);
          drawCharts();
        });
      }
    }

    function syncSliders() {
      for (const s of SLIDERS) {
        const el = document.getElementById('i_' + s.key);
        if (el) el.value = state[s.key];
        const vl = document.getElementById('v_' + s.key);
        if (vl) vl.textContent = s.fmt(state[s.key]);
      }
    }

    const canvas = document.getElementById('previewCanvas');
    const gl = canvas.getContext('webgl2', { antialias: false, powerPreference: 'high-performance' });
    let wideCanvasMode = 'sRGB';
    try {
      if (gl && 'drawingBufferColorSpace' in gl) {
        gl.drawingBufferColorSpace = 'display-p3';
        wideCanvasMode = gl.drawingBufferColorSpace;
      }
    } catch (_) {}
    document.getElementById('gamutCap').textContent = `Canvas: ${wideCanvasMode}`;

    const BLOCK_NAMES = ['gold_block', 'emerald_block', 'diamond_block', 'redstone_block', 'glowstone', 'stone_bricks', 'moss_block'];
    let texBaseArr = null, texNormArr = null, texSpecArr = null, texShot = null;

    function loadImg(url) {
      return new Promise((resolve, reject) => {
        const img = new Image();
        img.onload = () => resolve(img);
        img.onerror = reject;
        img.src = url;
      });
    }

    async function loadBlockArrays() {
      if (!gl) return;
      const size = 128;
      const tmp = document.createElement('canvas');
      tmp.width = size; tmp.height = size;
      const ctx = tmp.getContext('2d');

      const makeArray = async (suffix, fallbackRgba) => {
        const tex = gl.createTexture();
        gl.bindTexture(gl.TEXTURE_2D_ARRAY, tex);
        gl.texImage3D(gl.TEXTURE_2D_ARRAY, 0, gl.RGBA8, size, size, BLOCK_NAMES.length, 0, gl.RGBA, gl.UNSIGNED_BYTE, null);
        for (let i = 0; i < BLOCK_NAMES.length; i++) {
          ctx.clearRect(0, 0, size, size);
          try {
            const img = await loadImg(`/api/tex/${BLOCK_NAMES[i]}${suffix}.png`);
            ctx.imageSmoothingEnabled = false;
            ctx.drawImage(img, 0, 0, size, size);
          } catch (_) {
            ctx.fillStyle = fallbackRgba;
            ctx.fillRect(0, 0, size, size);
          }
          gl.texSubImage3D(gl.TEXTURE_2D_ARRAY, 0, 0, 0, i, size, size, 1, gl.RGBA, gl.UNSIGNED_BYTE, tmp);
        }
        gl.texParameteri(gl.TEXTURE_2D_ARRAY, gl.TEXTURE_MIN_FILTER, gl.NEAREST_MIPMAP_LINEAR);
        gl.texParameteri(gl.TEXTURE_2D_ARRAY, gl.TEXTURE_MAG_FILTER, gl.NEAREST);
        gl.generateMipmap(gl.TEXTURE_2D_ARRAY);
        return tex;
      };

      texBaseArr = await makeArray('', '#888888');
      texNormArr = await makeArray('_n', 'rgb(128,128,255)');
      texSpecArr = await makeArray('_s', 'rgba(20,0,0,0)');
    }

    async function loadScreenshot(name) {
      if (!gl || !name) return;
      const img = await loadImg('/api/screenshot/' + encodeURIComponent(name));
      if (!texShot) texShot = gl.createTexture();
      gl.bindTexture(gl.TEXTURE_2D, texShot);
      gl.pixelStorei(gl.UNPACK_FLIP_Y_WEBGL, true);
      gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA8, gl.RGBA, gl.UNSIGNED_BYTE, img);
      gl.pixelStorei(gl.UNPACK_FLIP_Y_WEBGL, false);
      gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MIN_FILTER, gl.LINEAR);
      gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MAG_FILTER, gl.LINEAR);
      gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_S, gl.CLAMP_TO_EDGE);
      gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_T, gl.CLAMP_TO_EDGE);
    }

    const VS = `#version 300 es
      out vec2 vUv;
      void main() {
        vec2 p = vec2((gl_VertexID << 1) & 2, gl_VertexID & 2);
        vUv = p;
        gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
      }`;

    const FS = `#version 300 es
      precision highp float;
      precision highp sampler2DArray;
      in vec2 vUv;
      out vec4 fragColor;
      uniform sampler2DArray uBaseTex, uNormTex, uSpecTex;
      uniform sampler2D uShotTex;
      uniform float uTime, uExposureEV, uSat, uBloom, uTemp, uGamma, uInset, uPeak, uShoulder, uExp, uAgxSat, uSplitPos, uMinEV, uMaxEV;
      uniform int uSplit, uGamutMask, uLook, uMode;

      const vec3 REC2020_LUMA = vec3(0.2627, 0.6780, 0.0593);
      const vec3 BT709_LUMA = vec3(0.2126, 0.7152, 0.0722);

      vec3 bt709(vec3 x) {
        return mat3(1.660491, -0.1245505, -0.0181508, -0.5876411, 1.1328999, -0.1005789, -0.0728499, -0.0083494, 1.1187297) * x;
      }
      vec3 rec2020(vec3 x) {
        return mat3(0.627404, 0.069097, 0.016391, 0.329283, 0.919540, 0.088013, 0.043313, 0.011362, 0.895595) * x;
      }
      vec3 decodeSrgb(vec3 c) {
        return mix(pow((max(c, vec3(0.0)) + 0.055) / 1.055, vec3(2.4)), c / 12.92, lessThanEqual(c, vec3(0.04045)));
      }
      vec3 encodeSrgb(vec3 x) {
        return mix(1.055 * pow(max(x, vec3(0.0)), vec3(1.0 / 2.4)) - 0.055, 12.92 * x, lessThanEqual(x, vec3(0.0031308)));
      }
      vec3 temperature(float k) {
        float t = k / 100.0;
        vec3 x = t <= 66.0
          ? vec3(1.0, clamp(0.39008158 * log(t) - 0.63184144, 0.0, 1.0), t <= 19.0 ? 0.0 : clamp(0.54320679 * log(t - 10.0) - 1.196254, 0.0, 1.0))
          : vec3(clamp(1.29293619 * pow(t - 60.0, -0.13320476), 0.0, 1.0), clamp(1.12989086 * pow(t - 60.0, -0.07551485), 0.0, 1.0), 1.0);
        return pow(x, vec3(2.2));
      }

      // Exact SDR AgX from post_processing.comp
      vec3 agxSdr(vec3 x) {
        mat3 inset = mat3(0.84247906, 0.04232824, 0.04237565, 0.0784336, 0.87846864, 0.0784336, 0.07922375, 0.07916613, 0.87914297);
        mat3 outset = mat3(1.196879, -0.05289685, -0.05297164, -0.09802088, 1.15190313, -0.09804345, -0.09902974, -0.09896118, 1.15107367);
        vec3 v = clamp((log2(max(inset * (x * 7.0), vec3(1e-10))) - uMinEV) / (uMaxEV - uMinEV), 0.0, 1.0);
        v = ((((15.5 * v - 40.14) * v + 31.96) * v - 6.868) * v + 0.4298) * v * v + 0.1191 * v - 0.00232;
        if (uLook > 0) {
          if (uLook == 1) v *= vec3(1.0, 0.9, 0.5);
          float e = uLook == 1 ? 0.8 : 1.35;
          float s = uLook == 1 ? 0.8 : 1.4;
          v = pow(max(v, vec3(0.0)), vec3(e));
          v = mix(vec3(dot(v, BT709_LUMA)), v, s);
        }
        return pow(max(outset * v, vec3(0.0)), vec3(2.2));
      }

      // HDR Rec.2020 AgX
      vec3 agxHdrRec2020(vec3 x) {
        vec3 v = max(mix(x, vec3(dot(x, REC2020_LUMA)), uInset), vec3(0.0));
        vec3 head = max(v - uShoulder, vec3(0.0));
        float span = max(0.1, uPeak - uShoulder);
        vec3 shoulder = uShoulder + span * head / (span + head);
        v = mix(v, shoulder, step(vec3(uShoulder), v));
        if (uLook > 0) {
          bool golden = uLook == 1;
          if (golden) v *= vec3(1.0, 0.85, 0.42);
          float e = golden ? 0.88 : uExp;
          float s = golden ? 0.85 : uAgxSat;
          v = pow(clamp(v, vec3(0.0), vec3(1.0)), vec3(e)) + max(v - 1.0, vec3(0.0));
          v = max(mix(vec3(dot(v, REC2020_LUMA)), v, s), vec3(0.0));
        }
        v = (v - uInset * vec3(dot(v, REC2020_LUMA))) / (1.0 - uInset);
        return max(v, vec3(0.0));
      }

      vec3 evalSky(vec3 rd, vec3 sunDir) {
        float mu = max(dot(rd, sunDir), 0.0);
        vec3 sky = mix(vec3(0.18, 0.48, 1.25), vec3(0.04, 0.18, 0.85), clamp(rd.y * 1.4, 0.0, 1.0));
        sky += vec3(1.1, 0.55, 0.18) * pow(1.0 - clamp(rd.y, 0.0, 1.0), 3.0) * 0.65;
        sky += vec3(18.0, 14.5, 9.5) * pow(mu, 96.0) + vec3(2.2, 1.3, 0.5) * pow(mu, 8.0);
        return sky;
      }

      vec3 pbrShade(vec3 n, vec3 v, vec3 l, vec3 albedo, float roughness, float metallic, vec3 F0, vec3 emissive) {
        vec3 h = normalize(v + l);
        float ndl = max(dot(n, l), 0.0), ndv = max(dot(n, v), 0.001), ndh = max(dot(n, h), 0.0), vdh = max(dot(v, h), 0.0);
        float a = max(0.04, roughness * roughness), a2 = a * a;
        float denom = ndh * ndh * (a2 - 1.0) + 1.0;
        float D = a2 / (3.14159265 * denom * denom);
        vec3 F = F0 + (1.0 - F0) * pow(1.0 - vdh, 5.0);
        float k = (roughness + 1.0); k = (k * k) / 8.0;
        float G = (ndv / (ndv * (1.0 - k) + k)) * (ndl / (ndl * (1.0 - k) + k));
        vec3 spec = (D * G * F) / max(4.0 * ndv * ndl, 0.001);
        vec3 kd = (1.0 - F) * (1.0 - metallic);
        vec3 sunCol = vec3(4.8, 4.1, 3.1);
        vec3 envRefl = evalSky(reflect(-v, n), l) * mix(1.0, 0.2, roughness);
        vec3 envDiff = evalSky(normalize(vec3(n.x, max(n.y, 0.15), n.z)), l) * 0.22;
        return emissive + (kd * albedo / 3.14159265 + spec) * sunCol * ndl + kd * albedo * envDiff + F * envRefl * (1.0 - roughness * 0.6);
      }

      vec2 boxHit(vec3 ro, vec3 rd, vec3 bmin, vec3 bmax, out vec3 normal, out vec2 uv) {
        vec3 inv = 1.0 / rd;
        vec3 t0 = (bmin - ro) * inv, t1 = (bmax - ro) * inv;
        vec3 tmin = min(t0, t1), tmax = max(t0, t1);
        float tn = max(max(tmin.x, tmin.y), tmin.z);
        float tf = min(min(tmax.x, tmax.y), tmax.z);
        if (tn > tf || tf < 0.0) return vec2(-1.0);
        vec3 hit = ro + rd * tn;
        vec3 rel = (hit - (bmin + bmax) * 0.5) / ((bmax - bmin) * 0.5);
        vec3 ar = abs(rel);
        if (ar.x > ar.y && ar.x > ar.z) { normal = vec3(sign(rel.x), 0.0, 0.0); uv = hit.zy - floor(hit.zy); }
        else if (ar.y > ar.z) { normal = vec3(0.0, sign(rel.y), 0.0); uv = hit.xz - floor(hit.xz); }
        else { normal = vec3(0.0, 0.0, sign(rel.z)); uv = hit.xy - floor(hit.xy); }
        return vec2(tn, tf);
      }

      vec3 sampleLabPbrCube(int layer, vec2 uv, vec3 geomN, vec3 rd, vec3 sunDir) {
        vec3 base = rec2020(decodeSrgb(texture(uBaseTex, vec3(uv, float(layer))).rgb));
        vec4 ntex = texture(uNormTex, vec3(uv, float(layer)));
        vec4 stex = texture(uSpecTex, vec3(uv, float(layer)));
        // LabPBR: R = perceptual smoothness, G = F0/metal (>=230/255 is metal), A = emissive
        float rough = pow(1.0 - stex.r, 2.0);
        bool isMetal = stex.g >= (229.5 / 255.0);
        float metallic = isMetal ? 1.0 : 0.0;
        vec3 F0 = isMetal ? base : vec3(max(0.04, stex.g));
        float em = stex.a < 0.99 ? stex.a * 12.0 : 0.0;
        if (layer == 4) em = max(em, 6.0); // Glowstone fallback

        vec2 nxy = ntex.xy * 2.0 - 1.0;
        float nz = sqrt(max(0.0, 1.0 - dot(nxy, nxy)));
        vec3 up = abs(geomN.y) < 0.99 ? vec3(0.0, 1.0, 0.0) : vec3(0.0, 0.0, 1.0);
        vec3 tang = normalize(cross(up, geomN));
        vec3 bitang = cross(geomN, tang);
        vec3 n = normalize(tang * nxy.x + bitang * nxy.y + geomN * nz);
        return pbrShade(n, -rd, sunDir, base, rough, metallic, F0, base * em);
      }

      vec3 sceneRec2020(vec2 uv) {
        vec3 ro = vec3(0.0, 2.0, -4.8);
        vec3 rd = normalize(vec3((uv - 0.5) * vec2(2.1, 1.0), 1.35));
        float sunAngle = 0.30 + 0.12 * sin(uTime * 0.4);
        vec3 sunDir = normalize(vec3(0.55 * cos(uTime * 0.25), sunAngle, 0.78));
        vec3 col = evalSky(rd, sunDir);
        float bestT = 1e9;

        if (rd.y < -0.001) {
          float t = -ro.y / rd.y;
          vec3 p = ro + rd * t;
          if (t < 70.0) {
            bestT = t;
            vec2 guv = fract(p.xz);
            if (abs(p.x) < 1.35) {
              vec3 wn = normalize(vec3(sin(p.z * 4.0 + uTime * 2.0) * 0.035, 1.0, cos(p.x * 5.0 + uTime) * 0.02));
              col = pbrShade(wn, -rd, sunDir, vec3(0.02, 0.18, 0.42), 0.05, 0.0, vec3(0.02), vec3(0.0));
            } else {
              int glayer = mod(floor(p.x) + floor(p.z), 2.0) > 0.5 ? 6 : 5; // moss_block / stone_bricks
              col = sampleLabPbrCube(glayer, guv, vec3(0.0, 1.0, 0.0), rd, sunDir);
            }
          }
        }

        // 5 Textured Minecraft LabPBR Cubes: Gold, Emerald, Diamond, Redstone, Glowstone
        vec3 pos[5] = vec3[5](
          vec3(-3.0, 0.5, 0.2), vec3(-1.5, 0.5, 0.9), vec3(0.0, 0.5, 1.6), vec3(1.5, 0.5, 0.9), vec3(3.0, 0.5, 0.2)
        );
        int layers[5] = int[5](0, 1, 2, 3, 4);
        for (int i = 0; i < 5; i++) {
          vec3 n; vec2 buv;
          vec2 hit = boxHit(ro, rd, pos[i] - 0.5, pos[i] + 0.5, n, buv);
          if (hit.x > 0.0 && hit.x < bestT) {
            bestT = hit.x;
            col = sampleLabPbrCube(layers[i], buv, n, rd, sunDir);
          }
        }
        return col;
      }

      void main() {
        vec3 preview;
        bool outOfSrgb = false;

        if (uMode == 1) {
          // Real screenshot comparison: Left = original SDR screenshot, Right = inverse-tonemapped HDR AgX Rec.2020
          vec3 srgb = texture(uShotTex, vUv).rgb;
          bool isLeft = uSplit == 1 && vUv.x < uSplitPos;
          if (isLeft) {
            preview = srgb;
          } else {
            vec3 lin709 = decodeSrgb(srgb);
            float l = max(dot(lin709, BT709_LUMA), 1e-5);
            vec3 inv = lin709 / max(1.0 - 0.72 * l, 0.14);
            vec3 c2020 = max(rec2020(inv), vec3(0.0)) * exp2(uExposureEV + 1.0);
            c2020 = max(mix(vec3(dot(c2020, REC2020_LUMA)), c2020, uSat), vec3(0.0)) * max(rec2020(temperature(uTemp)), vec3(0.0));
            vec3 hdr2020 = agxHdrRec2020(c2020);
            if (abs(uGamma - 1.0) > 1e-4) hdr2020 = pow(max(hdr2020, vec3(0.0)), vec3(1.0 / uGamma));
            vec3 bt = bt709(hdr2020);
            outOfSrgb = bt.r < -0.001 || bt.g < -0.001 || bt.b < -0.001;
            float m = max(1.0, max(bt.r, max(bt.g, bt.b)));
            preview = encodeSrgb(max(bt / (m > 1.0 ? m / (1.0 + 0.22 * log2(m)) : 1.0), vec3(0.0)));
          }
        } else {
          vec3 raw = sceneRec2020(vUv);
          vec3 bloom = (sceneRec2020(vUv + vec2(0.012, 0.0)) + sceneRec2020(vUv - vec2(0.012, 0.0))
                      + sceneRec2020(vUv + vec2(0.0, 0.02)) + sceneRec2020(vUv - vec2(0.0, 0.02))) * 0.25;
          vec3 scene = raw + max(bloom - 1.0, vec3(0.0)) * 0.10 * uBloom;
          float gain = exp2(uExposureEV);
          bool isLeft = uSplit == 1 && vUv.x < uSplitPos;

          if (isLeft) {
            vec3 c709 = max(bt709(scene), vec3(0.0)) * gain;
            c709 = mix(vec3(dot(c709, BT709_LUMA)), c709, uSat) * temperature(uTemp);
            preview = pow(clamp(encodeSrgb(agxSdr(c709)), 0.0, 1.0), vec3(1.0 / uGamma));
          } else {
            vec3 c2020 = max(scene, vec3(0.0)) * gain * 2.2;
            c2020 = max(mix(vec3(dot(c2020, REC2020_LUMA)), c2020, uSat), vec3(0.0)) * max(rec2020(temperature(uTemp)), vec3(0.0));
            vec3 out2020 = agxHdrRec2020(c2020);
            if (abs(uGamma - 1.0) > 1e-4) out2020 = pow(max(out2020, vec3(0.0)), vec3(1.0 / uGamma));
            vec3 bt = bt709(out2020);
            outOfSrgb = bt.r < -0.001 || bt.g < -0.001 || bt.b < -0.001;
            float m = max(1.0, max(bt.r, max(bt.g, bt.b)));
            preview = encodeSrgb(max(bt / (m > 1.0 ? m / (1.0 + 0.22 * log2(m)) : 1.0), vec3(0.0)));
          }
        }

        if (uGamutMask == 1 && outOfSrgb) {
          float grid = step(0.5, fract((gl_FragCoord.x + gl_FragCoord.y) * 0.12));
          preview = mix(preview, vec3(1.0, 0.1, 0.85), 0.55 * grid);
        }
        if (uSplit == 1 && abs(vUv.x - uSplitPos) < 0.0018) preview = vec3(1.0);
        fragColor = vec4(preview, 1.0);
      }`;

    function compile(type, src) {
      const s = gl.createShader(type);
      gl.shaderSource(s, src);
      gl.compileShader(s);
      return s;
    }
    let prog = null, vao = null;
    if (gl) {
      prog = gl.createProgram();
      gl.attachShader(prog, compile(gl.VERTEX_SHADER, VS));
      gl.attachShader(prog, compile(gl.FRAGMENT_SHADER, FS));
      gl.linkProgram(prog);
      vao = gl.createVertexArray();
    }

    let t0 = performance.now();
    function tick(now) {
      if (gl && prog && texBaseArr) {
        gl.viewport(0, 0, canvas.width, canvas.height);
        gl.useProgram(prog);
        gl.bindVertexArray(vao);
        gl.activeTexture(gl.TEXTURE0); gl.bindTexture(gl.TEXTURE_2D_ARRAY, texBaseArr);
        gl.activeTexture(gl.TEXTURE1); gl.bindTexture(gl.TEXTURE_2D_ARRAY, texNormArr);
        gl.activeTexture(gl.TEXTURE2); gl.bindTexture(gl.TEXTURE_2D_ARRAY, texSpecArr);
        if (texShot) { gl.activeTexture(gl.TEXTURE3); gl.bindTexture(gl.TEXTURE_2D, texShot); }
        gl.uniform1i(gl.getUniformLocation(prog, 'uBaseTex'), 0);
        gl.uniform1i(gl.getUniformLocation(prog, 'uNormTex'), 1);
        gl.uniform1i(gl.getUniformLocation(prog, 'uSpecTex'), 2);
        gl.uniform1i(gl.getUniformLocation(prog, 'uShotTex'), 3);

        const anim = document.getElementById('animateSun').checked;
        gl.uniform1f(gl.getUniformLocation(prog, 'uTime'), anim ? (now - t0) * 0.001 : 0.0);
        gl.uniform1f(gl.getUniformLocation(prog, 'uExposureEV'), state.exposureEV);
        gl.uniform1f(gl.getUniformLocation(prog, 'uSat'), state.saturation);
        gl.uniform1f(gl.getUniformLocation(prog, 'uBloom'), state.bloomIntensity);
        gl.uniform1f(gl.getUniformLocation(prog, 'uTemp'), state.colorTemperature);
        gl.uniform1f(gl.getUniformLocation(prog, 'uGamma'), state.gamma);
        gl.uniform1f(gl.getUniformLocation(prog, 'uInset'), state.insetMix);
        gl.uniform1f(gl.getUniformLocation(prog, 'uPeak'), state.hdrPeak);
        gl.uniform1f(gl.getUniformLocation(prog, 'uShoulder'), state.shoulderStart);
        gl.uniform1f(gl.getUniformLocation(prog, 'uExp'), state.exponent);
        gl.uniform1f(gl.getUniformLocation(prog, 'uAgxSat'), state.sat);
        gl.uniform1f(gl.getUniformLocation(prog, 'uMinEV'), state.agxMinEV);
        gl.uniform1f(gl.getUniformLocation(prog, 'uMaxEV'), state.agxMaxEV);
        gl.uniform1f(gl.getUniformLocation(prog, 'uSplitPos'), parseFloat(document.getElementById('splitPos').value));
        gl.uniform1i(gl.getUniformLocation(prog, 'uSplit'), document.getElementById('splitToggle').checked ? 1 : 0);
        gl.uniform1i(gl.getUniformLocation(prog, 'uGamutMask'), document.getElementById('gamutMask').checked ? 1 : 0);
        gl.uniform1i(gl.getUniformLocation(prog, 'uLook'), state.agxLook);
        gl.uniform1i(gl.getUniformLocation(prog, 'uMode'), document.getElementById('viewMode').value === 'screenshot' ? 1 : 0);
        gl.drawArrays(gl.TRIANGLES, 0, 3);
      }
      requestAnimationFrame(tick);
    }

    function dotLuma(c) { return c[0] * REC2020_LUMA[0] + c[1] * REC2020_LUMA[1] + c[2] * REC2020_LUMA[2]; }
    function evalHdrCpu(x) {
      const L0 = dotLuma(x);
      let v = x.map(ch => Math.max(0, ch + state.insetMix * (L0 - ch)));
      const s = state.shoulderStart, span = Math.max(0.1, state.hdrPeak - s);
      v = v.map(ch => ch <= s ? ch : s + span * (ch - s) / (span + ch - s));
      if (state.agxLook > 0) {
        const e = state.agxLook === 1 ? 0.88 : state.exponent;
        const sat = state.agxLook === 1 ? 0.85 : state.sat;
        v = v.map(ch => Math.pow(Math.min(Math.max(ch, 0), 1), e) + Math.max(ch - 1, 0));
        const L1 = dotLuma(v);
        v = v.map(ch => Math.max(0, L1 + sat * (ch - L1)));
      }
      const L2 = dotLuma(v);
      return v.map(ch => Math.max(0, (ch - state.insetMix * L2) / (1 - state.insetMix)));
    }
    function evalSdrCpu(x) {
      const v = Math.min(1, Math.max(0, (Math.log2(Math.max(x * 7, 1e-10)) - state.agxMinEV) / (state.agxMaxEV - state.agxMinEV)));
      const y = ((((15.5 * v - 40.14) * v + 31.96) * v - 6.868) * v + 0.4298) * v * v + 0.1191 * v - 0.00232;
      return Math.pow(Math.max(0, y), 2.2);
    }

    function drawCharts() {
      const c1 = document.getElementById('curveCanvas').getContext('2d');
      const W = 460, H = 220, pad = { l: 42, r: 12, t: 12, b: 26 };
      c1.clearRect(0, 0, W, H);
      const pw = W - pad.l - pad.r, ph = H - pad.t - pad.b;
      const hw = envData ? envData.display.peakNits / envData.display.sdrNits : 2.87;
      const maxOut = Math.max(4, state.hdrPeak * 1.15, hw * 1.15);
      const mx = ev => pad.l + ((ev + 6) / 12) * pw;
      const my = y => pad.t + ph - (Math.log2(Math.max(y, 1 / 64)) + 6) / (Math.log2(maxOut) + 6) * ph;
      c1.strokeStyle = '#243044'; c1.font = '11px monospace'; c1.fillStyle = '#8fa1bc';
      for (let ev = -6; ev <= 6; ev += 2) { c1.beginPath(); c1.moveTo(mx(ev), pad.t); c1.lineTo(mx(ev), pad.t + ph); c1.stroke(); c1.fillText(ev + 'EV', mx(ev) - 10, H - 8); }
      for (const yv of [0.18, 1, 2.87, 8, 16]) { if (yv <= maxOut) { c1.beginPath(); c1.moveTo(pad.l, my(yv)); c1.lineTo(pad.l + pw, my(yv)); c1.stroke(); c1.fillText(yv + 'x', 4, my(yv) + 4); } }
      c1.save(); c1.setLineDash([4, 4]); c1.strokeStyle = '#34d399'; c1.beginPath(); c1.moveTo(pad.l, my(hw)); c1.lineTo(pad.l + pw, my(hw)); c1.stroke(); c1.restore();
      c1.strokeStyle = '#f59e0b'; c1.lineWidth = 1.6; c1.beginPath();
      for (let i = 0; i <= 120; i++) {
        const ev = -6 + (i / 120) * 12, y = my(evalSdrCpu(Math.pow(2, ev)));
        if (i === 0) c1.moveTo(mx(ev), y); else c1.lineTo(mx(ev), y);
      }
      c1.stroke();
      c1.strokeStyle = '#38bdf8'; c1.lineWidth = 2.4; c1.beginPath();
      for (let i = 0; i <= 120; i++) {
        const ev = -6 + (i / 120) * 12, v = Math.pow(2, ev), y = my(evalHdrCpu([v, v, v])[0]);
        if (i === 0) c1.moveTo(mx(ev), y); else c1.lineTo(mx(ev), y);
      }
      c1.stroke();

      const c2 = document.getElementById('gamutCanvas').getContext('2d');
      c2.clearRect(0, 0, W, H);
      const sc = Math.min(W - 40, H - 36) / 0.85;
      const gx = x => 55 + x * sc, gy = y => H - 20 - y * sc;
      const drawTri = (pts, color, dash) => {
        c2.save(); if (dash) c2.setLineDash(dash); c2.strokeStyle = color; c2.lineWidth = 1.8; c2.beginPath();
        pts.forEach((p, i) => i ? c2.lineTo(gx(p[0]), gy(p[1])) : c2.moveTo(gx(p[0]), gy(p[1])));
        c2.closePath(); c2.stroke(); c2.restore();
      };
      drawTri([[0.708, 0.292], [0.170, 0.797], [0.131, 0.046]], '#38bdf8');
      const ed = envData ? envData.display.edid : { R: [0.6855, 0.3057], G: [0.2295, 0.6777], B: [0.1504, 0.0371] };
      drawTri([ed.R, ed.G, ed.B], '#34d399');
      drawTri([[0.64, 0.33], [0.30, 0.60], [0.15, 0.06]], '#f59e0b', [4, 4]);
      c2.font = '11px monospace';
      c2.fillStyle = '#38bdf8'; c2.fillText('BT.2020', W - 110, 22);
      c2.fillStyle = '#34d399'; c2.fillText('DP-3 原生', W - 110, 38);
      c2.fillStyle = '#f59e0b'; c2.fillText('BT.709', W - 110, 54);
    }

    async function init() {
      const res = await fetch('/api/state');
      envData = await res.json();
      const cfg = envData.config, sh = envData.shader, disp = envData.display;
      Object.assign(state, {
        insetMix: sh.insetMix, hdrPeak: sh.hdrPeak, shoulderStart: sh.shoulderStart, exponent: sh.exponent, sat: sh.sat,
        exposureEV: cfg.exposureEV, saturation: cfg.saturation, bloomIntensity: cfg.bloomIntensity,
        colorTemperature: cfg.colorTemperature, gamma: cfg.gamma, agxLook: cfg.agxLook,
        agxMinEV: cfg.agxMinEV, agxMaxEV: cfg.agxMaxEV
      });
      PRESETS.dp3.hdrPeak = +(disp.peakNits / disp.sdrNits).toFixed(2);
      document.getElementById('envBanner').textContent =
        `${disp.name} (${disp.mode}) · 峰值 ${disp.peakNits} nits / SDR ${disp.sdrNits} nits (${PRESETS.dp3.hdrPeak}×) · 资源包: 零雾构想 LabPBR · agxLook=${cfg.agxLook}`;
      document.getElementById('headroomLabel').textContent = `${disp.peakNits} nit (${PRESETS.dp3.hdrPeak}×)`;
      const shotSel = document.getElementById('shotSelect');
      shotSel.innerHTML = '';
      (envData.screenshots || []).forEach(name => {
        const opt = document.createElement('option');
        opt.value = name; opt.textContent = name;
        shotSel.appendChild(opt);
      });
      if (envData.screenshots && envData.screenshots.length > 0) {
        await loadScreenshot(envData.screenshots[0]);
      }
      await loadBlockArrays();
      syncSliders();
      drawCharts();
      requestAnimationFrame(tick);
    }

    document.getElementById('viewMode').addEventListener('change', e => {
      const isShot = e.target.value === 'screenshot';
      document.getElementById('shotSelect').style.display = isShot ? 'inline-block' : 'none';
      document.getElementById('leftBadge').textContent = isShot ? '左：游戏内原始截图 (SDR)' : '左：SDR AgX 原生风格参考 (0..1)';
    });
    document.getElementById('shotSelect').addEventListener('change', e => loadScreenshot(e.target.value));
    document.querySelectorAll('[data-preset]').forEach(b => b.addEventListener('click', () => {
      Object.assign(state, PRESETS[b.dataset.preset]);
      syncSliders(); drawCharts();
    }));
    document.getElementById('deployBtn').addEventListener('click', async () => {
      const log = document.getElementById('deployLog');
      log.textContent = '正在写入 post_processing.comp、编译 SPIR-V 并打包部署至 RTest/mods/...';
      const res = await fetch('/api/apply', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(state) });
      const data = await res.json();
      log.textContent = data.ok ? data.log : ('失败:\n' + data.error);
    });

    buildSliders();
    init();
  </script>
</body>
</html>
"""


class Handler(BaseHTTPRequestHandler):
    def do_GET(self):
        if self.path == "/api/state":
            payload = json.dumps({
                "config": read_rtest_config(),
                "shader": read_shader_params(),
                "display": read_display_info(),
                "screenshots": list_screenshots(),
            }).encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)
            return

        if self.path.startswith("/api/tex/"):
            fname = urllib.parse.unquote(self.path[len("/api/tex/"):]).split("?")[0]
            if "/" in fname or ".." in fname or not RESOURCE_PACK_ZIP.exists():
                self.send_error(404)
                return
            member = f"assets/minecraft/textures/block/{fname}"
            try:
                with zipfile.ZipFile(RESOURCE_PACK_ZIP) as z:
                    data = z.read(member)
                self.send_response(200)
                self.send_header("Content-Type", "image/png")
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)
            except KeyError:
                self.send_error(404)
            return

        if self.path.startswith("/api/screenshot/"):
            fname = urllib.parse.unquote(self.path[len("/api/screenshot/"):]).split("?")[0]
            target = (SCREENSHOTS_DIR / fname).resolve()
            if target.parent != SCREENSHOTS_DIR.resolve() or not target.is_file():
                self.send_error(404)
                return
            data = target.read_bytes()
            self.send_response(200)
            self.send_header("Content-Type", "image/png")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)
            return

        body = HTML_PAGE.encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "text/html; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_POST(self):
        if self.path != "/api/apply":
            self.send_error(404)
            return
        length = int(self.headers.get("Content-Length", "0"))
        raw = self.rfile.read(length)
        try:
            params = json.loads(raw.decode("utf-8"))
            log = apply_and_deploy(params)
            payload = json.dumps({"ok": True, "log": log}).encode("utf-8")
            self.send_response(200)
        except Exception as exc:
            payload = json.dumps({"ok": False, "error": str(exc)}).encode("utf-8")
            self.send_response(500)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)

    def log_message(self, format, *args):
        pass


if __name__ == "__main__":
    server = ThreadingHTTPServer(("127.0.0.1", PORT), Handler)
    print(f"HDR Curve Studio listening on http://127.0.0.1:{PORT}/", flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        sys.exit(0)
