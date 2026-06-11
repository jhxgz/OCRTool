package com.ocr.recruitment.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Data
@Component
@ConfigurationProperties(prefix = "app")
public class AppProperties {

    /** 目标窗口标题关键词 */
    private String windowTitleKeyword = "BOSS直聘";

    /** 左侧列表面板宽度占窗口比例 */
    private double leftPanelRatio = 0.28;

    /** 左侧面板起始 X 偏移（占窗口宽度比例，用于跳过 BOSS 左侧深色导航栏） */
    private double leftPanelOffsetRatio = 0.08;

    /** 顶部偏移（占窗口高度比例，跳过搜索栏/标签栏） */
    private double topPanelOffsetRatio = 0.12;

    /** 单张候选人卡片高度（像素，0 表示自动估算） */
    private int cardHeightPx = 0;

    /** OCR 分组时，相邻文本块 Y 间距超过此值则视为新卡片 */
    private int cardClusterGapPx = 36;

    /** 本地测试截图路径（配置后 POST /api/scan 将优先读此文件，无需登录软件） */
    private String testImagePath = "";

    /** 是否保存中间调试图片 */
    private boolean saveDebugImages = true;

    /** 调试图片输出目录 */
    private String debugOutputDir = "./debug";

    /** OCR CPU 线程数 */
    private int ocrCpuThreads = 4;
}
