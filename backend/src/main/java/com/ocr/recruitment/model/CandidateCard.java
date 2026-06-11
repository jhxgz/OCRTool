package com.ocr.recruitment.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 候选人消息卡片结构化数据
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class CandidateCard {

    /** 候选人姓名，如 "杨莹" */
    private String name;

    /** 沟通职位与薪资，如 "自拍馆前台日结300-500+包吃住" */
    private String jobTitle;

    /** 最新一条消息内容 */
    private String lastMessage;

    /** 消息时间，如 "14:38" 或 "昨天" */
    private String messageTime;

    /** 未读消息数，0 表示无未读 */
    private int unreadCount;

    /** 是否检测到红色未读角标 */
    private boolean hasUnreadBadge;
}
