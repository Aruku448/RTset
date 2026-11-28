#include <math.h>
#include <omp.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define TEX_SZ 128
#define NUM_TEX 12
#define PI 3.14159265358979323846f

typedef struct { float x, y, z; } vec3;
static inline vec3 v3(float x, float y, float z) { return (vec3){x, y, z}; }
static inline vec3 add(vec3 a, vec3 b) { return v3(a.x + b.x, a.y + b.y, a.z + b.z); }
static inline vec3 sub(vec3 a, vec3 b) { return v3(a.x - b.x, a.y - b.y, a.z - b.z); }
static inline vec3 mul(vec3 a, vec3 b) { return v3(a.x * b.x, a.y * b.y, a.z * b.z); }
static inline vec3 muls(vec3 a, float s) { return v3(a.x * s, a.y * s, a.z * s); }
static inline vec3 divv(vec3 a, vec3 b) { return v3(a.x / fmaxf(b.x, 1e-3f), a.y / fmaxf(b.y, 1e-3f), a.z / fmaxf(b.z, 1e-3f)); }
static inline float dot(vec3 a, vec3 b) { return a.x * b.x + a.y * b.y + a.z * b.z; }
static inline vec3 cross(vec3 a, vec3 b) {
    return v3(a.y * b.z - a.z * b.y, a.z * b.x - a.x * b.z, a.x * b.y - a.y * b.x);
}
static inline float clampf(float x, float lo, float hi) { return x < lo ? lo : (x > hi ? hi : x); }
static inline vec3 vclamp(vec3 a, float lo, float hi) {
    return v3(clampf(a.x, lo, hi), clampf(a.y, lo, hi), clampf(a.z, lo, hi));
}
static inline vec3 norm(vec3 a) {
    float l = sqrtf(dot(a, a));
    return l > 1e-8f ? muls(a, 1.0f / l) : v3(0, 1, 0);
}
static inline vec3 mixv(vec3 a, vec3 b, float t) {
    return add(muls(a, 1.0f - t), muls(b, t));
}

static uint8_t *tex_base;
static uint8_t *tex_norm;
static uint8_t *tex_spec;

static inline uint32_t rng_next(uint32_t *s) {
    uint32_t x = *s;
    x ^= x << 13;
    x ^= x >> 17;
    x ^= x << 5;
    *s = x;
    return x;
}
static inline float rand01(uint32_t *s) {
    return (rng_next(s) >> 8) * (1.0f / 16777216.0f);
}

static inline float srgb_to_lin(float c) {
    return c <= 0.04045f ? c / 12.92f : powf((c + 0.055f) / 1.055f, 2.4f);
}

static inline vec3 rec709_to_rec2020(vec3 c) {
    return v3(
        0.6274039f * c.x + 0.3292830f * c.y + 0.0433131f * c.z,
        0.0690973f * c.x + 0.9195404f * c.y + 0.0113623f * c.z,
        0.0163914f * c.x + 0.0880133f * c.y + 0.8955953f * c.z);
}

static inline vec3 rec2020_to_ap0(vec3 c) {
    return v3(
         0.6790856f * c.x + 0.1577009f * c.y + 0.1632135f * c.z,
         0.0460020f * c.x + 0.8590547f * c.y + 0.0949433f * c.z,
        -0.0005739f * c.x + 0.0284678f * c.y + 0.9721061f * c.z);
}

typedef struct {
    vec3 albedo;
    vec3 normal;
    vec3 f0;
    float roughness;
    float metallic;
    vec3 emissive;
} MatSample;

static MatSample sample_labpbr(int tid, float u, float v, vec3 geom_n, float emit_scale) {
    u = u - floorf(u);
    v = v - floorf(v);
    int ix = clampf(u * TEX_SZ, 0, TEX_SZ - 1);
    int iy = clampf(v * TEX_SZ, 0, TEX_SZ - 1);
    size_t idx = ((size_t)tid * TEX_SZ * TEX_SZ + (size_t)iy * TEX_SZ + ix);

    vec3 srgb = v3(tex_base[idx * 3 + 0] / 255.0f,
                   tex_base[idx * 3 + 1] / 255.0f,
                   tex_base[idx * 3 + 2] / 255.0f);
    vec3 albedo = rec709_to_rec2020(v3(srgb_to_lin(srgb.x), srgb_to_lin(srgb.y), srgb_to_lin(srgb.z)));

    float nx = (tex_norm[idx * 3 + 0] / 255.0f) * 2.0f - 1.0f;
    float ny = (tex_norm[idx * 3 + 1] / 255.0f) * 2.0f - 1.0f;
    float nz = sqrtf(fmaxf(0.0f, 1.0f - nx * nx - ny * ny));
    vec3 up = fabsf(geom_n.y) < 0.99f ? v3(0, 1, 0) : v3(0, 0, 1);
    vec3 tang = norm(cross(up, geom_n));
    vec3 bitang = cross(geom_n, tang);
    vec3 n = norm(add(add(muls(tang, nx), muls(bitang, ny)), muls(geom_n, nz)));

    float smooth = tex_spec[idx * 4 + 0] / 255.0f;
    float rough = clampf((1.0f - smooth) * (1.0f - smooth), 0.04f, 1.0f);
    float f0_byte = tex_spec[idx * 4 + 1] / 255.0f;
    int is_metal = tex_spec[idx * 4 + 1] >= 230;
    vec3 f0 = is_metal ? albedo : v3(fmaxf(0.04f, f0_byte), fmaxf(0.04f, f0_byte), fmaxf(0.04f, f0_byte));
    uint8_t em_b = tex_spec[idx * 4 + 3];
    float em = (em_b < 255 && em_b > 0) ? (em_b / 255.0f) * emit_scale : 0.0f;

    MatSample m;
    m.albedo = albedo;
    m.normal = n;
    m.f0 = f0;
    m.roughness = rough;
    m.metallic = is_metal ? 1.0f : 0.0f;
    m.emissive = muls(albedo, em);
    return m;
}

