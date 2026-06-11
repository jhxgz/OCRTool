package com.ocr.recruitment.controller;

import com.ocr.recruitment.model.ScanResult;
import com.ocr.recruitment.service.RecruitmentScanService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.nio.file.Path;

@RestController
@RequestMapping("/api")
@RequiredArgsConstructor
public class ScanController {

    private final RecruitmentScanService recruitmentScanService;

    /**
     * 触发扫描：若配置了 test-image-path 则读本地截图，否则截取实时窗口
     */
    @PostMapping("/scan")
    public ScanResult scan() {
        return recruitmentScanService.scan();
    }

    /**
     * 上传 HR 提供的截图进行测试（无需登录企业账号）
     */
    @PostMapping("/scan/upload")
    public ScanResult scanUpload(@RequestParam("file") MultipartFile file) {
        return recruitmentScanService.scanFromUpload(file);
    }

    /**
     * 指定本地文件路径测试，例如：POST /api/scan/file?path=D:/boss.png
     */
    @PostMapping("/scan/file")
    public ScanResult scanFile(@RequestParam("path") String path) {
        return recruitmentScanService.scanFromFile(Path.of(path), "本地文件: " + path);
    }

    @GetMapping("/health")
    public String health() {
        return "ok";
    }
}
