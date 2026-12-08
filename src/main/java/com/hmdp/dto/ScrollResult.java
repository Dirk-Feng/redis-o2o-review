package com.hmdp.dto;

import lombok.Data;

import java.util.List;

@Data
public class ScrollResult {
    // 本次滚动查询的笔记，顺序与 Redis 收件箱一致
    private List<?> list;

    // 下一次查询的时间戳上界，即本次消息的最小时间戳
    private Long minTime;

    // minTime 对应的消息中已经读取的数量，跨页同分时需要累计
    private Integer offset;
}