static vec3 cosine_hemisphere(vec3 n, uint32_t *rng) {
    float r1 = rand01(rng), r2 = rand01(rng);
    float phi = 2.0f * PI * r1;
    float sr2 = sqrtf(r2);
    vec3 up = fabsf(n.y) < 0.99f ? v3(0, 1, 0) : v3(0, 0, 1);
    vec3 t = norm(cross(up, n));
    vec3 b = cross(n, t);
    return norm(add(add(muls(t, cosf(phi) * sr2), muls(b, sinf(phi) * sr2)), muls(n, sqrtf(fmaxf(0.0f, 1.0f - r2)))));
}

static vec3 ggx_sample_h(vec3 n, float rough, uint32_t *rng) {
    float r1 = rand01(rng), r2 = rand01(rng);
    float a = rough * rough;
    float phi = 2.0f * PI * r1;
    float cos_t = sqrtf((1.0f - r2) / (1.0f + (a * a - 1.0f) * r2));
    float sin_t = sqrtf(fmaxf(0.0f, 1.0f - cos_t * cos_t));
    vec3 up = fabsf(n.y) < 0.99f ? v3(0, 1, 0) : v3(0, 0, 1);
    vec3 t = norm(cross(up, n));
    vec3 b = cross(n, t);
    return norm(add(add(muls(t, cosf(phi) * sin_t), muls(b, sinf(phi) * sin_t)), muls(n, cos_t)));
}

static vec3 fresnel_schlick(float cos_t, vec3 f0) {
    float p = powf(clampf(1.0f - cos_t, 0.0f, 1.0f), 5.0f);
    return v3(f0.x + (1.0f - f0.x) * p, f0.y + (1.0f - f0.y) * p, f0.z + (1.0f - f0.z) * p);
}

static vec3 eval_brdf(vec3 n, vec3 v, vec3 l, const MatSample *m) {
    float ndl = fmaxf(dot(n, l), 0.0f);
    float ndv = fmaxf(dot(n, v), 1e-4f);
    if (ndl <= 0.0f) return v3(0, 0, 0);
    vec3 h = norm(add(v, l));
    float ndh = fmaxf(dot(n, h), 0.0f);
    float vdh = fmaxf(dot(v, h), 0.0f);
    float a = m->roughness * m->roughness;
    float a2 = a * a;
    float denom = ndh * ndh * (a2 - 1.0f) + 1.0f;
    float D = a2 / (PI * denom * denom);
    vec3 F = fresnel_schlick(vdh, m->f0);
    float k = (m->roughness + 1.0f);
    k = (k * k) / 8.0f;
    float G = (ndv / (ndv * (1.0f - k) + k)) * (ndl / (ndl * (1.0f - k) + k));
    vec3 spec = muls(F, (D * G) / fmaxf(4.0f * ndv * ndl, 1e-4f));
    vec3 kd = muls(sub(v3(1, 1, 1), F), 1.0f - m->metallic);
    return add(muls(mul(kd, m->albedo), 1.0f / PI), spec);
}

