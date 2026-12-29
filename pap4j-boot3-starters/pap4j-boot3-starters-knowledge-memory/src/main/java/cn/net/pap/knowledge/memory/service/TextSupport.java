package cn.net.pap.knowledge.memory.service;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 文本相似度与确定性压缩摘要工具。
 */
final class TextSupport {

    private static final int SHINGLE_SIZE = 3;
    private static final Pattern TOKEN_PATTERN = Pattern.compile("[a-z0-9_]+|[\\u4e00-\\u9fff]");

    private TextSupport() {
    }

    /**
     * 词元 3-gram Jaccard 相似度，用于判定两个知识点是否表达同一结论。
     *
     * @param text 文本
     * @return 词元 3-gram 集合
     */
    static Set<String> textShingles(String text) {
        Matcher matcher = TOKEN_PATTERN.matcher(text.toLowerCase(Locale.ROOT));
        List<String> tokens = new ArrayList<>();
        while (matcher.find()) {
            tokens.add(matcher.group());
        }
        Set<String> shingles = new HashSet<>();
        if (tokens.isEmpty()) {
            return shingles;
        }
        if (tokens.size() < SHINGLE_SIZE) {
            shingles.add(String.join(" ", tokens));
            return shingles;
        }
        for (int i = 0; i + SHINGLE_SIZE <= tokens.size(); i++) {
            shingles.add(String.join(" ", tokens.subList(i, i + SHINGLE_SIZE)));
        }
        return shingles;
    }

    /**
     * 计算两个集合的 Jaccard 相似度。
     *
     * @param setA 集合 A
     * @param setB 集合 B
     * @return 相似度 [0,1]
     */
    static double jaccard(Set<String> setA, Set<String> setB) {
        if (setA.isEmpty() || setB.isEmpty()) {
            return 0.0d;
        }
        int intersection = 0;
        for (String item : setA) {
            if (setB.contains(item)) {
                intersection++;
            }
        }
        int union = setA.size() + setB.size() - intersection;
        return union == 0 ? 0.0d : (double) intersection / union;
    }

    /**
     * 默认确定性抽取式摘要器：按句子切分后以词元 3-gram 频率评分，高分优先选入并返回原文顺序拼接，
     * 保证输出非空且不超过 maxChars。
     *
     * @param texts    源知识点文本列表
     * @param maxChars 最大字符数
     * @return 摘要文本
     */
    static String defaultSummarize(List<String> texts, int maxChars) {
        List<String> sentences = new ArrayList<>();
        for (String text : texts) {
            if (text == null) {
                continue;
            }
            boolean added = false;
            for (String part : text.split("[。！？!?；;\\n]+")) {
                String trimmed = part.trim();
                if (!trimmed.isEmpty()) {
                    sentences.add(trimmed);
                    added = true;
                }
            }
            if (!added) {
                String trimmed = text.trim();
                if (!trimmed.isEmpty()) {
                    sentences.add(trimmed);
                }
            }
        }
        if (sentences.isEmpty()) {
            return "";
        }
        Map<String, Integer> frequency = new LinkedHashMap<>();
        List<Set<String>> shingleSets = new ArrayList<>(sentences.size());
        for (String sentence : sentences) {
            Set<String> shingles = textShingles(sentence);
            shingleSets.add(shingles);
            for (String shingle : shingles) {
                frequency.merge(shingle, 1, Integer::sum);
            }
        }
        double[] scores = new double[sentences.size()];
        List<Integer> order = new ArrayList<>(sentences.size());
        for (int i = 0; i < sentences.size(); i++) {
            order.add(i);
            double score = 0.0d;
            for (String shingle : shingleSets.get(i)) {
                score += frequency.getOrDefault(shingle, 0);
            }
            scores[i] = score;
        }
        order.sort((a, b) -> {
            int cmp = Double.compare(scores[b], scores[a]);
            return cmp != 0 ? cmp : Integer.compare(a, b);
        });
        boolean[] chosen = new boolean[sentences.size()];
        int totalLength = 0;
        int chosenCount = 0;
        for (Integer index : order) {
            String sentence = sentences.get(index);
            int separator = chosenCount > 0 ? 1 : 0;
            if (totalLength + separator + sentence.length() <= maxChars) {
                chosen[index] = true;
                totalLength += separator + sentence.length();
                chosenCount++;
            }
        }
        if (chosenCount == 0) {
            String fallback = sentences.get(order.get(0));
            return fallback.length() <= maxChars ? fallback : fallback.substring(0, maxChars);
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < sentences.size(); i++) {
            if (!chosen[i]) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append('\n');
            }
            sb.append(sentences.get(i));
        }
        String result = sb.toString();
        return result.length() <= maxChars ? result : result.substring(0, maxChars);
    }

}
