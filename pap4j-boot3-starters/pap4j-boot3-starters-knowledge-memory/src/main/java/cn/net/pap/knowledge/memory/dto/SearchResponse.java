package cn.net.pap.knowledge.memory.dto;

import java.util.List;

/**
 * 带检索日志的检索响应。
 *
 * @param logId 本次检索日志主键
 * @param hits  检索命中列表
 */
public record SearchResponse(long logId, List<KbHit> hits) {
}
