package com.hmdp.service.impl;

import cn.hutool.core.bean.BeanUtil;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hmdp.dto.Result;
import com.hmdp.dto.UserDTO;
import com.hmdp.entity.Blog;
import com.hmdp.entity.User;
import com.hmdp.mapper.BlogMapper;
import com.hmdp.service.IBlogService;
import com.hmdp.service.IUserService;
import com.hmdp.utils.SystemConstants;
import com.hmdp.utils.UserHolder;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static com.hmdp.utils.RedisConstants.BLOG_LIKED_KEY;

/**
 * <p>
 *  服务实现类
 * </p>
 *
 * @author 虎哥
 * @since 2021-12-22
 */
@Service
public class BlogServiceImpl extends ServiceImpl<BlogMapper, Blog> implements IBlogService {

    // 详情页最多展示最早点赞的五位用户
    private static final int BLOG_LIKE_USER_LIMIT = 5;

    // 用于查询笔记发布者的展示信息
    @Resource
    private IUserService userService;

    // 通过 Redis ZSet 记录每篇笔记的点赞用户 ID，以点赞时间戳作为分数
    @Resource
    private StringRedisTemplate stringRedisTemplate;

    @Override
    public Result queryBlogById(Long blogId) {
        // 校验笔记 ID，避免无效的数据库查询
        if (blogId == null || blogId <= 0) {
            return Result.fail("探店笔记 ID 无效");
        }

        // 查询笔记，区分无效 ID 和笔记不存在
        Blog blog = getById(blogId);
        if (blog == null) {
            return Result.fail("探店笔记不存在");
        }

        // 查询发布者并填充详情页需要的展示信息
        User blogAuthor = userService.getById(blog.getUserId());
        if (blogAuthor == null) {
            return Result.fail("探店笔记发布者不存在");
        }
        fillBlogAuthorInfo(blog, blogAuthor);
        fillBlogLikeStatus(blog);

        return Result.ok(blog);
    }

    @Override
    public Result queryHotBlog(Integer current) {
        // 按点赞数从高到低查询当前页，沿用原有分页规则
        Page<Blog> hotBlogPage = query()
                .orderByDesc("liked")
                .page(new Page<>(current, SystemConstants.MAX_PAGE_SIZE));
        List<Blog> hotBlogs = hotBlogPage.getRecords();

        // 逐条补全发布者信息和当前用户的点赞状态
        for (Blog hotBlog : hotBlogs) {
            User blogAuthor = userService.getById(hotBlog.getUserId());
            fillBlogAuthorInfo(hotBlog, blogAuthor);
            fillBlogLikeStatus(hotBlog);
        }

        return Result.ok(hotBlogs);
    }

    // 根据 Redis 中的点赞关系切换状态，数据库计数更新成功后再写集合
    @Override
    public Result likeBlog(Long blogId) {
        // 校验登录状态和笔记 ID
        UserDTO currentUser = UserHolder.getUser();
        if (currentUser == null || currentUser.getId() == null) {
            return Result.fail("请先登录");
        }
        if (blogId == null || blogId <= 0) {
            return Result.fail("探店笔记 ID 无效");
        }

        // 查询点赞时间戳，分数存在即表示当前用户已点赞
        String userId = currentUser.getId().toString();
        String blogLikedKey = BLOG_LIKED_KEY + blogId;
        Double likeScore = stringRedisTemplate.opsForZSet().score(blogLikedKey, userId);

        // 首次点赞时增加计数，历史记录中的空计数按零处理
        if (likeScore == null) {
            boolean likeCountUpdated = update()
                    .setSql("liked = COALESCE(liked, 0) + 1")
                    .eq("id", blogId)
                    .update();
            if (!likeCountUpdated) {
                return Result.fail("探店笔记点赞失败");
            }
            stringRedisTemplate.opsForZSet().add(blogLikedKey, userId, System.currentTimeMillis());
            return Result.ok();
        }

        // 仅在计数大于零时扣减，避免取消点赞导致负数
        boolean likeCountUpdated = update()
                .setSql("liked = liked - 1")
                .eq("id", blogId)
                .gt("liked", 0)
                .update();
        if (!likeCountUpdated) {
            return Result.fail("探店笔记取消点赞失败");
        }
        stringRedisTemplate.opsForZSet().remove(blogLikedKey, userId);
        return Result.ok();
    }

    @Override
    public Result queryBlogLikes(Long blogId) {
        if (blogId == null || blogId <= 0) {
            return Result.fail("探店笔记 ID 无效");
        }

        // 按分数从小到大读取最早点赞的用户
        String blogLikedKey = BLOG_LIKED_KEY + blogId;
        Set<String> likedUserIds = stringRedisTemplate.opsForZSet()
                .range(blogLikedKey, 0, BLOG_LIKE_USER_LIMIT - 1);
        if (likedUserIds == null || likedUserIds.isEmpty()) {
            return Result.ok(Collections.emptyList());
        }

        // 将成员转换为 Long，确保拼入排序 SQL 的参数均为数字
        List<Long> orderedUserIds = likedUserIds.stream()
                .map(Long::valueOf)
                .collect(Collectors.toList());
        String userIdOrder = orderedUserIds.stream()
                .map(String::valueOf)
                .collect(Collectors.joining(","));

        // 批量查询展示字段，用 FIELD 保留 Redis 返回顺序
        List<User> likedUsers = userService.query()
                .select("id", "nick_name", "icon")
                .in("id", orderedUserIds)
                .last("ORDER BY FIELD(id, " + userIdOrder + ")")
                .list();

        List<UserDTO> likedUserDTOs = likedUsers.stream()
                .map(likedUser -> BeanUtil.copyProperties(likedUser, UserDTO.class))
                .collect(Collectors.toList());
        return Result.ok(likedUserDTOs);
    }

    // 游客默认未点赞，只有登录用户需要查询集合成员关系
    private void fillBlogLikeStatus(Blog blog) {
        UserDTO currentUser = UserHolder.getUser();
        if (currentUser == null || currentUser.getId() == null) {
            blog.setIsLike(false);
            return;
        }

        String blogLikedKey = BLOG_LIKED_KEY + blog.getId();
        String userId = currentUser.getId().toString();
        Double likeScore = stringRedisTemplate.opsForZSet().score(blogLikedKey, userId);
        blog.setIsLike(likeScore != null);
    }

    // 使用 Blog 的展示字段承载发布者信息，避免返回完整的用户对象
    private void fillBlogAuthorInfo(Blog blog, User blogAuthor) {
        blog.setName(blogAuthor.getNickName());
        blog.setIcon(blogAuthor.getIcon());
    }
}
