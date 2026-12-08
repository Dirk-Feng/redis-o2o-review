package com.hmdp.service.impl;

import cn.hutool.core.bean.BeanUtil;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hmdp.dto.BlogFeedEntry;
import com.hmdp.dto.Result;
import com.hmdp.dto.ScrollResult;
import com.hmdp.dto.UserDTO;
import com.hmdp.entity.Blog;
import com.hmdp.entity.Follow;
import com.hmdp.entity.User;
import com.hmdp.mapper.BlogMapper;
import com.hmdp.service.IBlogService;
import com.hmdp.service.IFollowService;
import com.hmdp.service.IUserService;
import com.hmdp.utils.SystemConstants;
import com.hmdp.utils.UserHolder;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static com.hmdp.utils.RedisConstants.BLOG_LIKED_KEY;
import static com.hmdp.utils.RedisConstants.FEED_KEY;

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

    // 沿用课程的关注页大小，便于观察时间戳游标的滚动过程
    private static final int FEED_PAGE_SIZE = 2;

    // 从关注关系中查询作者的粉丝，用于发布时的同步写扩散
    @Resource
    private IFollowService followService;

    // 用于查询笔记发布者的展示信息
    @Resource
    private IUserService userService;

    // 使用 Redis ZSet 保存点赞关系及粉丝 Feed 收件箱
    @Resource
    private StringRedisTemplate stringRedisTemplate;

    // 先完成单条 MySQL 写入，再同步推送；MySQL 与 Redis 不属于同一事务
    @Override
    public Result saveBlog(Blog blog) {
        // 1. 获取当前登录用户，以登录身份确定作者
        UserDTO currentUser = UserHolder.getUser();
        if (currentUser == null || currentUser.getId() == null) {
            return Result.fail("请先登录");
        }
        Long authorId = currentUser.getId();
        blog.setUserId(authorId);

        // 2. 保存笔记，写入成功后使用 MySQL 回填的笔记 ID
        boolean blogSaved = save(blog);
        if (!blogSaved) {
            return Result.fail("发布探店笔记失败");
        }
        Long blogId = blog.getId();

        // MySQL 默认生成的 create_time 不会自动回填到 Blog，重新读取实际落库的时间。
        // 直接使用数据库计算的 Unix 毫秒值，不把无时区的 LocalDateTime 当成本地时间转换。
        BlogFeedEntry savedBlog = baseMapper.selectFeedEntryById(blogId);
        long createTimeMillis = savedBlog.getCreateTimeMillis();

        // 3. follow_user_id 是被关注的作者，user_id 才是接收推送的粉丝
        List<Follow> followerList = followService.query()
                .eq("follow_user_id", authorId)
                .list();

        // 4. 将笔记 ID 写入每个粉丝的收件箱，分数始终使用原始创建时间
        for (Follow follower : followerList) {
            Long followerId = follower.getUserId();
            String feedKey = FEED_KEY + followerId;
            stringRedisTemplate.opsForZSet().add(feedKey, blogId.toString(), createTimeMillis);
        }

        return Result.ok(blogId);
    }

    // 以笔记创建时间倒序读取收件箱，用同分偏移量避免时间戳重复时漏读
    @Override
    public Result queryBlogOfFollow(Long lastId, Integer offset) {
        // 1. 校验登录状态和分页边界
        UserDTO currentUser = UserHolder.getUser();
        if (currentUser == null || currentUser.getId() == null) {
            return Result.fail("请先登录");
        }
        if (lastId == null || lastId < 0 || offset == null || offset < 0) {
            return Result.fail("滚动分页参数无效");
        }

        // 2. 从当前用户的收件箱滚动查询，Java API 的分数顺序为 min、max
        String feedKey = FEED_KEY + currentUser.getId();
        Set<ZSetOperations.TypedTuple<String>> feedEntries = stringRedisTemplate.opsForZSet()
                .reverseRangeByScoreWithScores(feedKey, 0, lastId, offset, FEED_PAGE_SIZE);

        // 3. 前端在 data 不存在时结束本次加载，兼容空收件箱与翻页结束
        if (feedEntries == null || feedEntries.isEmpty()) {
            return Result.ok();
        }

        // 4. 提取笔记 ID，并统计本页最小时间戳对应的消息数
        List<Long> blogIds = new ArrayList<>(feedEntries.size());
        long minTime = 0;
        int nextOffset = 0;
        for (ZSetOperations.TypedTuple<String> feedEntry : feedEntries) {
            blogIds.add(Long.valueOf(feedEntry.getValue()));
            long createTimeMillis = feedEntry.getScore().longValue();
            if (createTimeMillis == minTime) {
                nextOffset++;
            } else {
                minTime = createTimeMillis;
                nextOffset = 1;
            }
        }

        // 仍停留在上次的同一时间戳时，需要加上前几页已读的同分消息数；
        // 一旦进入更早的时间戳，nextOffset 只保留本页在该时间戳已读的数量
        if (minTime == lastId) {
            nextOffset += offset;
        }

        // 5. 批量查询笔记，ID 先转为 Long，再用 FIELD 保留 Redis 返回顺序
        String blogIdOrder = blogIds.stream()
                .map(String::valueOf)
                .collect(Collectors.joining(","));
        List<Blog> blogs = query()
                .in("id", blogIds)
                .last("ORDER BY FIELD(id, " + blogIdOrder + ")")
                .list();

        // 6. 复用现有逻辑补充作者展示信息和当前用户的点赞状态
        for (Blog blog : blogs) {
            User blogAuthor = userService.getById(blog.getUserId());
            fillBlogAuthorInfo(blog, blogAuthor);
            fillBlogLikeStatus(blog);
        }

        // 7. 返回本页数据及下一页使用的游标
        ScrollResult scrollResult = new ScrollResult();
        scrollResult.setList(blogs);
        scrollResult.setMinTime(minTime);
        scrollResult.setOffset(nextOffset);
        return Result.ok(scrollResult);
    }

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