// Edge-preserving À-Trous spatial denoiser (albedo-demodulated, normal+depth+albedo guided)
static void atrous_denoise(int w, int h, vec3 *rad_buf, const vec3 *albedo_buf, const vec3 *norm_buf, const float *depth_buf, const vec3 *emit_buf) {
    size_t n = (size_t)w * h;
    vec3 *irrad = malloc(n * sizeof(vec3));
    vec3 *tmp = malloc(n * sizeof(vec3));
    for (size_t i = 0; i < n; i++) {
        vec3 net = sub(rad_buf[i], emit_buf[i]);
        vec3 alb = vclamp(albedo_buf[i], 0.04f, 1.0f);
        irrad[i] = vclamp(divv(net, alb), 0.0f, 120.0f);
    }

    const float kernel[3] = {1.0f, 2.0f / 3.0f, 1.0f / 6.0f};
    const int steps[4] = {1, 2, 4, 8};
    for (int pass = 0; pass < 4; pass++) {
        int step = steps[pass];
        #pragma omp parallel for schedule(dynamic, 8)
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                size_t ci = (size_t)y * w + x;
                vec3 c_ir = irrad[ci];
                vec3 c_n = norm_buf[ci];
                float c_d = depth_buf[ci];
                vec3 c_a = albedo_buf[ci];
                if (c_d > 500.0f) { tmp[ci] = c_ir; continue; }

                vec3 sum = muls(c_ir, 1.0f);
                float wsum = 1.0f;
                for (int dy = -2; dy <= 2; dy++) {
                    for (int dx = -2; dx <= 2; dx++) {
                        if (dx == 0 && dy == 0) continue;
                        int nx = x + dx * step;
                        int ny = y + dy * step;
                        if (nx < 0 || nx >= w || ny < 0 || ny >= h) continue;
                        size_t ni = (size_t)ny * w + nx;
                        float n_d = depth_buf[ni];
                        if (n_d > 500.0f) continue;

                        float nd = fmaxf(dot(c_n, norm_buf[ni]), 0.0f);
                        float wn = powf(nd, 32.0f);
                        float dd = fabsf(c_d - n_d) / fmaxf(c_d * 0.08f, 0.05f);
                        float wd = expf(-dd * dd);
                        vec3 da = sub(c_a, albedo_buf[ni]);
                        float wa = expf(-dot(da, da) * 40.0f);
                        float wk = kernel[abs(dx)] * kernel[abs(dy)];
                        float wt = wk * wn * wd * wa;
                        sum = add(sum, muls(irrad[ni], wt));
                        wsum += wt;
                    }
                }
                tmp[ci] = muls(sum, 1.0f / wsum);
            }
        }
        memcpy(irrad, tmp, n * sizeof(vec3));
    }

    for (size_t i = 0; i < n; i++) {
        vec3 alb = vclamp(albedo_buf[i], 0.04f, 1.0f);
        rad_buf[i] = add(emit_buf[i], mul(irrad[i], alb));
    }
    free(irrad);
    free(tmp);
}

typedef struct {
    vec3 center;
    vec3 half;
    float cos_y, sin_y;
    int tex_id;
    float emit_scale;
} RotBox;

static int hit_rot_box(vec3 ro, vec3 rd, const RotBox *b, float max_t, float *out_t, vec3 *out_n, float *out_u, float *out_v) {
    vec3 d = sub(ro, b->center);
    vec3 lro = v3(d.x * b->cos_y + d.z * b->sin_y, d.y, -d.x * b->sin_y + d.z * b->cos_y);
    vec3 lrd = v3(rd.x * b->cos_y + rd.z * b->sin_y, rd.y, -rd.x * b->sin_y + rd.z * b->cos_y);

    float tmin = 0.0005f, tmax = max_t;
    int hit_axis = -1;
    float hit_sign = 1.0f;
    float ro_a[3] = {lro.x, lro.y, lro.z};
    float rd_a[3] = {lrd.x, lrd.y, lrd.z};
    float h_a[3] = {b->half.x, b->half.y, b->half.z};

    for (int i = 0; i < 3; i++) {
        if (fabsf(rd_a[i]) < 1e-7f) {
            if (ro_a[i] < -h_a[i] || ro_a[i] > h_a[i]) return 0;
        } else {
            float inv = 1.0f / rd_a[i];
            float t1 = (-h_a[i] - ro_a[i]) * inv;
            float t2 = ( h_a[i] - ro_a[i]) * inv;
            float s = -1.0f;
            if (t1 > t2) { float tmp = t1; t1 = t2; t2 = tmp; s = 1.0f; }
            if (t1 > tmin) { tmin = t1; hit_axis = i; hit_sign = s; }
            if (t2 < tmax) tmax = t2;
            if (tmin > tmax) return 0;
        }
    }
    if (hit_axis < 0) return 0;
    *out_t = tmin;
    vec3 lp = add(lro, muls(lrd, tmin));
    vec3 ln = v3(0, 0, 0);
    if (hit_axis == 0) { ln.x = hit_sign; *out_u = lp.z + b->half.z; *out_v = -lp.y + b->half.y; }
    else if (hit_axis == 1) { ln.y = hit_sign; *out_u = lp.x + b->half.x; *out_v = lp.z + b->half.z; }
    else { ln.z = hit_sign; *out_u = lp.x + b->half.x; *out_v = -lp.y + b->half.y; }
    *out_n = v3(ln.x * b->cos_y - ln.z * b->sin_y, ln.y, ln.x * b->sin_y + ln.z * b->cos_y);
    return 1;
}

