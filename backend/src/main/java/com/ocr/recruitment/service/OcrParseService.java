package com.ocr.recruitment.service;

import com.benjaminwan.ocrlibrary.OcrResult;
import com.benjaminwan.ocrlibrary.TextBlock;
import com.ocr.recruitment.config.AppProperties;
import com.ocr.recruitment.model.CandidateCard;
import io.github.mymonstercat.Model;
import io.github.mymonstercat.ocr.InferenceEngine;
import io.github.mymonstercat.ocr.config.HardwareConfig;
import io.github.mymonstercat.ocr.config.ParamConfig;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * OCR 识别与文本结构化解析。
 * 支持单卡片 OCR 和整面板按 Y 坐标分组两种模式。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OcrParseService {

    private final AppProperties appProperties;

    private InferenceEngine ocrEngine;
    private ParamConfig paramConfig;

    /** 时间用冒号/点号；不用 `-`，避免把薪资「300-500」误识别为时间 */
    private static final Pattern TIME_PATTERN = Pattern.compile("(?<!\\d)(\\d{1,2})[:.](\\d{2})(?!\\d)");
    private static final Pattern TIME_HYPHEN = Pattern.compile("(?<!\\d)(\\d{1,2})-(\\d{2})(?!\\d)");
    private static final Pattern TIME_EXACT = Pattern.compile("^\\d{1,2}[:.]\\d{2}$");
    /** OCR 漏掉冒号时「14:38」→「1438」，仅匹配行首/行尾或整行，避免误伤正文数字 */
    private static final Pattern TIME_COMPACT_START = Pattern.compile("^(\\d{1,2})(\\d{2})(?=[\\u4e00-\\u9fa5])");
    private static final Pattern TIME_COMPACT_END = Pattern.compile("(?<!\\d)(\\d{1,2})(\\d{2})$");
    private static final Pattern TIME_COMPACT_EXACT = Pattern.compile("^\\d{3,4}$");
    private static final Pattern RELATIVE_TIME_PATTERN = Pattern.compile("^(昨天|刚刚|\\d+分钟前|\\d+小时前|前天)$");
    /** 职位关键词（容忍 OCR 把「馆」识成「信/情/填」等） */
    private static final Pattern JOB_FUZZY = Pattern.compile("自拍[馆信情督填]?前台[^包]*包吃住?");

    /** 姓名：在「自拍」职位关键词之前 */
    private static final Pattern NAME_FUZZY = Pattern.compile(
            "([\\u4e00-\\u9fa5][\\u4e00-\\u9fa5·.]{0,3}(?:女士|先生)?)(?=自拍)");
    /** 切分偏移时姓名落在消息开头，如「吴女士 地址在哪」 */
    private static final Pattern NAME_LEADING_MESSAGE = Pattern.compile(
            "^([\\u4e00-\\u9fa5][\\u4e00-\\u9fa5·.]{0,4}(?:女士|先生)?)\\s+(.+)$");

    /** 列表 UI 噪声文本，不应进入候选人字段 */
    private static final Pattern UI_NOISE = Pattern.compile(
            "^(全部|未读|批量|更多|沟通中|已约面|没有更多了|新招呼.*|自拍馆前台日结.*武汉.*)$");

    @PostConstruct
    public void init() {
        HardwareConfig hardwareConfig = new HardwareConfig(appProperties.getOcrCpuThreads(), -1);
        ocrEngine = InferenceEngine.getInstance(Model.ONNX_PPOCR_V4, hardwareConfig);
        paramConfig = ParamConfig.getDefaultConfig();
        paramConfig.setDoAngle(true);
        paramConfig.setMostAngle(true);
        // 卡片图较小，padding 过大时会混入上下相邻卡片文字
        paramConfig.setPadding(0);
        log.info("RapidOCR 引擎初始化完成，CPU 线程数={}", appProperties.getOcrCpuThreads());
    }

    public CandidateCard parseCard(Path cardImagePath, int unreadFromBadge) {
        boolean hasBadge = unreadFromBadge > 0;
        OcrResult result = ocrEngine.runOcr(cardImagePath.toString(), paramConfig);
        List<ParsedLine> lines = toSortedLines(result.getTextBlocks());
        if (lines.isEmpty()) {
            return emptyCard(unreadFromBadge);
        }

        String merged = lines.stream().map(ParsedLine::text).reduce("", String::concat);
        merged = normalizeOcrErrors(stripUiPrefix(merged));
        if (merged.length() > 4) {
            return parseCombinedLine(merged, unreadFromBadge);
        }

        CandidateCard card = mapToCandidateCard(lines, unreadFromBadge);
        if (unreadFromBadge > 0) {
            card.setUnreadCount(unreadFromBadge);
            card.setHasUnreadBadge(true);
        }
        return card;
    }

    /**
     * OCR 读取红色角标内的白色数字（1~99）
     */
    public int readBadgeNumber(Path badgeImagePath) {
        OcrResult result = ocrEngine.runOcr(badgeImagePath.toString(), paramConfig);
        if (result.getTextBlocks() == null) {
            return 1;
        }
        for (TextBlock block : result.getTextBlocks()) {
            String t = block.getText().trim().replaceAll("\\D", "");
            if (!t.isEmpty()) {
                try {
                    int n = Integer.parseInt(t);
                    if (n >= 1 && n <= 99) {
                        return n;
                    }
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return 1;
    }

    /** 修正常见 OCR 误识字 */
    private String normalizeOcrErrors(String text) {
        return text
                .replace("自拍信", "自拍馆")
                .replace("自拍情", "自拍馆")
                .replace("自拍督", "自拍馆")
                .replace("自拍填", "自拍馆")
                .replace("日结30+", "日结300-500+");
    }

    private String extractName(String text) {
        Matcher m = NAME_FUZZY.matcher(text);
        if (m.find()) {
            return m.group(1);
        }
        return null;
    }

    private String extractJobTitle(String text) {
        Matcher m = JOB_FUZZY.matcher(text);
        if (m.find()) {
            return m.group();
        }
        return null;
    }

    private String stripUiPrefix(String text) {
        Matcher m = NAME_FUZZY.matcher(text);
        if (m.find()) {
            text = text.substring(m.start());
        }
        return text
                .replace("全部", "").replace("未读", "").replace("批量", "")
                .replace("新招呼", "").replace("沟通中", "").replace("已约面", "").replace("更多", "")
                .replace("没有更多了", "")
                .trim();
    }

    /**
     * 整面板 OCR + 按 Y 坐标聚类（卡片切割失败时的兜底方案）。
     * 每个聚类对应一位候选人。
     */
    public List<CandidateCard> parsePanelByCoordinates(Path panelPath, List<UnreadBadgeInfo> badges) {
        OcrResult result = ocrEngine.runOcr(panelPath.toString(), paramConfig);
        List<ParsedLine> lines = toSortedLines(result.getTextBlocks()).stream()
                .filter(l -> !isUiNoise(l.text()))
                .toList();

        if (lines.isEmpty()) {
            return List.of();
        }

        List<List<ParsedLine>> clusters = clusterByY(lines, appProperties.getCardClusterGapPx());
        List<CandidateCard> cards = new ArrayList<>();

        for (List<ParsedLine> cluster : clusters) {
            if (cluster.isEmpty()) {
                continue;
            }
            double clusterTop = cluster.stream().mapToDouble(ParsedLine::topY).min().orElse(0);
            double clusterBottom = cluster.stream().mapToDouble(ParsedLine::bottomY).max().orElse(0);
            int unreadCount = badges.stream()
                    .filter(b -> b.getCenterY() >= clusterTop && b.getCenterY() <= clusterBottom + 10)
                    .mapToInt(UnreadBadgeInfo::getUnreadCount)
                    .max().orElse(0);
            CandidateCard card = mapToCandidateCard(cluster, unreadCount);
            if (card.getName() != null || card.getMessageTime() != null || card.getLastMessage() != null) {
                cards.add(card);
            }
        }

        log.info("面板坐标分组识别出 {} 位候选人", cards.size());
        return cards;
    }

    private List<ParsedLine> toSortedLines(List<TextBlock> blocks) {
        if (blocks == null || blocks.isEmpty()) {
            return List.of();
        }
        return blocks.stream()
                .map(this::toParsedLine)
                .sorted(Comparator.comparingDouble(ParsedLine::topY).thenComparingDouble(ParsedLine::leftX))
                .toList();
    }

    private ParsedLine toParsedLine(TextBlock block) {
        String text = block.getText().trim();
        var points = block.getBoxPoint();
        double topY = points.stream().mapToDouble(p -> p.getY()).min().orElse(0);
        double bottomY = points.stream().mapToDouble(p -> p.getY()).max().orElse(topY);
        double leftX = points.stream().mapToDouble(p -> p.getX()).min().orElse(0);
        double rightX = points.stream().mapToDouble(p -> p.getX()).max().orElse(leftX);
        return new ParsedLine(text, topY, bottomY, leftX, rightX);
    }

    private List<List<ParsedLine>> clusterByY(List<ParsedLine> lines, int gapThreshold) {
        List<List<ParsedLine>> clusters = new ArrayList<>();
        List<ParsedLine> current = new ArrayList<>();
        double lastBottom = -1;

        for (ParsedLine line : lines) {
            if (lastBottom >= 0 && line.topY() - lastBottom > gapThreshold) {
                if (!current.isEmpty()) {
                    clusters.add(new ArrayList<>(current));
                    current.clear();
                }
            }
            current.add(line);
            lastBottom = Math.max(lastBottom, line.bottomY());
        }
        if (!current.isEmpty()) {
            clusters.add(current);
        }
        return clusters;
    }

    private boolean isUiNoise(String text) {
        if (text == null || text.isBlank()) {
            return true;
        }
        String t = text.trim();
        if (UI_NOISE.matcher(t).matches()) {
            return true;
        }
        // 顶部 Tab 合并识别的大段 UI 文本
        return t.contains("新招呼") && t.contains("沟通中") && t.contains("已约面");
    }

    private CandidateCard mapToCandidateCard(List<ParsedLine> lines, int unreadFromBadge) {
        String name = null;
        String jobTitle = null;
        String lastMessage = null;
        String messageTime = null;

        String merged = lines.stream().map(ParsedLine::text).reduce("", String::concat);
        merged = normalizeOcrErrors(stripUiPrefix(merged));
        if (merged.length() > 6) {
            return parseCombinedLine(merged, unreadFromBadge);
        }

        List<String> messageParts = new ArrayList<>();

        for (ParsedLine line : lines) {
            String text = line.text();
            if (isUiNoise(text)) {
                continue;
            }

            if (TIME_EXACT.matcher(text).matches()) {
                messageTime = normalizeTime(text);
                continue;
            }
            if (TIME_COMPACT_EXACT.matcher(text).matches()) {
                String compact = tryParseCompactTime(text);
                if (compact != null) {
                    messageTime = compact;
                    continue;
                }
            }
            if (RELATIVE_TIME_PATTERN.matcher(text).matches()) {
                messageTime = text;
                continue;
            }

            Matcher nameMatcher = NAME_FUZZY.matcher(text);
            if (name == null && nameMatcher.find()) {
                name = nameMatcher.group(1);
                continue;
            }

            Matcher jobMatcher = JOB_FUZZY.matcher(text);
            if (jobTitle == null && jobMatcher.find()) {
                jobTitle = jobMatcher.group();
                continue;
            }

            messageParts.add(text);
        }

        if (lastMessage == null && !messageParts.isEmpty()) {
            lastMessage = String.join(" ", messageParts);
        }

        if (messageTime == null) {
            for (ParsedLine line : lines) {
                Matcher m = TIME_PATTERN.matcher(line.text());
                if (m.find()) {
                    messageTime = normalizeTime(m.group());
                    break;
                }
            }
        }

        if (messageTime == null && lastMessage != null) {
            messageTime = extractCompactTimeFromText(lastMessage);
            if (messageTime != null) {
                lastMessage = stripCompactTimes(lastMessage).trim();
            }
        }

        if (name == null && lastMessage != null) {
            NamePeel peeled = tryPeelLeadingName(lastMessage);
            if (peeled != null) {
                name = peeled.name();
                lastMessage = peeled.message();
            }
        }

        boolean hasUnread = unreadFromBadge > 0;
        return CandidateCard.builder()
                .name(name)
                .jobTitle(jobTitle)
                .lastMessage(lastMessage)
                .messageTime(messageTime)
                .unreadCount(unreadFromBadge)
                .hasUnreadBadge(hasUnread)
                .build();
    }

    private CandidateCard parseCombinedLine(String text, int unreadFromBadge) {
        text = normalizeOcrErrors(stripUiPrefix(text));

        String messageTime = extractLastMessageTime(text);
        text = stripMessageTimes(text).trim();

        String name = extractName(text);
        if (name != null) {
            text = text.replaceFirst(Pattern.quote(name), "").trim();
        }

        String jobTitle = extractJobTitle(text);
        String lastMessage = null;
        if (jobTitle != null) {
            text = text.replaceFirst(Pattern.quote(jobTitle), "").trim();
            lastMessage = text.isEmpty() ? null : text;
        } else if (!text.isEmpty()) {
            lastMessage = text;
        }

        if (lastMessage != null) {
            if (messageTime == null) {
                messageTime = extractCompactTimeFromText(lastMessage);
            }
            if (messageTime != null) {
                lastMessage = stripCompactTimes(lastMessage).trim();
                if (lastMessage.isEmpty()) {
                    lastMessage = null;
                }
            }
        }

        if (name == null && lastMessage != null) {
            NamePeel peeled = tryPeelLeadingName(lastMessage);
            if (peeled != null) {
                name = peeled.name();
                lastMessage = peeled.message();
            }
        }

        boolean hasUnread = unreadFromBadge > 0;
        return CandidateCard.builder()
                .name(name)
                .jobTitle(jobTitle)
                .lastMessage(lastMessage)
                .messageTime(messageTime)
                .unreadCount(unreadFromBadge)
                .hasUnreadBadge(hasUnread)
                .build();
    }

    private NamePeel tryPeelLeadingName(String lastMessage) {
        if (lastMessage == null || lastMessage.isBlank()) {
            return null;
        }
        Matcher matcher = NAME_LEADING_MESSAGE.matcher(lastMessage.trim());
        if (!matcher.matches()) {
            return null;
        }
        String candidate = matcher.group(1);
        if (!looksLikePersonName(candidate)) {
            return null;
        }
        return new NamePeel(candidate, matcher.group(2).trim());
    }

    private boolean looksLikePersonName(String candidate) {
        if (candidate == null || candidate.isBlank()) {
            return false;
        }
        if (candidate.endsWith("女士") || candidate.endsWith("先生")) {
            return true;
        }
        if (candidate.length() >= 3 && candidate.length() <= 5) {
            return true;
        }
        if (candidate.length() == 2) {
            char second = candidate.charAt(1);
            return second != '生' && second != '的' && second != '点'
                    && second != '好' && second != '以';
        }
        return false;
    }

    private record NamePeel(String name, String message) {}

    private String extractLastMessageTime(String text) {
        String messageTime = null;
        Matcher colonMatcher = TIME_PATTERN.matcher(text);
        while (colonMatcher.find()) {
            messageTime = normalizeTime(colonMatcher.group());
        }
        if (messageTime == null) {
            Matcher hyphenMatcher = TIME_HYPHEN.matcher(text);
            while (hyphenMatcher.find()) {
                int hour = Integer.parseInt(hyphenMatcher.group(1));
                int minute = Integer.parseInt(hyphenMatcher.group(2));
                if (isValidClockTime(hour, minute)) {
                    messageTime = formatClockTime(hour, minute);
                }
            }
        }
        if (messageTime == null) {
            messageTime = extractCompactTimeFromText(text);
        }
        return messageTime;
    }

    private String stripMessageTimes(String text) {
        text = TIME_PATTERN.matcher(text).replaceAll("");
        Matcher hyphenMatcher = TIME_HYPHEN.matcher(text);
        StringBuffer sb = new StringBuffer();
        while (hyphenMatcher.find()) {
            int hour = Integer.parseInt(hyphenMatcher.group(1));
            int minute = Integer.parseInt(hyphenMatcher.group(2));
            if (isValidClockTime(hour, minute)) {
                hyphenMatcher.appendReplacement(sb, "");
            } else {
                hyphenMatcher.appendReplacement(sb, Matcher.quoteReplacement(hyphenMatcher.group()));
            }
        }
        hyphenMatcher.appendTail(sb);
        return stripCompactTimes(sb.toString());
    }

    private String extractCompactTimeFromText(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        Matcher endMatcher = TIME_COMPACT_END.matcher(text);
        if (endMatcher.find()) {
            String parsed = tryParseCompactTime(endMatcher.group(1) + endMatcher.group(2));
            if (parsed != null) {
                return parsed;
            }
        }
        Matcher startMatcher = TIME_COMPACT_START.matcher(text);
        if (startMatcher.find()) {
            return tryParseCompactTime(startMatcher.group(1) + startMatcher.group(2));
        }
        return null;
    }

    private String stripCompactTimes(String text) {
        if (text == null || text.isBlank()) {
            return text;
        }
        text = TIME_COMPACT_END.matcher(text).replaceAll(m -> {
            String parsed = tryParseCompactTime(m.group(1) + m.group(2));
            return parsed != null ? "" : m.group();
        });
        text = TIME_COMPACT_START.matcher(text).replaceAll(m -> {
            String parsed = tryParseCompactTime(m.group(1) + m.group(2));
            return parsed != null ? "" : m.group();
        });
        return text;
    }

    private String tryParseCompactTime(String digits) {
        if (digits == null || digits.length() < 3 || digits.length() > 4) {
            return null;
        }
        int hour = Integer.parseInt(digits.substring(0, digits.length() - 2));
        int minute = Integer.parseInt(digits.substring(digits.length() - 2));
        if (!isValidClockTime(hour, minute)) {
            return null;
        }
        return formatClockTime(hour, minute);
    }

    private boolean isValidClockTime(int hour, int minute) {
        return hour >= 0 && hour <= 23 && minute >= 0 && minute <= 59;
    }

    private String formatClockTime(int hour, int minute) {
        return hour + ":" + String.format("%02d", minute);
    }

    private String normalizeTime(String raw) {
        if (raw == null) {
            return null;
        }
        Matcher m = Pattern.compile("(\\d{1,2})[:.](\\d{2})").matcher(raw);
        if (m.find()) {
            return m.group(1) + ":" + m.group(2);
        }
        return raw;
    }

    private CandidateCard emptyCard(int unreadFromBadge) {
        return CandidateCard.builder()
                .hasUnreadBadge(unreadFromBadge > 0)
                .unreadCount(unreadFromBadge)
                .build();
    }

    private record ParsedLine(String text, double topY, double bottomY, double leftX, double rightX) {}
}
