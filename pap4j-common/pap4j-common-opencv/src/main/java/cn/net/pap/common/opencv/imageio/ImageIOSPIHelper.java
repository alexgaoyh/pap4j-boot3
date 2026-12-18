package cn.net.pap.common.opencv.imageio;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.spi.IIORegistry;
import javax.imageio.spi.ImageReaderSpi;
import javax.imageio.spi.ImageWriterSpi;
import javax.imageio.spi.ServiceRegistry;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * ImageIO SPI 刷新/清理工具类：用于解决 Web 容器热部署/重新部署后，
 * 全局 {@code IIORegistry} 残留旧 WebApp ClassLoader 的 SPI 导致的图片格式缺失、类加载异常或 ClassLoader 泄漏问题。
 */
public class ImageIOSPIHelper {

    private static final Logger log = LoggerFactory.getLogger(ImageIOSPIHelper.class);

    /**
     * 刷新 ImageIO SPI（通常通过 {@link #initImageIOSPI()} 调用）。
     * <p>
     * 先清理旧/失效 ClassLoader 的 SPI（跳过 JDK 内置、当前应用父级、其它运行中的 WebApp），
     * 再注册当前应用可见的 SPI，并探测当前应用的 ImageReaderSpi，创建失败的会被移除。
     * 线程安全，不依赖调用线程的 ContextClassLoader。
     */
    public static synchronized void refreshImageIOSPI() {
        ClassLoader originalCL = Thread.currentThread().getContextClassLoader();
        ClassLoader currentCL = resolveCurrentClassLoader();
        try {
            // 保证内部 ImageIO.scanForPlugins 等逻辑使用当前应用的 ClassLoader
            Thread.currentThread().setContextClassLoader(currentCL);

            log.info("=== IIORegistry Cache ===");
            dumpRegistryInfo();

            log.info("=== 开始刷新 ImageIO SPI (Sync Mode, ClassLoader={}) ===", getClassLoaderInfo(currentCL));

            IIORegistry registry = IIORegistry.getDefaultInstance();

            // 刷新所有类别的 SPI（Reader / Writer / Transcoder / InputStream / OutputStream）
            Iterator<Class<?>> categories = registry.getCategories();
            while (categories.hasNext()) {
                Class<?> category = categories.next();
                try {
                    refreshCategory(registry, category, currentCL);
                } catch (Throwable t) {
                    log.error("刷新 {} SPI 异常: {}", category.getSimpleName(), t.getMessage(), t);
                }
            }

            // 3. 对当前应用注册的 ImageReaderSpi 做一次实例化探测，提前剔除 createReaderInstance 会失败的 SPI
            //    避免后续 ImageIO.getImageReadersByMIMEType(...).next() 返回 null 导致调用方空指针
            validateCurrentApplicationProviders(registry, currentCL);

            // 4. 验证结果
            verifyAndPrintStatus();

        } catch (Throwable e) {
            log.error("刷新 ImageIO SPI 异常: {}", e.getMessage(), e);
        } finally {
            Thread.currentThread().setContextClassLoader(originalCL);
        }
    }

    /**
     * 初始化 ImageIO SPI（推荐由 Spring 的 ContextRefreshedEvent 监听器在启动/热部署后自动调用）。
     * <p>
     * 等价于先 {@link #cleanupImageIOSPI()} 再 {@link #refreshImageIOSPI()}。线程安全、幂等。
     */
    public static synchronized void initImageIOSPI() {
        log.info("=== 初始化 ImageIO SPI (先清理再刷新) ===");
        cleanupImageIOSPI();
        refreshImageIOSPI();
    }