static void write_rgbe_hdr(const char *path, int w, int h, const vec3 *ap0) {
    FILE *f = fopen(path, "wb");
    if (!f) { perror("fopen"); exit(1); }
    fprintf(f, "#?RADIANCE\nFORMAT=32-bit_rle_rgbe\n\n-Y %d +X %d\n", h, w);
    uint8_t *row = malloc((size_t)w * 4);
    for (int y = 0; y < h; y++) {
        for (int x = 0; x < w; x++) {
            vec3 c = ap0[(size_t)y * w + x];
            c.x = fmaxf(c.x, 0.0f); c.y = fmaxf(c.y, 0.0f); c.z = fmaxf(c.z, 0.0f);
            float mv = fmaxf(c.x, fmaxf(c.y, c.z));
            if (mv < 1e-32f) {
                row[x * 4 + 0] = row[x * 4 + 1] = row[x * 4 + 2] = row[x * 4 + 3] = 0;
            } else {
                int exp = 0;
                float mant = frexpf(mv, &exp) * 256.0f / mv;
                row[x * 4 + 0] = (uint8_t)clampf(c.x * mant, 0, 255);
                row[x * 4 + 1] = (uint8_t)clampf(c.y * mant, 0, 255);
                row[x * 4 + 2] = (uint8_t)clampf(c.z * mant, 0, 255);
                row[x * 4 + 3] = (uint8_t)clampf(exp + 128, 0, 255);
            }
        }
        fwrite(row, 4, w, f);
    }
    free(row);
    fclose(f);
}

