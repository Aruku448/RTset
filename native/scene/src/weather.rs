//! Physically coherent atmospheric weather state machine and parameter solver.
//!
//! Runs on the CPU in Rust (exported over C ABI / Java 25 FFM) to convert raw
//! Minecraft world signals (rain, thunder, sun elevation, lightning flash,
//! biome humidity/temperature, user cloud controls) into smoothly integrated,
//! physically consistent parameters shared by the Prime physical atmosphere,
//! finite-segment rain mist, PBR surface wetness, and volumetric clouds.

/// Raw per-frame world inputs supplied by the Java/Minecraft host.
#[repr(C)]
#[derive(Clone, Copy, Debug)]
pub struct RtestWeatherInput {
    pub rain: f32,
    pub thunder: f32,
    pub sun_elevation: f32,
    pub daylight: f32,
    pub humidity: f32,
    pub temperature: f32,
    pub dt_seconds: f32,
    pub lightning_trigger: f32,
    pub config_coverage: f32,
    pub config_density: f32,
    pub config_base_y: f32,
    pub config_thickness: f32,
}

/// Solved weather/atmosphere frame output (16 floats = 64 bytes, std140-ready).
#[repr(C)]
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct RtestWeatherOutput {
    // Group 0: atmosphereCamera.weatherAtmosphere
    pub sun_direct_atten: f32,
    pub sky_desaturation: f32,
    pub overcast_lift: f32,
    pub lightning_flash: f32,
    // Group 1: atmosphereCamera.weatherFog
    pub rain_mist_density: f32,
    pub rain_mist_height_falloff: f32,
    pub wetness: f32,
    pub overcast: f32,
    // Group 2: cloud physical shape
    pub cloud_coverage: f32,
    pub cloud_density: f32,
    pub cloud_base_y: f32,
    pub cloud_thickness: f32,
    // Group 3: cloud optics & coherent wind
    pub cloud_albedo: f32,
    pub cirrus_coverage: f32,
    pub wind_x: f32,
    pub wind_z: f32,
}

pub struct WeatherSolver {
    initialized: bool,
    smooth_rain: f32,
    smooth_thunder: f32,
    wetness: f32,
    lightning_flash: f32,
    wind_phase: f32,
}

impl Default for WeatherSolver {
    fn default() -> Self {
        Self {
            initialized: false,
            smooth_rain: 0.0,
            smooth_thunder: 0.0,
            wetness: 0.0,
            lightning_flash: 0.0,
            wind_phase: 0.0,
        }
    }
}

#[inline]
fn sanitize01(v: f32) -> f32 {
    if v.is_finite() {
        v.clamp(0.0, 1.0)
    } else {
        0.0
    }
}

#[inline]
fn sanitize_range(v: f32, lo: f32, hi: f32, fallback: f32) -> f32 {
    if v.is_finite() {
        v.clamp(lo, hi)
    } else {
        fallback
    }
}

#[inline]
fn lerp(a: f32, b: f32, t: f32) -> f32 {
    a + (b - a) * t
}

#[inline]
fn smoothstep(edge0: f32, edge1: f32, x: f32) -> f32 {
    let t = ((x - edge0) / (edge1 - edge0).max(1.0e-5)).clamp(0.0, 1.0);
    t * t * (3.0 - 2.0 * t)
}

impl WeatherSolver {
    pub fn reset(&mut self) {
        *self = Self::default();
    }