    /**
     * 清理当前应用 ClassLoader 加载的 ImageIO SPI（可选，卸载/关闭时调用）。
     * <p>
     * 只注销当前应用及其子 ClassLoader 的 SPI，保留 JDK 内置、容器公共 lib 和其它 WebApp 的 SPI，
     * 避免卸载后 WebApp ClassLoader 无法释放。
     */
    public static synchronized void cleanupImageIOSPI() {
        ClassLoader originalCL = Thread.currentThread().getContextClassLoader();
        ClassLoader currentCL = resolveCurrentClassLoader();
        int totalRemoved = 0;
        try {
            Thread.currentThread().setContextClassLoader(currentCL);

            IIORegistry registry = IIORegistry.getDefaultInstance();
            Iterator<Class<?>> categories = registry.getCategories();
            while (categories.hasNext()) {
                Class<?> category = categories.next();
                try {
                    totalRemoved += cleanupCategory(registry, category, currentCL);
                } catch (Throwable t) {
                    log.error("清理 {} SPI 异常: {}", category.getSimpleName(), t.getMessage(), t);
                }
            }
            log.info("=== ImageIO SPI 卸载清理完成: 共注销 {} 个当前应用 ClassLoader 的 SPI ===", totalRemoved);
        } catch (Throwable e) {
            log.error("清理 ImageIO SPI 异常: {}", e.getMessage(), e);
        } finally {
            Thread.currentThread().setContextClassLoader(originalCL);
        }
    }

    /**
     * 解析当前应用应使用的 ClassLoader：
     * 在 Web 容器中优先使用能加载当前工具类的 Webapp ClassLoader，避免启动线程/异步线程 TCCL 不正确时刷新错对象。
     */
    private static ClassLoader resolveCurrentClassLoader() {
        ClassLoader helperCL = ImageIOSPIHelper.class.getClassLoader();
        ClassLoader tccl = Thread.currentThread().getContextClassLoader();
        if (helperCL != null && tccl != null) {
            return isDescendant(tccl, helperCL) ? tccl : helperCL;
        }
        if (helperCL != null) {
            return helperCL;
        }
        if (tccl != null) {
            return tccl;
        }
        return ClassLoader.getSystemClassLoader();
    }

    private static boolean isDescendant(ClassLoader child, ClassLoader ancestor) {
        for (ClassLoader cl = child; cl != null; cl = cl.getParent()) {
            if (cl == ancestor) {
                return true;
            }
        }
        return false;
    }

    /**
     * 判断 provider 的 ClassLoader 是否是当前应用 ClassLoader 或它的父级（如 Tomcat 公共 lib）。
     */
    private static boolean isCurrentOrParentClassLoader(ClassLoader providerCL, ClassLoader currentCL) {
        return isDescendant(currentCL, providerCL);
    }

    /**
     * 判断 provider 的 ClassLoader 是否是其它仍在运行的 WebApp 的 ClassLoader。
     * 通过反射检查 Tomcat WebappClassLoaderBase 的 LifecycleState，避免误删兄弟应用的 SPI。
     * 对非 WebappClassLoader 的其它 ClassLoader 返回 false（例如旧部署遗留的 ClassLoader 会被视为过期）。
     */
    private static boolean isActiveForeignWebappClassLoader(ClassLoader providerCL) {
        if (providerCL == null) {
            return false;
        }
        String clName = providerCL.getClass().getName();
        boolean looksLikeWebappClassLoader = clName.contains("WebappClassLoader");
        if (!looksLikeWebappClassLoader) {
            return false;
        }
        try {
            Method getState = providerCL.getClass().getMethod("getState");
            Object state = getState.invoke(providerCL);
            if (state == null) {
                return false;
            }
            String stateName = state.toString();
            return "STARTED".equals(stateName) || "STARTING".equals(stateName) || "STARTING_PREP".equals(stateName);
        } catch (Throwable t) {
            // 无法判断状态时不删除，避免误伤其它仍在运行的 WebApp
            log.error("无法获取 WebappClassLoader 状态，保守保留其 SPI: " + providerCL.getClass().getName(), t);
            return true;
        }
    }