// ==================== SCENE 1: MINECRAFT CORNELL BOX ====================
static void render_cornell_box(const char *out_path, int w, int h, int spp) {
    RotBox boxes[8] = {
        {v3(0, -0.5f, 0), v3(2.5f, 0.5f, 2.5f), 1, 0, 0, 0},
        {v3(0,  5.5f, 0), v3(2.5f, 0.5f, 2.5f), 1, 0, 0, 0},
        {v3(0,  2.5f, 3.0f), v3(2.5f, 2.5f, 0.5f), 1, 0, 3, 0},
        {v3(-3.0f, 2.5f, 0), v3(0.5f, 2.5f, 2.5f), 1, 0, 1, 0},
        {v3( 3.0f, 2.5f, 0), v3(0.5f, 2.5f, 2.5f), 1, 0, 2, 0},
        {v3(0, 4.98f, 0), v3(0.85f, 0.04f, 0.85f), 1, 0, 4, 20.0f},
        {v3(-0.82f, 1.45f, 0.45f), v3(0.72f, 1.45f, 0.72f), cosf(0.314f), sinf(0.314f), 3, 0},
        {v3(0.85f, 0.75f, -0.45f), v3(0.75f, 0.75f, 0.75f), cosf(-0.384f), sinf(-0.384f), 5, 0},
    };
    RotBox emerald = {v3(-0.82f, 3.40f, 0.45f), v3(0.50f, 0.50f, 0.50f), cosf(0.314f), sinf(0.314f), 6, 0};

    size_t n = (size_t)w * h;
    vec3 *rad_buf = malloc(n * sizeof(vec3));
    vec3 *alb_buf = malloc(n * sizeof(vec3));
    vec3 *nrm_buf = malloc(n * sizeof(vec3));
    vec3 *emi_buf = malloc(n * sizeof(vec3));
    float *dep_buf = malloc(n * sizeof(float));
    vec3 ro = v3(0.0f, 2.5f, -7.2f);

    #pragma omp parallel for schedule(dynamic, 8)
    for (int py = 0; py < h; py++) {
        uint32_t rng = (uint32_t)(py * 9781 + 1337);
        for (int px = 0; px < w; px++) {
            size_t pid = (size_t)py * w + px;
            vec3 acc = v3(0, 0, 0);
            alb_buf[pid] = v3(1, 1, 1);
            nrm_buf[pid] = v3(0, 1, 0);
            emi_buf[pid] = v3(0, 0, 0);
            dep_buf[pid] = 1e6f;

            for (int s = 0; s < spp; s++) {
                float u = (px + rand01(&rng)) / w;
                float v = 1.0f - (py + rand01(&rng)) / h;
                float aspect = (float)w / h;
                vec3 rd = norm(v3((u - 0.5f) * aspect * 0.82f, (v - 0.5f) * 0.82f, 1.0f));
                vec3 ray_o = ro, ray_d = rd;
                vec3 thru = v3(1, 1, 1), rad = v3(0, 0, 0);

                for (int bounce = 0; bounce < 4; bounce++) {
                    float best_t = 1e9f;
                    int hit_id = -1;
                    vec3 hit_n = v3(0, 1, 0);
                    float hu = 0, hv = 0;
                    for (int i = 0; i < 8; i++) {
                        float t, uu, vv; vec3 nn;
                        if (hit_rot_box(ray_o, ray_d, &boxes[i], best_t, &t, &nn, &uu, &vv)) {
                            best_t = t; hit_id = i; hit_n = nn; hu = uu; hv = vv;
                        }
                    }
                    {
                        float t, uu, vv; vec3 nn;
                        if (hit_rot_box(ray_o, ray_d, &emerald, best_t, &t, &nn, &uu, &vv)) {
                            best_t = t; hit_id = 8; hit_n = nn; hu = uu; hv = vv;
                        }
                    }
                    if (hit_id < 0) break;

                    vec3 hp = add(ray_o, muls(ray_d, best_t));
                    const RotBox *hb = hit_id < 8 ? &boxes[hit_id] : &emerald;
                    MatSample mat = sample_labpbr(hb->tex_id, hu, hv, hit_n, hb->emit_scale);
                    if (hit_id == 5) {
                        mat.emissive = muls(mat.albedo, 16.0f);
                    }
                    if (bounce == 0) {
                        alb_buf[pid] = mat.albedo;
                        nrm_buf[pid] = hit_n;
                        dep_buf[pid] = best_t;
                        if (hit_id == 5) emi_buf[pid] = mat.emissive;
                    }
                    if (bounce == 0 || hit_id != 5) {
                        rad = add(rad, mul(thru, mat.emissive));
                    }
                    if (hit_id == 5) break;

                    // NEE to ceiling sea_lantern light (brighter HDR light = 22.0)
                    vec3 lp = v3((rand01(&rng) - 0.5f) * 1.66f, 4.93f, (rand01(&rng) - 0.5f) * 1.66f);
                    vec3 to_l = sub(lp, hp);
                    float dist2 = dot(to_l, to_l);
                    float dist = sqrtf(dist2);
                    vec3 ldir = muls(to_l, 1.0f / dist);
                    float ndl = dot(mat.normal, ldir);
                    float lcos = -ldir.y;
                    if (ndl > 0.0f && lcos > 0.0f) {
                        int occ = 0;
                        vec3 so = add(hp, muls(hit_n, 1e-3f));
                        for (int i = 0; i < 8; i++) {
                            if (i == 5) continue;
                            float t, uu, vv; vec3 nn;
                            if (hit_rot_box(so, ldir, &boxes[i], dist - 1e-3f, &t, &nn, &uu, &vv)) { occ = 1; break; }
                        }
                        if (!occ) {
                            float t, uu, vv; vec3 nn;
                            if (hit_rot_box(so, ldir, &emerald, dist - 1e-3f, &t, &nn, &uu, &vv)) occ = 1;
                        }
                        if (!occ) {
                            vec3 le = v3(22.0f, 22.5f, 23.0f);
                            float pdf_inv = (1.66f * 1.66f) * lcos / dist2;
                            vec3 f = eval_brdf(mat.normal, muls(ray_d, -1.0f), ldir, &mat);
                            rad = add(rad, mul(thru, muls(mul(f, le), ndl * pdf_inv)));
                        }
                    }

                    float spec_prob = clampf(0.25f + 0.65f * mat.metallic, 0.15f, 0.85f);
                    vec3 wo = muls(ray_d, -1.0f);
                    vec3 next_d;
                    if (rand01(&rng) < spec_prob) {
                        vec3 hvec = ggx_sample_h(mat.normal, mat.roughness, &rng);
                        next_d = norm(sub(muls(hvec, 2.0f * dot(wo, hvec)), wo));
                        if (dot(next_d, hit_n) <= 0.0f) break;
                        vec3 f = eval_brdf(mat.normal, wo, next_d, &mat);
                        float ndl2 = fmaxf(dot(mat.normal, next_d), 0.0f);
                        float ndh = fmaxf(dot(mat.normal, hvec), 1e-4f);
                        float vdh = fmaxf(dot(wo, hvec), 1e-4f);
                        float a = mat.roughness * mat.roughness;
                        float denom = ndh * ndh * (a * a - 1.0f) + 1.0f;
                        float D = (a * a) / (PI * denom * denom);
                        float pdf = spec_prob * (D * ndh) / (4.0f * vdh);
                        thru = mul(thru, muls(f, ndl2 / fmaxf(pdf, 1e-4f)));
                    } else {
                        next_d = cosine_hemisphere(mat.normal, &rng);
                        if (dot(next_d, hit_n) <= 0.0f) break;
                        vec3 f = eval_brdf(mat.normal, wo, next_d, &mat);
                        float ndl2 = fmaxf(dot(mat.normal, next_d), 0.0f);
                        float pdf = (1.0f - spec_prob) * ndl2 / PI;
                        thru = mul(thru, muls(f, ndl2 / fmaxf(pdf, 1e-4f)));
                    }
                    thru = vclamp(thru, 0.0f, 6.0f);
                    ray_o = add(hp, muls(hit_n, 1e-3f));
                    ray_d = next_d;
                }
                acc = add(acc, rad);
            }
            rad_buf[pid] = muls(acc, 1.0f / spp);
        }
    }
    atrous_denoise(w, h, rad_buf, alb_buf, nrm_buf, dep_buf, emi_buf);
    for (size_t i = 0; i < n; i++) rad_buf[i] = rec2020_to_ap0(rad_buf[i]);
    write_rgbe_hdr(out_path, w, h, rad_buf);
    free(rad_buf); free(alb_buf); free(nrm_buf); free(emi_buf); free(dep_buf);
}

