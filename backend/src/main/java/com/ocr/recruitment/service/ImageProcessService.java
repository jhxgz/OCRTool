package com.ocr.recruitment.service;

import com.ocr.recruitment.config.AppProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.bytedeco.javacpp.indexer.UByteIndexer;
import org.bytedeco.opencv.global.opencv_core;
import org.bytedeco.opencv.global.opencv_imgcodecs;
import org.bytedeco.opencv.global.opencv_imgproc;
import org.bytedeco.opencv.global.opencv_imgproc;
import org.bytedeco.opencv.opencv_core.*;
import org.springframework.stereotype.Service;

import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import static org.bytedeco.opencv.global.opencv_core.*;

/**
 * 图像预处理：裁剪列表区、去除顶部分隔栏、按固定行高/分隔线切割候选人卡片。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ImageProcessService {

    private final AppProperties appProperties;

    private static final int ABS_MIN_CARD_HEIGHT = 36;
    private static final int DEFAULT_CARD_HEIGHT = 78;
    /** BOSS 列表通常可见条数，用于按列表高度均分卡片行高 */
    private static final int VISIBLE_CARD_COUNT = 8;
    /** 底部「没有更多了」约占列表高度比例（1024 宽截图下约 28/450） */
    private static final double FOOTER_HEIGHT_RATIO = 0.062;
    /** 单行卡片高度占列表高度的合理区间 */
    private static final double MIN_CARD_HEIGHT_RATIO = 0.08;
    private static final double MAX_CARD_HEIGHT_RATIO = 0.18;
    /** 「全部/未读/批量」筛选栏高度（分隔线下方需再跳过） */
    private static final int FILTER_BAR_SKIP_PX = 32;

    /** 裁剪/行高算法标定用的参考截图宽度（test-data 为 1024px） */
    private static final int REFERENCE_SCREEN_WIDTH = 1024;

    public Mat bufferedImageToMat(BufferedImage image) {
        int width = image.getWidth();
        int height = image.getHeight();
        Mat mat = new Mat(height, width, CV_8UC4);

        int[] pixels = new int[width * height];
        image.getRGB(0, 0, width, height, pixels, 0, width);

        UByteIndexer indexer = mat.createIndexer();
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int argb = pixels[y * width + x];
                indexer.put(y, x, 0, (argb) & 0xFF);
                indexer.put(y, x, 1, (argb >> 8) & 0xFF);
                indexer.put(y, x, 2, (argb >> 16) & 0xFF);
                indexer.put(y, x, 3, (argb >> 24) & 0xFF);
            }
        }
        indexer.release();

        Mat bgr = new Mat();
        opencv_imgproc.cvtColor(mat, bgr, opencv_imgproc.COLOR_BGRA2BGR);
        mat.release();
        return bgr;
    }

    /**
     * 将过宽/过高的截图缩放到参考宽度，使裁剪比例与 test-data 标定一致。
     * 上传全屏高清截图时，可避免卡片行高估算偏差。
     */
    public BufferedImage normalizeScreenshot(BufferedImage image) {
        int width = image.getWidth();
        int height = image.getHeight();
        if (width <= REFERENCE_SCREEN_WIDTH + 20) {
            return image;
        }
        double scale = (double) REFERENCE_SCREEN_WIDTH / width;
        int newHeight = Math.max(1, (int) Math.round(height * scale));
        BufferedImage scaled = new BufferedImage(REFERENCE_SCREEN_WIDTH, newHeight, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = scaled.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        g.drawImage(image, 0, 0, REFERENCE_SCREEN_WIDTH, newHeight, null);
        g.dispose();
        log.info("截图归一化: {}x{} -> {}x{}", width, height, REFERENCE_SCREEN_WIDTH, newHeight);
        return scaled;
    }

    public Mat cropLeftPanel(Mat fullScreenshot) {
        int totalWidth = fullScreenshot.cols();
        int totalHeight = fullScreenshot.rows();

        int startX = (int) (totalWidth * appProperties.getLeftPanelOffsetRatio());
        int panelWidth = (int) (totalWidth * appProperties.getLeftPanelRatio());
        int topOffset = (int) (totalHeight * appProperties.getTopPanelOffsetRatio());

        panelWidth = Math.min(panelWidth, totalWidth - startX);
        int panelHeight = totalHeight - topOffset;

        Rect roi = new Rect(startX, topOffset, panelWidth, panelHeight);
        return new Mat(fullScreenshot, roi);
    }

    /**
     * 去掉列表上方的搜索框、Tab 栏、「全部/未读/批量」分隔栏，只保留候选人卡片区域。
     * <p>
     * 算法：在面板顶部 45% 区域扫描水平灰线（BOSS 列表头与第一条消息之间有一条全宽分隔线），
     * 取最后一条分隔线下方作为列表起始 Y。
     */
    public TrimResult trimListHeader(Mat leftPanel) {
        int listStartY = detectListStartY(leftPanel);
        if (listStartY <= 0 || listStartY >= leftPanel.rows() - scaledMinCardHeight(leftPanel.rows())) {
            log.warn("未能检测到列表起始线，使用默认偏移 {}px", leftPanel.rows() / 5);
            listStartY = (int) (leftPanel.rows() * 0.22);
        }

        int height = leftPanel.rows() - listStartY;
        Rect roi = new Rect(0, listStartY, leftPanel.cols(), height);
        Mat listArea = new Mat(leftPanel, roi);
        log.info("列表区域裁剪: startY={}, height={}", listStartY, height);
        return new TrimResult(new Mat(listArea), listStartY);
    }

    /**
     * 检测「列表头分隔线」的 Y 坐标。
     * BOSS 直聘在 Tab 栏和「全部/未读/批量」行下方都有一条浅灰色横线。
     */
    private int detectListStartY(Mat panel) {
        int width = panel.cols();
        int searchLimit = (int) (panel.rows() * 0.45);

        Mat gray = new Mat();
        opencv_imgproc.cvtColor(panel, gray, opencv_imgproc.COLOR_BGR2GRAY);
        UByteIndexer idx = gray.createIndexer();

        int lastLineY = -1;
        List<Integer> separatorYs = new ArrayList<>();
        for (int y = 2; y < searchLimit; y++) {
            int lightCount = 0;
            for (int x = 0; x < width; x++) {
                int v = idx.get(y, x) & 0xFF;
                if (v >= 210 && v <= 248) {
                    lightCount++;
                }
            }
            if (lightCount > width * 0.70) {
                lastLineY = y;
                separatorYs.add(y);
            }
        }
        idx.release();
        gray.release();

        // 取最后一条分隔线下方，再跳过「全部/未读/批量」筛选栏
        if (lastLineY > 0) {
            return lastLineY + 4 + FILTER_BAR_SKIP_PX;
        }
        return (int) (panel.rows() * 0.22);
    }

    /**
     * 在单张卡片图像上检测红色未读角标（比全列表检测更准确）
     */
    public int detectUnreadOnCard(Mat cardImage, OcrParseService ocrParseService) throws IOException {
        List<UnreadBadgeInfo> badges = detectUnreadBadgesOnCard(cardImage);
        if (badges.isEmpty()) {
            return 0;
        }
        UnreadBadgeInfo badge = badges.get(0);
        Mat crop = cropBadge(cardImage, badge.getRect());
        // 放大角标区域，便于 OCR 读取白色数字
        Mat enlarged = new Mat();
        opencv_imgproc.resize(crop, enlarged, new Size(crop.cols() * 4, crop.rows() * 4));
        Path path = saveMatAsTempPng(enlarged, "badge");
        int count = ocrParseService.readBadgeNumber(path);
        crop.release();
        enlarged.release();
        return count;
    }

    private List<UnreadBadgeInfo> detectUnreadBadgesOnCard(Mat cardImage) {
        int width = cardImage.cols();
        int height = cardImage.rows();
        // 角标位于卡片左上角头像区域
        int roiW = Math.min((int) (width * 0.4), 90);
        int roiH = Math.min(height, 55);
        Mat roi = new Mat(cardImage, new Rect(0, 0, roiW, roiH));

        Mat mask = new Mat(roi.rows(), roi.cols(), CV_8UC1, new Scalar(0));
        UByteIndexer bgrIdx = roi.createIndexer();
        UByteIndexer maskIdx = mask.createIndexer();

        for (int y = 0; y < roi.rows(); y++) {
            for (int x = 0; x < roi.cols(); x++) {
                int b = bgrIdx.get(y, x, 0) & 0xFF;
                int g = bgrIdx.get(y, x, 1) & 0xFF;
                int r = bgrIdx.get(y, x, 2) & 0xFF;
                // BOSS 通知红：高 R、低 G/B
                if (r > 160 && r > g + 35 && r > b + 35 && g < 150 && b < 150) {
                    maskIdx.put(y, x, 255);
                }
            }
        }
        bgrIdx.release();
        maskIdx.release();

        Mat kernel = opencv_imgproc.getStructuringElement(opencv_imgproc.MORPH_ELLIPSE, new Size(2, 2));
        opencv_imgproc.morphologyEx(mask, mask, opencv_imgproc.MORPH_OPEN, kernel);

        MatVector contours = new MatVector();
        Mat hierarchy = new Mat();
        opencv_imgproc.findContours(mask, contours, hierarchy,
                opencv_imgproc.RETR_EXTERNAL, opencv_imgproc.CHAIN_APPROX_SIMPLE);

        List<UnreadBadgeInfo> badges = new ArrayList<>();
        for (long i = 0; i < contours.size(); i++) {
            Rect rect = opencv_imgproc.boundingRect(contours.get(i));
            int area = rect.width() * rect.height();
            if (area >= 35 && area <= 1500
                    && rect.width() >= 7 && rect.width() <= 42
                    && rect.height() >= 7 && rect.height() <= 42) {
                badges.add(new UnreadBadgeInfo(new Rect(rect), rect.y() + rect.height() / 2, 0));
            }
        }

        roi.release();
        mask.release();
        kernel.release();
        hierarchy.release();
        contours.close();
        return badges;
    }

    public List<UnreadBadgeInfo> detectUnreadBadges(Mat listArea) {
        int panelWidth = listArea.cols();
        // 头像角标在列表左侧约 15% 宽度内（排除误检的其他红色元素）
        int avatarZoneMaxX = (int) (panelWidth * 0.18);

        Mat hsv = new Mat();
        opencv_imgproc.cvtColor(listArea, hsv, opencv_imgproc.COLOR_BGR2HSV);

        Mat lower1 = new Mat(1, 1, CV_8UC3, new Scalar(0, 80, 80, 0));
        Mat upper1 = new Mat(1, 1, CV_8UC3, new Scalar(10, 255, 255, 0));
        Mat mask1 = new Mat();
        opencv_core.inRange(hsv, lower1, upper1, mask1);

        Mat lower2 = new Mat(1, 1, CV_8UC3, new Scalar(160, 80, 80, 0));
        Mat upper2 = new Mat(1, 1, CV_8UC3, new Scalar(180, 255, 255, 0));
        Mat mask2 = new Mat();
        opencv_core.inRange(hsv, lower2, upper2, mask2);

        Mat redMask = new Mat();
        opencv_core.bitwise_or(mask1, mask2, redMask);

        Mat kernel = opencv_imgproc.getStructuringElement(opencv_imgproc.MORPH_ELLIPSE, new Size(3, 3));
        opencv_imgproc.morphologyEx(redMask, redMask, opencv_imgproc.MORPH_OPEN, kernel);

        MatVector contours = new MatVector();
        Mat hierarchy = new Mat();
        opencv_imgproc.findContours(redMask, contours, hierarchy,
                opencv_imgproc.RETR_EXTERNAL, opencv_imgproc.CHAIN_APPROX_SIMPLE);

        List<UnreadBadgeInfo> badges = new ArrayList<>();
        for (long i = 0; i < contours.size(); i++) {
            Mat contour = contours.get(i);
            Rect rect = opencv_imgproc.boundingRect(contour);
            double aspect = (double) rect.width() / Math.max(rect.height(), 1);
            int area = rect.width() * rect.height();

            // 角标在头像区域左侧，近似圆形，尺寸 10~40px
            if (rect.x() <= avatarZoneMaxX
                    && area >= 60 && area <= 2000
                    && rect.width() >= 10 && rect.width() <= 40
                    && rect.height() >= 10 && rect.height() <= 40
                    && aspect >= 0.6 && aspect <= 1.8) {
                int centerY = rect.y() + rect.height() / 2;
                badges.add(new UnreadBadgeInfo(new Rect(rect), centerY, 0));
            }
        }

        hsv.release();
        lower1.release();
        upper1.release();
        lower2.release();
        upper2.release();
        mask1.release();
        mask2.release();
        redMask.release();
        kernel.release();
        hierarchy.release();
        contours.close();

        badges.sort(Comparator.comparingInt(UnreadBadgeInfo::getCenterY));
        log.info("检测到 {} 个头像红色未读角标", badges.size());
        return badges;
    }

    /** 裁剪角标区域供 OCR 读取数字 */
    public Mat cropBadge(Mat listArea, Rect badgeRect) {
        int pad = 2;
        int x = Math.max(0, badgeRect.x() - pad);
        int y = Math.max(0, badgeRect.y() - pad);
        int w = Math.min(listArea.cols() - x, badgeRect.width() + pad * 2);
        int h = Math.min(listArea.rows() - y, badgeRect.height() + pad * 2);
        return new Mat(listArea, new Rect(x, y, w, h));
    }

    public int findUnreadCountForCard(List<UnreadBadgeInfo> badges, int cardStartY, int cardEndY) {
        return badges.stream()
                .filter(b -> b.overlapsCard(cardStartY, cardEndY))
                .mapToInt(UnreadBadgeInfo::getUnreadCount)
                .max()
                .orElse(0);
    }

    public boolean hasUnreadBadge(List<UnreadBadgeInfo> badges, int cardStartY, int cardEndY) {
        return badges.stream().anyMatch(b -> b.overlapsCard(cardStartY, cardEndY));
    }

    /**
     * 按固定行高切割候选人卡片（BOSS 列表每行高度一致，约 72~85px）。
     * 若检测到多个红色角标，则用角标间距估算行高。
     */
    public List<CardSlice> splitCandidateCards(Mat listArea, List<UnreadBadgeInfo> badges) {
        int height = listArea.rows();
        int footerSkip = footerSkipPx(height);
        int contentEnd = Math.max(scaledMinCardHeight(height), height - footerSkip);
        int cardHeight = estimateCardHeight(listArea, badges, contentEnd);
        int minCardHeight = scaledMinCardHeight(height);

        List<Integer> splitYs = buildFixedSplitLines(contentEnd, cardHeight);

        List<CardSlice> cards = new ArrayList<>();
        int startY = 0;
        for (int splitY : splitYs) {
            addCardIfValid(listArea, badges, cards, startY, splitY, cardHeight, minCardHeight);
            startY = splitY;
        }
        if (contentEnd - startY >= minCardHeight) {
            addCardIfValid(listArea, badges, cards, startY, contentEnd, cardHeight, minCardHeight);
        }

        log.info("切割出 {} 张候选人卡片（列表高={}px, 内容区={}px, 行高≈{}px）",
                cards.size(), height, contentEnd, cardHeight);
        return cards;
    }

    private void addCardIfValid(Mat listArea, List<UnreadBadgeInfo> badges, List<CardSlice> cards,
                                int startY, int endY, int cardHeight, int minCardHeight) {
        int h = endY - startY;
        if (h < minCardHeight) {
            return;
        }
        int width = listArea.cols();
        Mat slice = new Mat(listArea, new Rect(0, startY, width, h));
        if (isFooterArea(slice, cardHeight)) {
            slice.release();
            return;
        }
        int unreadCount = findUnreadCountForCard(badges, startY, endY);
        cards.add(new CardSlice(new Mat(slice), startY, endY, unreadCount));
        slice.release();
    }

    /** 底部「没有更多了」区域，跳过 */
    private boolean isFooterArea(Mat slice, int cardHeight) {
        Mat gray = new Mat();
        opencv_imgproc.cvtColor(slice, gray, opencv_imgproc.COLOR_BGR2GRAY);
        Scalar mean = opencv_core.mean(gray);
        gray.release();
        int footerMaxHeight = Math.max(ABS_MIN_CARD_HEIGHT, (int) Math.round(cardHeight * 0.65));
        return mean.get(0) > 245 && slice.rows() < footerMaxHeight;
    }

    private int scaledMinCardHeight(int listHeight) {
        return Math.max(ABS_MIN_CARD_HEIGHT, (int) Math.round(listHeight * MIN_CARD_HEIGHT_RATIO));
    }

    private int footerSkipPx(int listHeight) {
        return Math.max(16, (int) Math.round(listHeight * FOOTER_HEIGHT_RATIO));
    }

    private int estimateCardHeight(Mat listArea, List<UnreadBadgeInfo> badges, int contentEnd) {
        if (appProperties.getCardHeightPx() > 0) {
            return appProperties.getCardHeightPx();
        }

        int listHeight = listArea.rows();
        int minHeight = scaledMinCardHeight(listHeight);
        int maxHeight = Math.max(minHeight + 8, (int) Math.round(listHeight * MAX_CARD_HEIGHT_RATIO));

        if (badges.size() >= 2) {
            List<Integer> gaps = new ArrayList<>();
            for (int i = 1; i < badges.size(); i++) {
                gaps.add(badges.get(i).getCenterY() - badges.get(i - 1).getCenterY());
            }
            gaps.sort(Integer::compareTo);
            int median = gaps.get(gaps.size() / 2);
            if (median >= minHeight && median <= maxHeight) {
                log.info("根据 {} 个未读角标间距估算行高: {}px", badges.size(), median);
                return median;
            }
        }

        int estimated = Math.max(1, Math.round(contentEnd / (float) VISIBLE_CARD_COUNT));
        if (estimated <= 0) {
            estimated = DEFAULT_CARD_HEIGHT;
        }
        int cardHeight = Math.max(minHeight, Math.min(maxHeight, estimated));
        log.info("根据内容区高度 {}px 估算行高: {}px", contentEnd, cardHeight);
        return cardHeight;
    }

    /** 结合固定行高 + 行间浅灰分隔线微调切点 */
    private List<Integer> findCardSplitLines(Mat listArea, int cardHeight) {
        int width = listArea.cols();
        int height = listArea.rows();
        List<Integer> splits = new ArrayList<>();

        Mat gray = new Mat();
        opencv_imgproc.cvtColor(listArea, gray, opencv_imgproc.COLOR_BGR2GRAY);
        UByteIndexer idx = gray.createIndexer();

        int searchRadius = Math.max(8, cardHeight / 4);
        int minCardHeight = scaledMinCardHeight(height);
        for (int expected = cardHeight; expected < height; expected += cardHeight) {
            int bestY = expected;
            int bestScore = -1;
            // 在 expected ±searchRadius 范围内找最像分隔线的行
            for (int y = Math.max(minCardHeight, expected - searchRadius);
                 y < Math.min(height - 5, expected + searchRadius); y++) {
                int light = 0;
                for (int x = (int) (width * 0.15); x < (int) (width * 0.95); x++) {
                    int v = idx.get(y, x) & 0xFF;
                    if (v >= 215 && v <= 248) {
                        light++;
                    }
                }
                if (light > bestScore) {
                    bestScore = light;
                    bestY = y;
                }
            }
            splits.add(bestY);
        }

        idx.release();
        gray.release();
        return splits;
    }

    private List<Integer> buildFixedSplitLines(int height, int cardHeight) {
        List<Integer> splits = new ArrayList<>();
        for (int y = cardHeight; y < height; y += cardHeight) {
            splits.add(y);
        }
        return splits;
    }

    /** 卡片图高度仅约 60px，放大后 OCR 识别率更高 */
    public Mat upscaleForOcr(Mat image, int scale) {
        if (scale <= 1) {
            return image.clone();
        }
        Mat enlarged = new Mat();
        opencv_imgproc.resize(image, enlarged,
                new Size(image.cols() * scale, image.rows() * scale),
                0, 0, opencv_imgproc.INTER_CUBIC);
        return enlarged;
    }

    public Path saveMatAsTempPng(Mat mat, String prefix) throws IOException {
        Path tempDir = Path.of(appProperties.getDebugOutputDir(), "cards");
        Files.createDirectories(tempDir);
        Path file = Files.createTempFile(tempDir, prefix + "_", ".png");
        opencv_imgcodecs.imwrite(file.toString(), mat);
        return file;
    }

    public record TrimResult(Mat listArea, int trimmedFromY) {}

    public record CardSlice(Mat image, int startY, int endY, int unreadCount) {}
}
