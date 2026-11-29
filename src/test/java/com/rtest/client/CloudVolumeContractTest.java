package com.rtest.client;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Static CPU/shader contract for the optional volumetric-cloud pass. It does
 * not run Vulkan; it prevents the push-constant size, descriptor bindings and
 * packaged binaries from silently drifting apart.
 */
public final class CloudVolumeContractTest {
    public static void main(String[] args) throws Exception {
        Path root = Path.of("src/main/resources/rtest");
        String march = Files.readString(root.resolve("shaders/cloud_march.comp"));
        String shadow = Files.readString(root.resolve("shaders/cloud_shadow.comp"));
        String temporal = Files.readString(root.resolve("shaders/cloud_temporal.comp"));
        String composite = Files.readString(root.resolve("shaders/cloud_composite.comp"));
        String pass = Files.readString(Path.of(
                "src/main/java/com/rtest/client/fsr/CloudVolumePass.java"));

        require(march.contains("layout(local_size_x = 8, local_size_y = 8, local_size_z = 1) in;"),
                "cloud march must stay 8x8");
        require(march.contains("binding = 0, rgba16f) uniform writeonly image2D cloudAov"),
                "binding 0 writes the cloud AOV");
        require(march.contains("binding = 1) uniform sampler3D shapeTex"), "binding 1 samples 3D shape");
        require(march.contains("binding = 2) uniform sampler3D detailTex"), "binding 2 samples 3D detail");
        require(march.contains("binding = 3) uniform sampler2D cellsTex"), "binding 3 samples cells");
        require(march.contains("binding = 4) uniform sampler2D weatherTex"), "binding 4 samples weather");
        require(march.contains("binding = 5, r32f) uniform readonly image2D sceneDepth"),
                "binding 5 reads RT depth");
        require(march.contains("binding = 6, rgba16f) uniform readonly image2D sceneColor"),
                "binding 6 reads the sky behind the cloud");
        require(march.contains("binding = 7, rgba32f) uniform readonly image2D atmosphereSkyView"),
                "binding 7 reads the Prime SkyView LUT");
        require(march.contains("binding = 10, r16f) uniform writeonly image2D cloudDepthOut"),
                "binding 10 writes transmittance-weighted cloud depth");
        require(march.contains("binding = 11, rgba16f) uniform readonly image2D atmosphereTransmittance"),
                "binding 11 reads Prime transmittance LUT");
        require(temporal.contains("binding = 5, r16f) uniform readonly image2D cloudDepth"),
                "temporal binding 5 reads transmittance-weighted cloud depth");
        require(march.contains("const float SHAPE_SCALE = 1.0 / 4200.0;")
                && shadow.contains("const float SHAPE_SCALE = 1.0 / 4200.0;"),
                "march and shadow must share SHAPE_SCALE");
        require(march.contains("const float SIGMA = 0.052;")
                && shadow.contains("const float SIGMA = 0.052;"),
                "march and shadow must share SIGMA");
        int pushStart = march.indexOf("layout(push_constant) uniform CloudParams {");
        int pushEnd = march.indexOf("} pc;", pushStart);
        require(pushStart >= 0 && pushEnd > pushStart, "march push constant block is missing");
        String pushBlock = march.substring(pushStart, pushEnd);
        require(count(pushBlock, "vec4 ") == 8,
                "march push constant must be eight vec4s (128 bytes)");
        require(composite.contains("binding = 0, rgba16f) uniform image2D sceneColor"),
                "composite binding 0 writes scene color");
        require(composite.contains("binding = 1, r32f) uniform readonly image2D sceneDepth"),
                "composite binding 1 reads depth");
        require(composite.contains("binding = 2, rgba16f) uniform readonly image2D cloudAov"),
                "composite binding 2 reads the cloud AOV");

        require(pass.contains("MARCH_PUSH_BYTES = 128"), "Java march push size must be 128 bytes");
        require(pass.contains("COMPOSITE_PUSH_BYTES = 16"), "Java composite push size must be 16 bytes");
        for (int offset = 0; offset <= 112; offset += 16) {
            require(pass.contains("put(push, " + offset + ","),
                    "missing march push write at offset " + offset);
        }

        verifySpirv(root.resolve("shaders/cloud_weather_map.comp.spv"));
        verifySpirv(root.resolve("shaders/cloud_march.comp.spv"));
        verifySpirv(root.resolve("shaders/cloud_shadow.comp.spv"));
        verifySpirv(root.resolve("shaders/cloud_temporal.comp.spv"));
        verifySpirv(root.resolve("shaders/cloud_composite.comp.spv"));
        verifySpirv(root.resolve("shaders/froxel_inject.comp.spv"));
        verifySpirv(root.resolve("shaders/froxel_integrate.comp.spv"));
        verifySpirv(root.resolve("shaders/froxel_composite.comp.spv"));
        require(Files.size(root.resolve("cloud/cloud_shape.rg8.bin")) == 128L * 128L * 128L * 2L,
                "shape noise must be 128^3 RG8");
        require(Files.size(root.resolve("cloud/cloud_detail.rgba8.bin")) == 64L * 64L * 64L * 4L,
                "detail noise must be 64^3 RGBA8");
        require(Files.size(root.resolve("cloud/cloud_cells.rgba8.bin")) == 512L * 512L * 4L,
                "cell noise must be 512^2 RGBA8");
        require(Files.size(root.resolve("cloud/cloud_weather.rgba8.bin")) == 512L * 512L * 4L,
                "weather noise must be 512^2 RGBA8");
        System.out.println("Volumetric cloud contracts passed");
    }

    private static void verifySpirv(Path path) throws Exception {
        byte[] bytes = Files.readAllBytes(path);
        require(bytes.length > 20 && bytes.length % 4 == 0, path + " is not word-aligned SPIR-V");
        require(ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).getInt() == 0x07230203,
                path + " has no SPIR-V magic");
    }

    private static int count(String text, String needle) {
        int count = 0;
        int index = 0;
        while ((index = text.indexOf(needle, index)) >= 0) {
            count++;
            index += needle.length();
        }
        return count;
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
