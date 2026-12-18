package cn.net.pap.elasticsearch.util;

import cn.net.pap.elasticsearch.dto.EsSearchRequest;
import cn.net.pap.elasticsearch.dto.EsSearchResult;
import net.sourceforge.pinyin4j.PinyinHelper;
import net.sourceforge.pinyin4j.format.HanyuPinyinCaseType;
import net.sourceforge.pinyin4j.format.HanyuPinyinOutputFormat;
import net.sourceforge.pinyin4j.format.HanyuPinyinToneType;
import net.sourceforge.pinyin4j.format.HanyuPinyinVCharType;
import net.sourceforge.pinyin4j.format.exception.BadHanyuPinyinOutputFormatCombination;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 查询结果拼音高亮补充器。
 * <p>
 * 从请求中识别被查询的 {@code xxx.pinyin} 字段并推导出原文展示字段 {@code xxx}；
 * 仅当 ES 未返回该展示字段高亮时，使用用户原词与原文做逐字拼音对齐并补齐高亮，
 * 同时保持 HitRow.highlight 与 rows[i].highlight 结构一致。
 * </p>
 */
public final class PinyinHighlightSupport {

    private static final String PINYIN_FIELD_SUFFIX = ".pinyin";

    private PinyinHighlightSupport() {
    }

    /**
     * 拼音转换扩展点，由业务侧按需实现。
     */
    @FunctionalInterface
    public interface PinyinConverter {

        /**
         * 获取单个字符的所有可能拼音（小写、无声调）。
         *
         * @param c 字符
         * @return 拼音集合；非中文字符返回空集合
         */
        Set<String> toPinyin(char c);
    }

    /**
     * 基于 pinyin4j 的默认拼音转换器实现。
     */
    public static class Pinyin4jConverter implements PinyinConverter {

        private static final HanyuPinyinOutputFormat FORMAT = new HanyuPinyinOutputFormat();

        static {
            FORMAT.setCaseType(HanyuPinyinCaseType.LOWERCASE);
            FORMAT.setToneType(HanyuPinyinToneType.WITHOUT_TONE);
            FORMAT.setVCharType(HanyuPinyinVCharType.WITH_V);
        }

        @Override
        public Set<String> toPinyin(char c) {
            try {
                String[] arr = PinyinHelper.toHanyuPinyinStringArray(c, FORMAT);
                if (arr == null || arr.length == 0) {
                    return Set.of();
                }
                return new LinkedHashSet<>(Arrays.asList(arr));
            } catch (BadHanyuPinyinOutputFormatCombination ignored) {
                return Set.of();
            }
        }
    }

    /**
     * 在 ES 检索完成后补充拼音高亮。
     *
     * @param request   检索入参（提供 keyword 与 keywordFields / conditions）
     * @param result    ES 检索结果
     * @param converter 拼音转换器
     */
    public static void supplement(EsSearchRequest request, EsSearchResult result, PinyinConverter converter) {
        if (request == null || result == null || converter == null) {
            return;
        }
        String keyword = request.getKeyword();
        if (keyword == null || keyword.isEmpty() || result.getHitRows() == null) {
            return;
        }
        Set<String> displayFields = resolveDisplayFields(request);
        if (displayFields.isEmpty()) {
            return;
        }

        for (int i = 0; i < result.getHitRows().size(); i++) {
            EsSearchResult.HitRow hit = result.getHitRows().get(i);
            Map<String, List<String>> highlight = buildHitHighlight(keyword, hit, displayFields, converter);
            if (highlight == null) {
                continue;
            }
            hit.setHighlight(highlight);
            syncRowHighlight(result, i, highlight);
        }
    }

