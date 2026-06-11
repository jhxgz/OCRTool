package com.ocr.recruitment.service;

import lombok.AllArgsConstructor;
import lombok.Data;
import org.bytedeco.opencv.opencv_core.Rect;

/**
 * 头像红色未读角标信息
 */
@Data
@AllArgsConstructor
public class UnreadBadgeInfo {
    private Rect rect;
    private int centerY;
    private int unreadCount;

    public boolean overlapsCard(int cardStartY, int cardEndY) {
        return centerY >= cardStartY && centerY < cardEndY;
    }
}
