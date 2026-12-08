package com.hmdp.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hmdp.dto.BlogFeedEntry;
import com.hmdp.entity.Blog;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * <p>
 *  Mapper 接口
 * </p>
 *
 * @author 虎哥
 * @since 2021-12-22
 */
public interface BlogMapper extends BaseMapper<Blog> {

    // create_time 是 TIMESTAMP；在数据库中转换为 Unix 毫秒值，统一发布与回填的时间语义。
    // 当前字段为秒精度，乘 1000 后仍是毫秒单位，同一秒内的笔记会拥有相同分数。
    @Select("SELECT id AS blog_id, "
            + "CAST(UNIX_TIMESTAMP(create_time) * 1000 AS UNSIGNED) AS create_time_millis "
            + "FROM tb_blog WHERE id = #{blogId}")
    BlogFeedEntry selectFeedEntryById(@Param("blogId") Long blogId);

    // 历史回填只需要笔记 ID 和原始创建时间，不加载正文和图片
    @Select("SELECT id AS blog_id, "
            + "CAST(UNIX_TIMESTAMP(create_time) * 1000 AS UNSIGNED) AS create_time_millis "
            + "FROM tb_blog WHERE user_id = #{authorId}")
    List<BlogFeedEntry> selectFeedEntriesByAuthorId(@Param("authorId") Long authorId);
}