    /**
     * 通用的刷新逻辑，适用于所有 SPI category
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void refreshCategory(IIORegistry registry, Class<?> category, ClassLoader currentCL) {
        String categoryName = category.getSimpleName();
        log.info("--- 正在处理: {} ---", categoryName);

        // 步骤 A: 扫描当前环境最新的 SPI (这是我们的"白名单")
        Map<String, Object> validNewProviders = new HashMap<>();
        Iterator scanIter = ServiceRegistry.lookupProviders((Class) category, currentCL);
        while (scanIter.hasNext()) {
            Object provider = scanIter.next();
            validNewProviders.put(provider.getClass().getName(), provider);
        }
        log.info("当前环境扫描到可用 SPI 数量: {}", validNewProviders.size());

        // 步骤 B: 清理注册表中"过期"或"不存在"的 SPI
        // 注意：必须先收集要删除的对象，不能在迭代器遍历时直接 deregister，否则会报 ConcurrentModificationException
        List<Object> toDeregister = new ArrayList<>();
        Iterator registeredIter = registry.getServiceProviders((Class) category, false);

        while (registeredIter.hasNext()) {
            Object provider = registeredIter.next();
            String className = provider.getClass().getName();
            ClassLoader providerCL = provider.getClass().getClassLoader();

            // 判断是否是 JDK 自带的 (Bootstrap ClassLoader 加载的为 null)
            // 我们通常不想删除 JDK 核心的 JPEG/PNG 支持，除非你确定要完全重写
            if (providerCL == null) {
                continue; // 跳过 JDK 内部类，安全第一
            }

            boolean isOwnOrParentClassLoader = isCurrentOrParentClassLoader(providerCL, currentCL);
            if (isOwnOrParentClassLoader) {
                // 当前应用或其父级加载的 SPI：只有当前应用扫描不到时才清理（插件被移除）
                if (!validNewProviders.containsKey(className)) {
                    toDeregister.add(provider);
                }
            } else {
                // 其它 ClassLoader 加载的 SPI：
                // 1) 如果是同一容器中其它仍在运行的 WebApp，保留，不能误删兄弟应用的 SPI
                if (isActiveForeignWebappClassLoader(providerCL)) {
                    continue;
                }
                // 2) 旧部署遗留 / 已停止的 ClassLoader，视为过期清理
                toDeregister.add(provider);
                if (validNewProviders.containsKey(className)) {
                    log.info("发现同名但在不同ClassLoader的SPI (视为过期): {}", className);
                }
            }
        }

        // 执行清理
        for (Object p : toDeregister) {
            log.info("清理过期/失效 SPI: {}", p.getClass().getName());
            registry.deregisterServiceProvider(p, (Class) category);
        }

        // 步骤 C: 注册缺失的 SPI
        int addedCount = 0;
        for (Map.Entry<String, Object> entry : validNewProviders.entrySet()) {
            Object provider = entry.getValue();
            // 检查同 Class 的 SPI 是否已经注册 (同一 Class 必然来自同一 ClassLoader)，避免重复替换
            Object existingProvider = registry.getServiceProviderByClass((Class) provider.getClass());

            if (existingProvider == null) {
                registry.registerServiceProvider(provider);
                addedCount++;
                log.info("注册新 SPI: {}", entry.getKey());
            }
        }

        log.info("{} 刷新完毕: 清理了 {} 个, 新增了 {} 个", categoryName, toDeregister.size(), addedCount);
    }

    /**
     * 对当前应用 ClassLoader 注册的 SPI 做一次实例化探测：
     * 如果某个 ImageReaderSpi 的 createReaderInstance 抛异常或返回 null，
     * 则将其从 IIORegistry 移除，避免后续遍历时出现 ImageIO$ImageReaderIterator.next() 返回 null 导致的空指针。
     */
    private static void validateCurrentApplicationProviders(IIORegistry registry, ClassLoader currentCL) {
        validateReaderProviders(registry, currentCL);
    }

    private static void validateReaderProviders(IIORegistry registry, ClassLoader currentCL) {
        List<ImageReaderSpi> toDeregister = new ArrayList<>();
        Iterator<ImageReaderSpi> readerIterator = registry.getServiceProviders(ImageReaderSpi.class, false);
        while (readerIterator.hasNext()) {
            ImageReaderSpi spi = readerIterator.next();
            ClassLoader providerCL = spi.getClass().getClassLoader();
            // 只验证当前应用 ClassLoader（及其子 ClassLoader）加载的 SPI，避免触碰 JDK 内置/父级/兄弟应用的 SPI
            if (providerCL == null || !isDescendant(providerCL, currentCL)) {
                continue;
            }
            ImageReader reader = null;
            try {
                reader = spi.createReaderInstance();
                if (reader == null) {
                    log.error("ImageReaderSpi 实例化验证失败，createReaderInstance() 返回 null，已从 IIORegistry 移除: {}",
                            spi.getClass().getName());
                    toDeregister.add(spi);
                }
            } catch (Throwable t) {
                log.error("ImageReaderSpi 实例化验证失败，已从 IIORegistry 移除: {} - {}",
                        spi.getClass().getName(), t.getMessage(), t);
                toDeregister.add(spi);
            } finally {
                if (reader != null) {
                    try {
                        reader.dispose();
                    } catch (Throwable t) {
                        log.error("ImageReader dispose 异常(忽略): " + reader.getClass().getName(), t);
                    }
                }
            }
        }
        for (ImageReaderSpi spi : toDeregister) {
            registry.deregisterServiceProvider(spi, ImageReaderSpi.class);
        }
        if (!toDeregister.isEmpty()) {
            log.warn("已清理 {} 个无法实例化 ImageReader 的 SPI", toDeregister.size());
        }
    }

