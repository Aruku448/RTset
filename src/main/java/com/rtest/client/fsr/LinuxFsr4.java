package com.rtest.client.fsr;

import com.mojang.logging.LogUtils;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipInputStream;
import org.lwjgl.vulkan.VkCommandBuffer;

public final class LinuxFsr4 implements AutoCloseable {
    private static final String BUNDLE = "/rtest-fsr4-linux-x86_64.zip";
    private static Path extractedBundle;
    private final long handle;

    public static boolean configured() {
        if (!"Linux".equals(System.getProperty("os.name"))) return false;
        if (System.getProperty("rtest.fsr4.library") != null
                && System.getProperty("rtest.fsr4.assets") != null) return true;
        return "amd64".equals(System.getProperty("os.arch"))
                && LinuxFsr4.class.getResource(BUNDLE) != null;
    }

    private static synchronized Path bundle() throws IOException {
        if (extractedBundle != null) return extractedBundle;
        Path directory = Files.createTempDirectory("rtest-fsr4-");
        directory.toFile().deleteOnExit();
        try (var resource = LinuxFsr4.class.getResourceAsStream(BUNDLE)) {
            if (resource == null) throw new IOException("Missing bundled FSR 4 resources");
            try (var zip = new ZipInputStream(resource)) {
                for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                    Path path = directory.resolve(entry.getName()).normalize();
                    if (!path.startsWith(directory) || path.equals(directory)) {
                        throw new IOException("Invalid FSR 4 resource path");
                    }
                    if (entry.isDirectory()) {
                        Files.createDirectory(path);
                        path.toFile().deleteOnExit();
                    } else {
                        Files.copy(zip, path);
                        path.toFile().deleteOnExit();
                    }
                }
            }
        }
        extractedBundle = directory;
        return directory;
    }
    private final long[] images;
    private final RtestVulkanImage color;
    private final RtestVulkanImage output;
    private boolean failed;
    private boolean logged;

    private LinuxFsr4(long handle, RtestVulkanImage color, RtestVulkanImage depth,
                      RtestVulkanImage motion, RtestVulkanImage output) {
        this.handle = handle;
        this.color = color;
        this.output = output;
        this.images = new long[]{color.image(), color.view(), depth.image(), depth.view(),
                motion.image(), motion.view(), output.image(), output.view()};
    }

    static LinuxFsr4 open(RtestVulkanContext context, RtestVulkanImage color, RtestVulkanImage depth,
                          RtestVulkanImage motion, RtestVulkanImage output) {
        if (!com.rtest.client.RayTracingSupport.fsr4DeviceEnabled()) return null;
        String library = System.getProperty("rtest.fsr4.library");
        String assets = System.getProperty("rtest.fsr4.assets");
        if (output.width() > 3840 || output.height() > 2160) return null;
        try {
            if (library == null || assets == null) {
                Path bundle = bundle();
                library = bundle.resolve("librtest_fsr4.so").toString();
                assets = bundle.resolve("assets").toString();
            }
            System.load(Path.of(library).toAbsolutePath().toString());
            var device = context.vkDevice();
            long handle = create(device.getPhysicalDevice().address(), device.address(), assets);
            return handle == 0 ? null : new LinuxFsr4(handle, color, depth, motion, output);
        } catch (IOException | LinkageError | RuntimeException error) {
            LogUtils.getLogger().warn("RTest could not load FSR 4; using FSR 3", error);
            return null;
        }
    }

    boolean record(VkCommandBuffer command, RtestFsrSettings.Jitter jitter, boolean ultra, boolean reset) {
        if (this.failed) return false;
        String error = record(this.handle, command.address(), this.images, this.color.width(), this.color.height(),
                this.output.width(), this.output.height(), jitter.x(), jitter.y(), ultra, reset);
        if (error == null) {
            if (!this.logged) {
                this.logged = true;
                LogUtils.getLogger().info("RTest using native Vulkan FSR 4.1.1 INT8");
            }
            return true;
        }
        this.failed = true;
        LogUtils.getLogger().warn("RTest FSR 4 failed; using FSR 3: {}", error);
        return false;
    }

    @Override
    public void close() {
        destroy(this.handle);
    }

    private static native long create(long physical, long device, String assets);
    private static native String record(long handle, long command, long[] images, int rw, int rh,
                                        int ow, int oh, float jitterX, float jitterY, boolean ultra, boolean reset);
    private static native void destroy(long handle);
}
