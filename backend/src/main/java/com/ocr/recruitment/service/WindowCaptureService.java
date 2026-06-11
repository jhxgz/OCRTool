package com.ocr.recruitment.service;

import com.ocr.recruitment.config.AppProperties;
import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.platform.win32.GDI32;
import com.sun.jna.platform.win32.User32;
import com.sun.jna.platform.win32.WinDef;
import com.sun.jna.platform.win32.WinGDI;
import com.sun.jna.platform.win32.WinNT;
import com.sun.jna.win32.StdCallLibrary;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 窗口截图服务：通过 JNA 调用 Windows User32 API 定位目标窗口并截取高清画面。
 * <p>
 * 核心流程：
 * 1. EnumWindows 遍历所有顶层窗口，按标题关键词匹配目标软件
 * 2. GetWindowRect 获取窗口客户区尺寸
 * 3. PrintWindow（优先）或 BitBlt 将窗口内容复制到内存位图
 * 4. 转换为 BufferedImage 供 OpenCV 后续处理
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WindowCaptureService {

    private final AppProperties appProperties;

    /** JNA 扩展：User32 标准接口未暴露 GetWindowDC */
    private interface User32Extra extends StdCallLibrary {
        User32Extra INSTANCE = Native.load("user32", User32Extra.class);
        WinDef.HDC GetWindowDC(WinDef.HWND hWnd);
    }

    /**
     * 查找并截取目标窗口
     *
     * @return 窗口截图；未找到窗口时返回 empty
     */
    public CaptureResult captureTargetWindow() {
        String keyword = appProperties.getWindowTitleKeyword();
        WindowInfo window = findWindowByTitleKeyword(keyword);
        if (window == null) {
            log.warn("未找到标题包含 [{}] 的窗口，请确认目标软件已打开", keyword);
            return new CaptureResult(null, null);
        }

        log.info("找到目标窗口: handle={}, title={}, rect={}x{}",
                window.handle, window.title, window.width, window.height);

        BufferedImage screenshot = captureWindow(window.handle, window.width, window.height);
        return new CaptureResult(window.title, screenshot);
    }

    /**
     * 按标题关键词查找可见的顶层窗口
     */
    public WindowInfo findWindowByTitleKeyword(String keyword) {
        List<WindowInfo> matches = new ArrayList<>();
        User32.INSTANCE.EnumWindows((hWnd, data) -> {
            if (!User32.INSTANCE.IsWindowVisible(hWnd)) {
                return true;
            }
            char[] buffer = new char[512];
            User32.INSTANCE.GetWindowText(hWnd, buffer, buffer.length);
            String title = Native.toString(buffer).trim();
            if (title.isEmpty() || !title.contains(keyword)) {
                return true;
            }

            WinDef.RECT rect = new WinDef.RECT();
            User32.INSTANCE.GetWindowRect(hWnd, rect);
            int width = rect.right - rect.left;
            int height = rect.bottom - rect.top;
            // 过滤过小的无效窗口
            if (width < 200 || height < 200) {
                return true;
            }
            matches.add(new WindowInfo(hWnd, title, width, height));
            return true;
        }, null);

        if (matches.isEmpty()) {
            return null;
        }
        // 多个匹配时取面积最大的（通常是主窗口）
        return matches.stream()
                .max((a, b) -> Integer.compare(a.width * a.height, b.width * b.height))
                .orElse(null);
    }

    /**
     * 截取指定 HWND 的窗口内容
     * <p>
     * 优先使用 PrintWindow(PW_RENDERFULLCONTENT) 支持被遮挡窗口的后台截图；
     * 失败时回退到 BitBlt 前台截图。
     */
    public BufferedImage captureWindow(WinDef.HWND hWnd, int width, int height) {
        WinDef.HDC windowDc = User32Extra.INSTANCE.GetWindowDC(hWnd);
        WinDef.HDC memDc = GDI32.INSTANCE.CreateCompatibleDC(windowDc);

        WinDef.HBITMAP bitmap = GDI32.INSTANCE.CreateCompatibleBitmap(windowDc, width, height);
        WinNT.HANDLE oldBitmap = GDI32.INSTANCE.SelectObject(memDc, bitmap);

        // PW_RENDERFULLCONTENT = 2，Windows 8.1+ 支持完整内容渲染
        boolean printed = User32.INSTANCE.PrintWindow(hWnd, memDc, 2);
        if (!printed) {
            log.debug("PrintWindow 失败，回退 BitBlt");
            GDI32.INSTANCE.BitBlt(memDc, 0, 0, width, height, windowDc, 0, 0, GDI32.SRCCOPY);
        }

        BufferedImage image = bitmapToBufferedImage(bitmap, width, height, memDc);

        GDI32.INSTANCE.SelectObject(memDc, oldBitmap);
        GDI32.INSTANCE.DeleteObject(bitmap);
        GDI32.INSTANCE.DeleteDC(memDc);
        User32.INSTANCE.ReleaseDC(hWnd, windowDc);

        return image;
    }

    /**
     * 将 GDI 位图转换为 Java BufferedImage（BGRA -> ARGB）
     */
    private BufferedImage bitmapToBufferedImage(WinDef.HBITMAP hBitmap, int width, int height, WinDef.HDC hdc) {
        WinGDI.BITMAPINFO bmi = new WinGDI.BITMAPINFO();
        bmi.bmiHeader.biWidth = width;
        bmi.bmiHeader.biHeight = -height; // 负值表示自上而下扫描
        bmi.bmiHeader.biPlanes = 1;
        bmi.bmiHeader.biBitCount = 32;
        bmi.bmiHeader.biCompression = WinGDI.BI_RGB;

        Memory buffer = new Memory((long) width * height * 4);
        GDI32.INSTANCE.GetDIBits(hdc, hBitmap, 0, height, buffer, bmi, WinGDI.DIB_RGB_COLORS);

        int[] pixels = new int[width * height];
        buffer.read(0, pixels, 0, pixels.length);

        // GDI 返回 BGRA，需转为 Java ARGB
        for (int i = 0; i < pixels.length; i++) {
            int bgra = pixels[i];
            int b = (bgra) & 0xFF;
            int g = (bgra >> 8) & 0xFF;
            int r = (bgra >> 16) & 0xFF;
            pixels[i] = (0xFF << 24) | (r << 16) | (g << 8) | b;
        }

        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        image.setRGB(0, 0, width, height, pixels, 0, width);
        return image;
    }

    /**
     * 保存调试截图
     */
    public void saveDebugImage(BufferedImage image, String filename) {
        if (!appProperties.isSaveDebugImages() || image == null) {
            return;
        }
        try {
            Path dir = Path.of(appProperties.getDebugOutputDir());
            Files.createDirectories(dir);
            Path file = dir.resolve(filename);
            ImageIO.write(image, "png", file.toFile());
            log.info("调试图片已保存: {}", file.toAbsolutePath());
        } catch (IOException e) {
            log.warn("保存调试图片失败: {}", e.getMessage());
        }
    }

    public record WindowInfo(WinDef.HWND handle, String title, int width, int height) {}

    public record CaptureResult(String windowTitle, BufferedImage image) {
        public boolean isSuccess() {
            return image != null;
        }
    }
}