    /**
     * 清理指定 category 中由当前应用 ClassLoader（及其子 ClassLoader）加载的 SPI
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static int cleanupCategory(IIORegistry registry, Class<?> category, ClassLoader currentCL) {
        List<Object> toDeregister = new ArrayList<>();
        Iterator registeredIter = registry.getServiceProviders((Class) category, false);
        while (registeredIter.hasNext()) {
            Object provider = registeredIter.next();
            ClassLoader providerCL = provider.getClass().getClassLoader();
            if (providerCL == null) {
                continue; // JDK 内置
            }
            // providerCL == currentCL 或 providerCL 是 currentCL 的子 ClassLoader
            if (isDescendant(providerCL, currentCL)) {
                toDeregister.add(provider);
            }
        }
        for (Object p : toDeregister) {
            registry.deregisterServiceProvider(p, (Class) category);
        }
        if (!toDeregister.isEmpty()) {
            log.info("{} 卸载清理: 注销 {} 个 SPI", category.getSimpleName(), toDeregister.size());
        }
        return toDeregister.size();
    }

    /**
     * 验证并打印状态
     */
    private static void verifyAndPrintStatus() {
        log.info("=== 最终状态验证 ===");

        String[] readers = ImageIO.getReaderFormatNames();
        String[] writers = ImageIO.getWriterFormatNames();

        log.info("可用 Reader 格式 ({}): {}", readers.length, Arrays.toString(readers));
        log.info("可用 Writer 格式 ({}): {}", writers.length, Arrays.toString(writers));

        if (readers.length == 0) log.warn("警告: 没有检测到任何图片读取器！");
        if (writers.length == 0) log.warn("警告: 没有检测到任何图片写入器！");

        // 简单的功能性验证 (可选)
        // 验证是否包含常见的 WebP 或 TIFF (如果你的项目依赖这些)
        // if (!Arrays.asList(readers).contains("webp")) { ... }
    }

    /**
     * 输出 IIORegistry 注册信息诊断日志。
     */
    public static void dumpRegistryInfo() {
        IIORegistry registry = IIORegistry.getDefaultInstance();

        log.info("=== IIORegistry Diagnostic ===");

        // 统计ImageReaderSpi数量
        int readerCount = 0;
        Iterator<ImageReaderSpi> readerIterator = registry.getServiceProviders(ImageReaderSpi.class, true);

        List<ImageReaderSpi> readerSpis = new ArrayList<>();
        while (readerIterator.hasNext()) {
            ImageReaderSpi spi = readerIterator.next();
            readerSpis.add(spi);
            readerCount++;
        }

        log.info("Total ImageReaderSpi: {}", readerCount);

        // 打印详细信息
        for (ImageReaderSpi spi : readerSpis) {
            log.info("  - {} (Loader: {})", spi.getClass().getName(), getClassLoaderInfo(spi.getClass().getClassLoader()));
        }

        // 同样处理ImageWriterSpi
        log.info("ImageWriterSpi Providers:");
        Iterator<ImageWriterSpi> writerIterator = registry.getServiceProviders(ImageWriterSpi.class, true);

        while (writerIterator.hasNext()) {
            ImageWriterSpi spi = writerIterator.next();
            log.info("  - {} (Loader: {})", spi.getClass().getName(), getClassLoaderInfo(spi.getClass().getClassLoader()));
        }
    }

    private static String getClassLoaderInfo(ClassLoader loader) {
        if (loader == null) {
            return "BootstrapClassLoader";
        }
        return loader.getClass().getName() + "@" + Integer.toHexString(loader.hashCode());
    }

}