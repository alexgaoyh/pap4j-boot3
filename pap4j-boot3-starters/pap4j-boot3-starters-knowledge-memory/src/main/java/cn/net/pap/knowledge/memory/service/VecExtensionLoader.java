package cn.net.pap.knowledge.memory.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Locale;

/**
 * sqlite-vec 原生扩展定位与释放：优先使用显式配置路径，否则按当前平台把 classpath 内嵌的
 * {@code native/sqlite-vec/<platform>/vec0.<ext>} 释放到临时目录。
 */
final class VecExtensionLoader {

    private static final Logger log = LoggerFactory.getLogger(VecExtensionLoader.class);

    private static final String RESOURCE_BASE = "/native/sqlite-vec/";

    private VecExtensionLoader() {
    }

    /**
     * 解析原生扩展文件路径。
     *
     * @param configuredPath 显式配置的扩展路径，可为空
     * @return 扩展文件路径；未配置且当前平台无内嵌扩展时返回 null
     */
    static Path resolve(String configuredPath) {
        if (configuredPath != null && !configuredPath.isBlank()) {
            return Path.of(configuredPath).toAbsolutePath();
        }
        return extractBundled();
    }

    private static Path extractBundled() {
        String platform = detectPlatform();
        if (platform == null) {
            log.info("当前平台({}/{}) 无内嵌 sqlite-vec 扩展，使用 JVM 余弦扫描",
                    System.getProperty("os.name"), System.getProperty("os.arch"));
            return null;
        }
        String fileName;
        if (platform.startsWith("windows")) {
            fileName = "vec0.dll";
        } else if (platform.startsWith("macos")) {
            fileName = "vec0.dylib";
        } else {
            fileName = "vec0.so";
        }
        String resource = RESOURCE_BASE + platform + "/" + fileName;
        try (InputStream in = VecExtensionLoader.class.getResourceAsStream(resource)) {
            if (in == null) {
                log.error("classpath 缺少内嵌 sqlite-vec 原生扩展: {}", resource);
                return null;
            }
            byte[] bytes = in.readAllBytes();
            Path dir = Path.of(System.getProperty("java.io.tmpdir"), "sqlite-vec", platform);
            Files.createDirectories(dir);
            Path target = dir.resolve(fileName);
            if (!Files.isRegularFile(target) || Files.size(target) != bytes.length) {
                Path temp = Files.createTempFile(dir, fileName, ".tmp");
                Files.write(temp, bytes);
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            return target;
        } catch (IOException e) {
            log.error("释放内嵌 sqlite-vec 原生扩展失败: {}", resource, e);
            return null;
        }
    }

    private static String detectPlatform() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        boolean x64 = "amd64".equals(arch) || "x86_64".equals(arch);
        boolean arm64 = "aarch64".equals(arch) || "arm64".equals(arch);
        if (os.contains("win") && x64) {
            return "windows-x86_64";
        }
        if (os.contains("linux") && x64) {
            return "linux-x86_64";
        }
        if (os.contains("linux") && arm64) {
            return "linux-aarch64";
        }
        if ((os.contains("mac") || os.contains("darwin")) && x64) {
            return "macos-x86_64";
        }
        if ((os.contains("mac") || os.contains("darwin")) && arm64) {
            return "macos-aarch64";
        }
        return null;
    }

}