    pub fn step(&mut self, input: &RtestWeatherInput) -> RtestWeatherOutput {
        let rain_target = sanitize01(input.rain);
        let thunder_target = sanitize01(input.thunder);
        let daylight = sanitize01(input.daylight);
        let humidity = sanitize_range(input.humidity, 0.0, 1.0, 0.5);
        let temperature = sanitize_range(input.temperature, 0.0, 2.0, 0.8);
        let dt = sanitize_range(input.dt_seconds, 0.0, 0.25, 0.016);
        let lightning_in = sanitize01(input.lightning_trigger);

        let cfg_cov = sanitize_range(input.config_coverage, 0.0, 1.0, 0.5);
        let cfg_dens = sanitize_range(input.config_density, 0.1, 4.0, 1.0);
        let cfg_base = sanitize_range(input.config_base_y, 120.0, 4000.0, 863.0);
        let cfg_thick = sanitize_range(input.config_thickness, 200.0, 6000.0, 3200.0);

        if !self.initialized {
            self.smooth_rain = rain_target;
            self.smooth_thunder = thunder_target;
            self.wetness = rain_target;
            self.lightning_flash = lightning_in;
            self.initialized = true;
        } else if dt > 0.0 {
            // Smooth weather transitions (~2.5s response) so lighting/clouds never pop.
            let alpha = 1.0 - (-dt * 1.4).exp();
            self.smooth_rain = lerp(self.smooth_rain, rain_target, alpha);
            self.smooth_thunder = lerp(self.smooth_thunder, thunder_target, alpha);

            // Surface wetness accumulates quickly in rain and dries slower in cool/humid biomes.
            if self.smooth_rain > 0.02 {
                let wet_rate = 0.22 + 0.48 * self.smooth_rain;
                self.wetness = (self.wetness + wet_rate * dt).min(1.0);
            } else {
                let dry_rate = (0.035 + 0.055 * (temperature * 0.5).clamp(0.0, 1.0))
                    * (1.15 - 0.55 * humidity);
                self.wetness = (self.wetness - dry_rate * dt).max(0.0);
            }

            // Lightning transient: instantaneous peak on trigger, crisp ~0.22s exponential decay.
            let decayed = self.lightning_flash * (-dt * 11.0).exp();
            self.lightning_flash = decayed.max(lightning_in);
            if self.lightning_flash < 1.0e-4 {
                self.lightning_flash = 0.0;
            }

            self.wind_phase = (self.wind_phase + dt * 0.015) % std::f32::consts::TAU;
        } else {
            self.lightning_flash = self.lightning_flash.max(lightning_in);
        }

        let r = self.smooth_rain;
        let th = self.smooth_thunder;
        let storm = (r * 0.65).max(th);

        // Overcast combines user baseline cloudiness with synoptic rain/storm deck.
        let overcast = (cfg_cov * 0.35 + r * 0.65 + th * 0.30).clamp(0.0, 1.0);

        // Direct solar/lunar attenuation drops strongly in heavy rain/thunder, while clear days stay 1.0.
        let sun_direct_atten = (1.0 - r * 0.72 - th * 0.22).clamp(0.06, 1.0);

        // Rainy/overcast sky becomes desaturated neutral-cool diffuse dome rather than darkened clear blue.
        let sky_desaturation = smoothstep(0.05, 0.90, r * 0.85 + th * 0.35);
        // Subtle diffuse brightness preservation during daytime overcast so rain feels hazy-grey, not pitch black.
        let overcast_lift = lerp(1.0, 0.76 - 0.20 * th, r) * lerp(0.85, 1.0, daylight);

        // Low-altitude rain/storm mist INCREASES extinction & ambient in-scatter (fixing inverted clear-sky dimming).
        let humidity_haze = smoothstep(0.55, 1.0, humidity) * 0.00035;
        let rain_mist_density = humidity_haze + r * 0.0032 + th * 0.0024;
        // Mist hugs lower altitudes (scale height ~220 m in heavy rain, ~380 m in light mist).
        let rain_mist_height_falloff = 1.0 / lerp(380.0, 190.0, storm);

        // Volumetric cloud deck response: rain expands coverage, thickens & lowers cloud base into nimbostratus.
        let cloud_coverage = lerp(cfg_cov, cfg_cov.max(0.86), (r * 0.78 + th * 0.28).clamp(0.0, 1.0));
        let cloud_density = cfg_dens * (1.0 + r * 0.42 + th * 0.55);
        let cloud_base_y = (cfg_base * lerp(1.0, 0.74, storm)).max(160.0);
        let cloud_thickness = cfg_thick * lerp(1.0, 1.28, storm);
        let cloud_albedo = lerp(0.96, 0.72, storm);

        // High-altitude cirrus is prominent on clear/partly cloudy days and hidden under dense storm decks.
        let cirrus_coverage = lerp(0.45, 0.08, smoothstep(0.25, 0.85, overcast));

        // Coherent wind vector accelerates in storms and gently meanders.
        let wind_speed = lerp(6.0, 18.0, storm);
        let wind_angle = 0.28 + 0.18 * self.wind_phase.sin();
        let wind_x = wind_speed * wind_angle.cos();
        let wind_z = wind_speed * wind_angle.sin();

        RtestWeatherOutput {
            sun_direct_atten,
            sky_desaturation,
            overcast_lift,
            lightning_flash: self.lightning_flash,
            rain_mist_density,
            rain_mist_height_falloff,
            wetness: self.wetness,
            overcast,
            cloud_coverage,
            cloud_density,
            cloud_base_y,
            cloud_thickness,
            cloud_albedo,
            cirrus_coverage,
            wind_x,
            wind_z,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn clear_input() -> RtestWeatherInput {
        RtestWeatherInput {
            rain: 0.0,
            thunder: 0.0,
            sun_elevation: 0.6,
            daylight: 1.0,
            humidity: 0.5,
            temperature: 0.8,
            dt_seconds: 0.016,
            lightning_trigger: 0.0,
            config_coverage: 0.5,
            config_density: 1.0,
            config_base_y: 863.0,
            config_thickness: 3200.0,
        }
    }

    #[test]
    fn clear_sky_preserves_direct_sun_and_low_mist() {
        let mut solver = WeatherSolver::default();
        let out = solver.step(&clear_input());
        assert!((out.sun_direct_atten - 1.0).abs() < 1e-5);
        assert!(out.sky_desaturation < 1e-4);
        assert!(out.rain_mist_density < 1e-4);
        assert!((out.cloud_coverage - 0.5).abs() < 1e-5);
        assert!(out.cirrus_coverage > 0.3);
    }

    #[test]
    fn storm_increases_mist_lowers_cloud_base_and_decays_lightning() {
        let mut solver = WeatherSolver::default();
        let mut storm = clear_input();
        storm.rain = 1.0;
        storm.thunder = 1.0;
        storm.lightning_trigger = 1.0;
        let out0 = solver.step(&storm);
        assert!(out0.sun_direct_atten < 0.15);
        assert!(out0.sky_desaturation > 0.9);
        assert!(out0.rain_mist_density > 0.004);
        assert!(out0.cloud_base_y < 700.0);
        assert!(out0.cloud_coverage >= 0.85);
        assert!((out0.lightning_flash - 1.0).abs() < 1e-5);

        storm.lightning_trigger = 0.0;
        storm.dt_seconds = 0.1;
        let out1 = solver.step(&storm);
        assert!(out1.lightning_flash < 0.4 && out1.lightning_flash > 0.1);
    }

    #[test]
    fn wetness_lingers_and_dries_gradually() {
        let mut solver = WeatherSolver::default();
        let mut rainy = clear_input();
        rainy.rain = 1.0;
        let wet = solver.step(&rainy).wetness;
        assert!((wet - 1.0).abs() < 1e-5);

        let mut dry = clear_input();
        dry.rain = 0.0;
        dry.dt_seconds = 0.25;
        let after_short = solver.step(&dry).wetness;
        assert!(after_short > 0.9 && after_short <= 1.0);
    }
}
