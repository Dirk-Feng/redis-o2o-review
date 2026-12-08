package com.hmdp.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.hmdp.dto.Result;
import com.hmdp.entity.Blog;

/**
 * <p>
 *  服务类
 * </p>
 *
 * @author 虎哥
 * @since 2021-12-22
 */
public interface IBlogService extends IService<Blog> {

    // 保存笔记后同步推送到所有粉丝的 Redis 收件箱
    Result saveBlog(Blog blog);

    // 使用时间戳和同分偏移量滚动查询当前用户的关注笔记
    Result queryBlogOfFollow(Long lastId, Integer offset);

    Result queryBlogById(Long blogId);

    Result queryHotBlog(Integer current);

    Result likeBlog(Long blogId);

    Result queryBlogLikes(Long blogId);
}
