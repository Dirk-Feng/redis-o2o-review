package com.hmdp.dto;

import lombok.Data;

/**
 * 发布笔记和回填历史 Feed 时使用的笔记记录。
 */
@Data
public class BlogFeedEntry {

    private Long blogId;

    // MySQL 计算的 Unix 毫秒时间戳，用作 Feed 中的排序分数
    private Long createTimeMillis;
}