// ==================== SCENE 2: OUTDOOR MINECRAFT VOXEL SCENE ====================
#define VX 24
#define VY 12
#define VZ 24
static int8_t grid[VX][VY][VZ];

static void build_mc_outdoor(void) {
    memset(grid, -1, sizeof(grid));
    for (int x = 0; x < VX; x++) {
        for (int z = 0; z < VZ; z++) {
            int h = 2;
            if (x > 14 || z > 16) h = 3;
            if (x > 18 && z > 15) h = 4;
            if (x >= 8 && x <= 12 && z >= 2 && z <= 18) {
                grid[x][0][z] = 9;
                grid[x][1][z] = 99;
                continue;
            }
            for (int y = 0; y < h; y++) {
                grid[x][y][z] = (y == h - 1) ? 10 : 9;
            }
        }
    }
    for (int x = 7; x <= 13; x++) {
        grid[x][2][10] = 9;
        grid[x][2][11] = 9;
    }
    for (int y = 2; y <= 5; y++) grid[5][y][12] = 11;
    for (int dx = -1; dx <= 1; dx++)
        for (int dz = -1; dz <= 1; dz++)
            for (int dy = 5; dy <= 6; dy++)
                if (!(dx == 0 && dz == 0 && dy == 5)) grid[5 + dx][dy][12 + dz] = 6;

    grid[14][3][9] = 5;
    grid[15][3][11] = 6;
    grid[13][3][12] = 7;
    grid[14][3][13] = 8;
    grid[14][4][13] = 8;
    grid[16][3][10] = 3;
    grid[16][4][10] = 3;
}

static vec3 eval_mc_sky(vec3 rd, vec3 sun_dir) {
    float mu = fmaxf(dot(rd, sun_dir), 0.0f);
    float ry = clampf(rd.y, 0.0f, 1.0f);
    vec3 sky = mixv(v3(0.22f, 0.55f, 1.35f), v3(0.04f, 0.18f, 0.85f), clampf(ry * 1.4f, 0.0f, 1.0f));
    sky = add(sky, muls(v3(1.15f, 0.55f, 0.18f), powf(1.0f - ry, 3.0f) * 0.65f));
    sky = add(sky, muls(v3(26.0f, 21.0f, 14.0f), powf(mu, 110.0f)));
    sky = add(sky, muls(v3(2.4f, 1.4f, 0.55f), powf(mu, 8.0f)));
    return sky;
}