    private static Map<String, List<String>> buildHitHighlight(String keyword, EsSearchResult.HitRow hit, Set<String> displayFields, PinyinConverter converter) {
        Map<String, Object> source = hit.getSource();
        if (source == null) {
            return null;
        }

        Map<String, List<String>> highlight = hit.getHighlight() == null ? new LinkedHashMap<>() : new LinkedHashMap<>(hit.getHighlight());
        boolean changed = false;
        for (String field : displayFields) {
            if (highlight.containsKey(field)) {
                continue;
            }
            Object value = source.get(field);
            if (!(value instanceof String text)) {
                continue;
            }
            String html = highlightText(keyword, text, converter);
            if (html != null) {
                highlight.put(field, List.of(html));
                changed = true;
            }
        }
        return changed ? highlight : null;
    }

    private static void syncRowHighlight(EsSearchResult result, int index, Map<String, List<String>> highlight) {
        if (result.getRows() != null && index < result.getRows().size()) {
            result.getRows().get(index).put("highlight", highlight);
        }
    }

    /**
     * 按字符拼音对齐，在原文命中的字符上套用 {@code <em>} 标签。
     */
    private static String highlightText(String query, String source, PinyinConverter converter) {
        List<Set<String>> queryPy = toPinyinSets(query, converter);
        List<Set<String>> sourcePy = toPinyinSets(source, converter);

        boolean[] marked = new boolean[source.length()];
        int matchedStart = -1;
        if (queryPy.isEmpty() || queryPy.size() > sourcePy.size()) {
            return null;
        }

        for (int start = 0; start + queryPy.size() <= sourcePy.size(); start++) {
            if (matchesAt(queryPy, sourcePy, start)) {
                matchedStart = start;
                for (int i = 0; i < queryPy.size(); i++) {
                    marked[start + i] = true;
                }
                break;
            }
        }
        if (matchedStart < 0) {
            return null;
        }

        StringBuilder sb = new StringBuilder();
        int i = 0;
        while (i < source.length()) {
            if (!marked[i]) {
                sb.append(escape(String.valueOf(source.charAt(i))));
                i++;
                continue;
            }
            int end = i;
            while (end < source.length() && marked[end]) {
                end++;
            }
            sb.append("<em>").append(escape(source.substring(i, end))).append("</em>");
            i = end;
        }
        return sb.toString();
    }

    private static boolean matchesAt(List<Set<String>> queryPy, List<Set<String>> sourcePy, int start) {
        for (int i = 0; i < queryPy.size(); i++) {
            if (Collections.disjoint(queryPy.get(i), sourcePy.get(start + i))) {
                return false;
            }
        }
        return true;
    }

    private static List<Set<String>> toPinyinSets(String text, PinyinConverter converter) {
        List<Set<String>> list = new ArrayList<>(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            Set<String> py = converter.toPinyin(c);
            if (py == null || py.isEmpty()) {
                py = Set.of(String.valueOf(c).toLowerCase(Locale.ROOT));
            }
            list.add(py);
        }
        return list;
    }

    private static String escape(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private static Set<String> resolveDisplayFields(EsSearchRequest request) {
        Set<String> displayFields = new LinkedHashSet<>();
        addDisplayFields(request.getKeywordFields(), displayFields);
        if (request.getConditions() != null) {
            request.getConditions().stream().filter(Objects::nonNull).map(EsSearchRequest.Condition::getField).forEach(field -> addDisplayField(field, displayFields));
        }
        return displayFields;
    }

    private static void addDisplayFields(List<String> fields, Set<String> displayFields) {
        if (fields != null) {
            fields.forEach(field -> addDisplayField(field, displayFields));
        }
    }

    private static void addDisplayField(String field, Set<String> displayFields) {
        if (field == null) {
            return;
        }
        String cleaned = field.trim();
        int boostIndex = cleaned.indexOf('^');
        if (boostIndex > 0) {
            cleaned = cleaned.substring(0, boostIndex);
        }
        if (cleaned.endsWith(PINYIN_FIELD_SUFFIX)) {
            displayFields.add(cleaned.substring(0, cleaned.length() - PINYIN_FIELD_SUFFIX.length()));
        }
    }
}
