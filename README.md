# 招聘软件 OCR 扫描工具

自动识别 PC 端招聘软件（如 BOSS 直聘）左侧「消息/候选人列表」，提取未读角标、姓名、职位、最新消息与时间，并在 Vue 3 前端结构化展示。

## 项目结构

```
OCR/
├── backend/                          # Spring Boot 3 后端
│   ├── pom.xml
│   └── src/main/
│       ├── java/com/ocr/recruitment/
│       │   ├── RecruitmentOcrApplication.java    # 启动类
│       │   ├── config/
│       │   │   ├── AppProperties.java            # 可配置项（窗口标题、裁剪比例等）
│       │   │   └── WebConfig.java                # CORS
│       │   ├── controller/
│       │   │   └── ScanController.java           # REST API /api/scan
│       │   ├── model/
│       │   │   ├── CandidateCard.java            # 候选人卡片实体
│       │   │   └── ScanResult.java               # 扫描结果封装
│       │   └── service/
│       │       ├── WindowCaptureService.java     # JNA 窗口查找与截图
│       │       ├── ImageProcessService.java      # OpenCV 裁剪/角标/卡片切割
│       │       ├── OcrParseService.java          # RapidOCR 识别与文本解析
│       │       └── RecruitmentScanService.java   # 流程编排
│       └── resources/
│           └── application.yml
├── frontend/                         # Vue 3 + Vite + Element Plus
│   ├── package.json
│   ├── vite.config.js
│   └── src/
│       ├── main.js
│       ├── App.vue
│       ├── api/scan.js
│       └── views/Dashboard.vue
└── README.md
```

## 技术栈

| 层级 | 技术 |
|------|------|
| 后端 | Java 17, Spring Boot 3.2 |
| 窗口截图 | JNA (User32 / GDI32) |
| 图像处理 | JavaCV / OpenCV 4.9 |
| OCR | RapidOCR (ONNX PaddleOCR v4) |
| 前端 | Vue 3, Vite, Element Plus, Axios |

## 快速开始

### 1. 后端

```bash
cd backend
mvn spring-boot:run
```

首次运行会下载 OpenCV 与 RapidOCR 原生库，耗时较长。

在 `application.yml` 中修改目标窗口标题关键词：

```yaml
app:
  window-title-keyword: BOSS直聘   # 改成你的软件窗口标题片段
  left-panel-ratio: 0.28           # 左侧列表宽度比例
  save-debug-images: true          # 保存中间截图到 ./debug
```

### 2. 前端

```bash
cd frontend
npm install
npm run dev
```

浏览器访问 http://localhost:5173 ，打开目标招聘软件后点击「开始扫描」。

### 3. API

```http
POST http://localhost:8080/api/scan
```

响应示例：

```json
{
  "success": true,
  "message": "扫描完成",
  "windowTitle": "BOSS直聘",
  "candidateCount": 5,
  "elapsedMs": 3200,
  "candidates": [
    {
      "name": "杨莹",
      "jobTitle": "自拍馆前台日结300-500+包吃住",
      "lastMessage": "女生比较喜欢的那种",
      "messageTime": "14:38",
      "unreadCount": 2,
      "hasUnreadBadge": true
    }
  ]
}
```

## 处理流程

```
目标窗口 (JNA EnumWindows)
    ↓ PrintWindow 高清截图
全屏 Mat
    ↓ 裁剪左侧 28% 宽度（跳过顶栏）
左侧面板
    ↓ HSV 红色掩膜 → 未读角标位置
    ↓ 水平投影 → 纵向切割卡片
N 张卡片 PNG
    ↓ RapidOCR 逐张识别
    ↓ 坐标排序 + 正则解析
CandidateCard 列表 → JSON → 前端 Table
```

## 调试建议

1. 开启 `save-debug-images: true`，查看 `debug/` 目录下的 `01_full_screenshot.png`、`02_left_panel.png` 及 `cards/` 子目录。
2. 若找不到窗口，用 Spy++ 或 PowerShell 确认窗口标题，调整 `window-title-keyword`。
3. 若卡片切割不准，微调 `left-panel-ratio` 或 `ImageProcessService` 中的 `MIN_CARD_HEIGHT`。
4. 若 OCR 字段映射错误，根据实际 UI 布局调整 `OcrParseService` 中的正则规则。

## 注意事项

- 本工具仅支持 **Windows**（JNA User32 + OpenCV windows-x86_64）。
- 需要目标招聘软件窗口可见（PrintWindow 支持部分遮挡，但最小化窗口可能失败）。
- RapidOCR 首次识别会加载 ONNX 模型，约 1~3 秒。
