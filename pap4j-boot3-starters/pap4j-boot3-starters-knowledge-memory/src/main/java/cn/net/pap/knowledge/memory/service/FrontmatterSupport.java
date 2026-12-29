package cn.net.pap.knowledge.memory.service;

/**
 * 文档 frontmatter 解析辅助。
 */
final class FrontmatterSupport {

    private FrontmatterSupport() {
    }

    /**
     * 提取以 --- 包裹的 frontmatter 块内容。
     *
     * @param content 归一化后的文档全文
     * @return frontmatter 块内容，不存在时返回 null
     */
    static String extractFrontmatterBlock(String content) {
        if (content == null || !content.startsWith("---")) {
            return null;
        }
        int firstLineEnd = content.indexOf('\n');
        if (firstLineEnd < 0) {
            return null;
        }
        int blockEnd = content.indexOf("\n---", firstLineEnd);
        if (blockEnd < 0) {
            return null;
        }
        return content.substring(firstLineEnd + 1, blockEnd);
    }

}
