package cn.net.pap.knowledge.memory.dto;

/**
 * 文件夹增量同步结果。
 *
 * @param added   新增入库文档数
 * @param updated 已变更并重新入库文档数
 * @param skipped 内容未变化跳过的文档数
 * @param removed 磁盘文件消失并删除的文档数
 */
public record SyncResult(int added, int updated, int skipped, int removed) {
}
