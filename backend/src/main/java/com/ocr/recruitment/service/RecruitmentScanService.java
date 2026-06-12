package com.ocr.recruitment.service;

import com.ocr.recruitment.config.AppProperties;
import com.ocr.recruitment.model.CandidateCard;
import com.ocr.recruitment.model.ScanResult;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.bytedeco.javacpp.indexer.UByteIndexer;
import org.bytedeco.opencv.opencv_core.Mat;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

@Slf4j
@Service
@RequiredArgsConstructor
public class RecruitmentScanService {

    private final AppProperties appProperties;
    private final WindowCaptureService windowCaptureService;
    private final ImageProcessService imageProcessService;
    private final OcrParseService ocrParseService;

    public ScanResult scan() {
        String testPath = appProperties.getTestImagePath();
        if (testPath != null && !testPath.isBlank()) {
            Path path = Path.of(testPath);
            if (Files.exists(path)) {
                log.info("检测到 test-image-path，使用本地截图模式: {}", path.toAbsolutePath());
                return scanFromFile(path, "本地测试截图");
            }
        }
        return scanFromWindow();
    }

    public ScanResult scanFromUpload(MultipartFile file) {
        if (file == null || file.isEmpty()) {
            return failResult("请上传 PNG/JPG 截图文件");
        }
        try (InputStream in = file.getInputStream()) {
            BufferedImage image = ImageIO.read(in);
            if (image == null) {
                return failResult("无法解析图片，请上传 PNG 或 JPG 格式");
            }
            return processImage(image, "上传截图: " + file.getOriginalFilename());
        } catch (IOException e) {
            return failResult("读取上传文件失败: " + e.getMessage());
        }
    }

    public ScanResult scanFromFile(Path path, String sourceLabel) {
        try {
            BufferedImage image = ImageIO.read(path.toFile());
            if (image == null) {
                return failResult("无法解析图片: " + path);
            }
            return processImage(image, sourceLabel);
        } catch (IOException e) {
            return failResult("读取图片失败: " + e.getMessage());
        }
    }

    private ScanResult scanFromWindow() {
        long start = System.currentTimeMillis();
        WindowCaptureService.CaptureResult capture = windowCaptureService.captureTargetWindow();
        if (!capture.isSuccess()) {
            return ScanResult.builder()
                    .success(false)
                    .message("未找到目标窗口。作业/demo 模式：请将 HR 截图放到 test-data/ 并配置 app.test-image-path，或使用 POST /api/scan/upload 上传截图")
                    .elapsedMs(System.currentTimeMillis() - start)
                    .candidates(List.of())
                    .build();
        }
        ScanResult result = processImage(capture.image(), capture.windowTitle());
        result.setElapsedMs(System.currentTimeMillis() - start);
        return result;
    }

    private ScanResult processImage(BufferedImage screenshot, String sourceLabel) {
        long start = System.currentTimeMillis();
        List<CandidateCard> candidates = new ArrayList<>();

        try {
            screenshot = imageProcessService.normalizeScreenshot(screenshot);
            windowCaptureService.saveDebugImage(screenshot, "01_full_screenshot.png");

            Mat fullMat = imageProcessService.bufferedImageToMat(screenshot);

            Mat leftPanel = imageProcessService.cropLeftPanel(fullMat);
            windowCaptureService.saveDebugImage(matToBufferedImage(leftPanel), "02_left_panel.png");

            // 去掉「全部/未读/批量」分隔栏及上方 Tab，只保留候选人列表
            ImageProcessService.TrimResult trim = imageProcessService.trimListHeader(leftPanel);
            Mat listArea = trim.listArea();
            windowCaptureService.saveDebugImage(matToBufferedImage(listArea), "03_list_area.png");

            List<UnreadBadgeInfo> listBadges = imageProcessService.detectUnreadBadges(listArea);
            List<ImageProcessService.CardSlice> cardSlices =
                    imageProcessService.splitCandidateCards(listArea, listBadges);

            int index = 0;
            for (ImageProcessService.CardSlice slice : cardSlices) {
                int unreadCount = imageProcessService.detectUnreadOnCard(slice.image(), ocrParseService);
                Mat ocrInput = imageProcessService.upscaleForOcr(slice.image(), 2);
                Path tempPath = imageProcessService.saveMatAsTempPng(ocrInput, "card_" + index);
                ocrInput.release();
                CandidateCard card = ocrParseService.parseCard(tempPath, unreadCount);
                if (isValidCard(card)) {
                    candidates.add(card);
                }
                index++;
                slice.image().release();
            }

            // 逐张 OCR 结果不足时，用整面板坐标分组兜底
            if (candidates.size() < 3) {
                log.warn("逐张 OCR 仅 {} 人，启用面板坐标分组兜底", candidates.size());
                Path panelPath = imageProcessService.saveMatAsTempPng(listArea, "panel");
                candidates = ocrParseService.parsePanelByCoordinates(panelPath, List.of());
            }

            listArea.release();
            leftPanel.release();
            fullMat.release();

            return ScanResult.builder()
                    .success(true)
                    .message("扫描完成（" + sourceLabel + "）")
                    .windowTitle(sourceLabel)
                    .candidateCount(candidates.size())
                    .candidates(candidates)
                    .elapsedMs(System.currentTimeMillis() - start)
                    .build();

        } catch (Exception e) {
            log.error("扫描流程异常", e);
            return ScanResult.builder()
                    .success(false)
                    .message("扫描失败: " + e.getMessage())
                    .windowTitle(sourceLabel)
                    .candidates(candidates)
                    .elapsedMs(System.currentTimeMillis() - start)
                    .build();
        }
    }

    private boolean isValidCard(CandidateCard card) {
        return card.getName() != null || card.getMessageTime() != null
                || (card.getLastMessage() != null && !card.getLastMessage().isBlank());
    }

    private ScanResult failResult(String message) {
        return ScanResult.builder()
                .success(false)
                .message(message)
                .candidates(List.of())
                .build();
    }

    private BufferedImage matToBufferedImage(Mat mat) {
        int width = mat.cols();
        int height = mat.rows();
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        UByteIndexer indexer = mat.createIndexer();
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int b = indexer.get(y, x, 0) & 0xFF;
                int g = indexer.get(y, x, 1) & 0xFF;
                int r = indexer.get(y, x, 2) & 0xFF;
                image.setRGB(x, y, (r << 16) | (g << 8) | b);
            }
        }
        indexer.release();
        return image;
    }
}