static int trace_voxels(vec3 ro, vec3 rd, float max_t, float *out_t, vec3 *out_n, float *out_u, float *out_v, int *out_id) {
    float tmin = 0.001f, tmax = max_t;
    float ro_a[3] = {ro.x, ro.y, ro.z}, rd_a[3] = {rd.x, rd.y, rd.z};
    int dims[3] = {VX, VY, VZ};
    for (int i = 0; i < 3; i++) {
        if (fabsf(rd_a[i]) < 1e-7f) {
            if (ro_a[i] < 0 || ro_a[i] >= dims[i]) return 0;
        } else {
            float inv = 1.0f / rd_a[i];
            float t1 = -ro_a[i] * inv, t2 = (dims[i] - ro_a[i]) * inv;
            if (t1 > t2) { float tmp = t1; t1 = t2; t2 = tmp; }
            if (t1 > tmin) tmin = t1;
            if (t2 < tmax) tmax = t2;
            if (tmin > tmax) return 0;
        }
    }
    vec3 p = add(ro, muls(rd, tmin + 1e-4f));
    int ix = (int)floorf(p.x), iy = (int)floorf(p.y), iz = (int)floorf(p.z);
    int sx = rd.x >= 0 ? 1 : -1, sy = rd.y >= 0 ? 1 : -1, sz = rd.z >= 0 ? 1 : -1;
    float dx = fabsf(rd.x) > 1e-7f ? fabsf(1.0f / rd.x) : 1e9f;
    float dy = fabsf(rd.y) > 1e-7f ? fabsf(1.0f / rd.y) : 1e9f;
    float dz = fabsf(rd.z) > 1e-7f ? fabsf(1.0f / rd.z) : 1e9f;
    float tx = (rd.x >= 0 ? (ix + 1 - p.x) : (p.x - ix)) * dx;
    float ty = (rd.y >= 0 ? (iy + 1 - p.y) : (p.y - iy)) * dy;
    float tz = (rd.z >= 0 ? (iz + 1 - p.z) : (p.z - iz)) * dz;

    float t = tmin;
    int last_axis = 1;
    for (int step = 0; step < 96; step++) {
        if (ix < 0 || ix >= VX || iy < 0 || iy >= VY || iz < 0 || iz >= VZ) return 0;
        int8_t cell = grid[ix][iy][iz];
        if (cell >= 0) {
            *out_t = t;
            *out_id = cell;
            vec3 hp = add(ro, muls(rd, t));
            if (last_axis == 0) { *out_n = v3(-sx, 0, 0); *out_u = hp.z - floorf(hp.z); *out_v = -(hp.y - floorf(hp.y)); }
            else if (last_axis == 1) { *out_n = v3(0, -sy, 0); *out_u = hp.x - floorf(hp.x); *out_v = hp.z - floorf(hp.z); }
            else { *out_n = v3(0, 0, -sz); *out_u = hp.x - floorf(hp.x); *out_v = -(hp.y - floorf(hp.y)); }
            return 1;
        }
        if (tx < ty && tx < tz) { t = tmin + tx; tx += dx; ix += sx; last_axis = 0; }
        else if (ty < tz) { t = tmin + ty; ty += dy; iy += sy; last_axis = 1; }
        else { t = tmin + tz; tz += dz; iz += sz; last_axis = 2; }
        if (t > max_t) return 0;
    }
    return 0;
}

