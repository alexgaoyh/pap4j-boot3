package cn.net.pap.knowledge.memory.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * 跨协作类共享的纯函数工具。
 */
final class MemorySupport {

    private static final Logger log = LoggerFactory.getLogger(MemorySupport.class);

    private MemorySupport() {
    }

    /**
     * 统一换行符为 \n，作为原文快照保存。
     *
     * @param text 原文
     * @return 归一化文本
     */
    static String normalizeContent(String text) {
        if (text == null) {
            return "";
        }
        return text.replace("\r\n", "\n").replace('\r', '\n');
    }

    /**
     * 计算文本 SHA-256 指纹。
     *
     * @param text 文本
     * @return 十六进制指纹
     */
    static String sha256(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            log.error("当前 JVM 不支持 SHA-256", e);
            throw new IllegalStateException("当前 JVM 不支持 SHA-256", e);
        }
    }

}