static void render_outdoor(const char *out_path, int w, int h, int spp) {
    build_mc_outdoor();
    size_t n = (size_t)w * h;
    vec3 *rad_buf = malloc(n * sizeof(vec3));
    vec3 *alb_buf = malloc(n * sizeof(vec3));
    vec3 *nrm_buf = malloc(n * sizeof(vec3));
    vec3 *emi_buf = malloc(n * sizeof(vec3));
    float *dep_buf = malloc(n * sizeof(float));

    vec3 ro = v3(11.5f, 5.2f, 2.2f);
    vec3 target = v3(11.5f, 3.0f, 11.5f);
    vec3 fwd = norm(sub(target, ro));
    vec3 right = norm(cross(fwd, v3(0, 1, 0)));
    vec3 up = cross(right, fwd);
    vec3 sun_dir = norm(v3(-0.55f, 0.42f, 0.72f));

    #pragma omp parallel for schedule(dynamic, 8)
    for (int py = 0; py < h; py++) {
        uint32_t rng = (uint32_t)(py * 19937 + 4242);
        for (int px = 0; px < w; px++) {
            size_t pid = (size_t)py * w + px;
            vec3 acc = v3(0, 0, 0);
            alb_buf[pid] = v3(1, 1, 1);
            nrm_buf[pid] = v3(0, 1, 0);
            emi_buf[pid] = v3(0, 0, 0);
            dep_buf[pid] = 1e6f;

            for (int s = 0; s < spp; s++) {
                float u = (px + rand01(&rng)) / w - 0.5f;
                float v = (1.0f - (py + rand01(&rng)) / h) - 0.5f;
                float aspect = (float)w / h;
                vec3 rd = norm(add(add(muls(right, u * aspect * 1.1f), muls(up, v * 1.1f)), fwd));
                vec3 ray_o = ro, ray_d = rd;
                vec3 thru = v3(1, 1, 1), rad = v3(0, 0, 0);

                for (int bounce = 0; bounce < 3; bounce++) {
                    float t, hu, hv; vec3 hit_n; int id;
                    if (!trace_voxels(ray_o, ray_d, 120.0f, &t, &hit_n, &hu, &hv, &id)) {
                        vec3 sky = eval_mc_sky(ray_d, sun_dir);
                        if (bounce == 0) emi_buf[pid] = sky;
                        rad = add(rad, mul(thru, sky));
                        break;
                    }
                    vec3 hp = add(ray_o, muls(ray_d, t));
                    MatSample mat;
                    if (id == 99) {
                        vec3 wn = norm(v3(sinf(hp.z * 5.0f + hp.x * 2.0f) * 0.03f, 1.0f, cosf(hp.x * 5.0f) * 0.025f));
                        mat.albedo = v3(0.02f, 0.16f, 0.38f);
                        mat.normal = wn;
                        mat.f0 = v3(0.02f, 0.02f, 0.02f);
                        mat.roughness = 0.04f;
                        mat.metallic = 0.0f;
                        mat.emissive = v3(0, 0, 0);
                    } else {
                        mat = sample_labpbr(id, hu, hv, hit_n, 10.0f);
                        if (id == 8 && dot(mat.emissive, v3(1, 1, 1)) < 0.1f) {
                            mat.emissive = muls(mat.albedo, 9.0f);
                        }
                    }
                    if (bounce == 0) {
                        alb_buf[pid] = mat.albedo;
                        nrm_buf[pid] = hit_n;
                        dep_buf[pid] = t;
                        emi_buf[pid] = mat.emissive;
                    }
                    rad = add(rad, mul(thru, mat.emissive));

                    vec3 sdir = norm(add(sun_dir, muls(v3(rand01(&rng)-0.5f, rand01(&rng)-0.5f, rand01(&rng)-0.5f), 0.02f)));
                    float ndl = dot(mat.normal, sdir);
                    if (ndl > 0.0f) {
                        float st, su, sv; vec3 sn; int sid;
                        if (!trace_voxels(add(hp, muls(hit_n, 1e-3f)), sdir, 80.0f, &st, &sn, &su, &sv, &sid)) {
                            vec3 sun_col = v3(6.2f, 5.2f, 3.8f);
                            vec3 f = eval_brdf(mat.normal, muls(ray_d, -1.0f), sdir, &mat);
                            rad = add(rad, mul(thru, muls(mul(f, sun_col), ndl)));
                        }
                    }

                    vec3 wo = muls(ray_d, -1.0f);
                    float spec_prob = id == 99 ? 0.85f : clampf(0.25f + 0.65f * mat.metallic, 0.15f, 0.85f);
                    vec3 next_d;
                    if (rand01(&rng) < spec_prob) {
                        vec3 hvec = ggx_sample_h(mat.normal, mat.roughness, &rng);
                        next_d = norm(sub(muls(hvec, 2.0f * dot(wo, hvec)), wo));
                        if (dot(next_d, hit_n) <= 0.0f) break;
                        vec3 f = eval_brdf(mat.normal, wo, next_d, &mat);
                        float ndl2 = fmaxf(dot(mat.normal, next_d), 0.0f);
                        float ndh = fmaxf(dot(mat.normal, hvec), 1e-4f);
                        float vdh = fmaxf(dot(wo, hvec), 1e-4f);
                        float a = mat.roughness * mat.roughness;
                        float denom = ndh * ndh * (a * a - 1.0f) + 1.0f;
                        float D = (a * a) / (PI * denom * denom);
                        float pdf = spec_prob * (D * ndh) / (4.0f * vdh);
                        thru = mul(thru, muls(f, ndl2 / fmaxf(pdf, 1e-4f)));
                    } else {
                        next_d = cosine_hemisphere(mat.normal, &rng);
                        if (dot(next_d, hit_n) <= 0.0f) break;
                        vec3 f = eval_brdf(mat.normal, wo, next_d, &mat);
                        float ndl2 = fmaxf(dot(mat.normal, next_d), 0.0f);
                        float pdf = (1.0f - spec_prob) * ndl2 / PI;
                        thru = mul(thru, muls(f, ndl2 / fmaxf(pdf, 1e-4f)));
                    }
                    thru = vclamp(thru, 0.0f, 6.0f);
                    ray_o = add(hp, muls(hit_n, 1e-3f));
                    ray_d = next_d;
                }
                acc = add(acc, rad);
            }
            rad_buf[pid] = muls(acc, 1.0f / spp);
        }
    }
    atrous_denoise(w, h, rad_buf, alb_buf, nrm_buf, dep_buf, emi_buf);
    for (size_t i = 0; i < n; i++) rad_buf[i] = rec2020_to_ap0(rad_buf[i]);
    write_rgbe_hdr(out_path, w, h, rad_buf);
    free(rad_buf); free(alb_buf); free(nrm_buf); free(emi_buf); free(dep_buf);
}

int main(int argc, char **argv) {
    if (argc < 4) return 1;
    FILE *f = fopen(argv[1], "rb");
    if (!f) { perror("texpack"); return 1; }
    size_t bsz = (size_t)NUM_TEX * TEX_SZ * TEX_SZ * 3;
    size_t ssz = (size_t)NUM_TEX * TEX_SZ * TEX_SZ * 4;
    tex_base = malloc(bsz);
    tex_norm = malloc(bsz);
    tex_spec = malloc(ssz);
    if (fread(tex_base, 1, bsz, f) != bsz || fread(tex_norm, 1, bsz, f) != bsz || fread(tex_spec, 1, ssz, f) != ssz) {
        fprintf(stderr, "short read\n"); return 1;
    }
    fclose(f);
    render_cornell_box(argv[2], 960, 720, 128);
    printf("Rendered & denoised Cornell Box -> %s\n", argv[2]);
    render_outdoor(argv[3], 1280, 720, 64);
    printf("Rendered & denoised MC Outdoor -> %s\n", argv[3]);
    return 0;
}
