package com.hmdp.service.impl;

import cn.hutool.core.bean.BeanUtil;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hmdp.dto.BlogFeedEntry;
import com.hmdp.dto.Result;
import com.hmdp.dto.UserDTO;
import com.hmdp.entity.Blog;
import com.hmdp.entity.Follow;
import com.hmdp.entity.User;
import com.hmdp.mapper.BlogMapper;
import com.hmdp.mapper.FollowMapper;
import com.hmdp.service.IFollowService;
import com.hmdp.service.IUserService;
import com.hmdp.utils.UserHolder;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static com.hmdp.utils.RedisConstants.FEED_KEY;
import static com.hmdp.utils.RedisConstants.FOLLOW_KEY;

/**
 * <p>
 *  服务实现类
 * </p>
 *
 * @author 虎哥
 * @since 2021-12-22
 */
@Service
public class FollowServiceImpl extends ServiceImpl<FollowMapper, Follow> implements IFollowService {

    // 添加关注前确认目标用户存在
    @Resource
    private IUserService userService;

    // 只查询 Feed 所需的笔记信息，避免与依赖关注服务的 BlogService 形成循环依赖
    @Resource
    private BlogMapper blogMapper;

    // 维护主动关注集合，并同步回填或清理当前用户的 Feed 收件箱
    @Resource
    private StringRedisTemplate stringRedisTemplate;

    // 单条关注关系写入完成后再同步 Redis；MySQL 与 Redis 不属于同一事务
    @Override
    public Result follow(Long targetUserId, Boolean isFollow) {
        // 1. 校验登录状态和请求指定的目标状态
        UserDTO currentUser = UserHolder.getUser();
        if (currentUser == null || currentUser.getId() == null) {
            return Result.fail("请先登录");
        }
        if (targetUserId == null || targetUserId <= 0) {
            return Result.fail("目标用户 ID 无效");
        }
        if (isFollow == null) {
            return Result.fail("请指定关注状态");
        }
        Long currentUserId = currentUser.getId();
        String currentUserFollowKey = FOLLOW_KEY + currentUserId;
        String targetUserMember = targetUserId.toString();
        String feedKey = FEED_KEY + currentUserId;

        if (!isFollow) {
            // 2. 删除指定方向的关注关系，关系已不存在时也继续清理残留 Feed
            remove(Wrappers.<Follow>query()
                    .eq("user_id", currentUserId)
                    .eq("follow_user_id", targetUserId));
            stringRedisTemplate.opsForSet().remove(currentUserFollowKey, targetUserMember);

            // 3. 仅移除该作者的笔记，不影响当前用户关注的其他作者
            List<Blog> authorBlogs = blogMapper.selectList(Wrappers.<Blog>query()
                    .select("id")
                    .eq("user_id", targetUserId));
            for (Blog authorBlog : authorBlogs) {
                String blogId = authorBlog.getId().toString();
                stringRedisTemplate.opsForZSet().remove(feedKey, blogId);
            }
            return Result.ok();
        }

        // 2. 确认目标用户可被关注
        if (currentUserId.equals(targetUserId)) {
            return Result.fail("不能关注自己");
        }
        if (userService.getById(targetUserId) == null) {
            return Result.fail("目标用户不存在");
        }

        // 3. 只有尚未关注时才新增关系，重复关注也继续补齐收件箱
        if (!hasFollowRelation(currentUserId, targetUserId)) {
            Follow followRelation = new Follow()
                    .setUserId(currentUserId)
                    .setFollowUserId(targetUserId);
            boolean followSaved = save(followRelation);
            if (!followSaved) {
                return Result.fail("关注失败");
            }
        }
        stringRedisTemplate.opsForSet().add(currentUserFollowKey, targetUserMember);

        // 4. 全量回填历史笔记；ZADD 按笔记 ID 去重，并保持原始创建时间的排序
        List<BlogFeedEntry> historicalBlogs = blogMapper.selectFeedEntriesByAuthorId(targetUserId);
        for (BlogFeedEntry historicalBlog : historicalBlogs) {
            String blogId = historicalBlog.getBlogId().toString();
            long createTimeMillis = historicalBlog.getCreateTimeMillis();
            stringRedisTemplate.opsForZSet().add(feedKey, blogId, createTimeMillis);
        }
        return Result.ok();
    }

    @Override
    public Result isFollow(Long targetUserId) {
        // 登录用户才能查询自己的关注状态
        UserDTO currentUser = UserHolder.getUser();
        if (currentUser == null || currentUser.getId() == null) {
            return Result.fail("请先登录");
        }
        if (targetUserId == null || targetUserId <= 0) {
            return Result.fail("目标用户 ID 无效");
        }

        return Result.ok(hasFollowRelation(currentUser.getId(), targetUserId));
    }

    @Override
    public Result queryCommonFollows(Long targetUserId) {
        // 校验登录状态及目标用户 ID
        UserDTO currentUser = UserHolder.getUser();
        if (currentUser == null || currentUser.getId() == null) {
            return Result.fail("请先登录");
        }
        if (targetUserId == null || targetUserId <= 0) {
            return Result.fail("目标用户 ID 无效");
        }
        Long currentUserId = currentUser.getId();

        // 取两人的主动关注集合交集
        String currentUserFollowKey = FOLLOW_KEY + currentUserId;
        String targetUserFollowKey = FOLLOW_KEY + targetUserId;
        Set<String> commonFollowUserIds = stringRedisTemplate.opsForSet()
                .intersect(currentUserFollowKey, targetUserFollowKey);
        if (commonFollowUserIds == null || commonFollowUserIds.isEmpty()) {
            return Result.ok(Collections.emptyList());
        }

        // 批量查询共同关注用户的展示字段
        List<Long> commonUserIds = commonFollowUserIds.stream()
                .map(Long::valueOf)
                .collect(Collectors.toList());
        List<User> commonFollowUsers = userService.query()
                .select("id", "nick_name", "icon")
                .in("id", commonUserIds)
                .list();

        List<UserDTO> commonFollowUserDTOs = commonFollowUsers.stream()
                .map(commonFollowUser -> BeanUtil.copyProperties(commonFollowUser, UserDTO.class))
                .collect(Collectors.toList());
        return Result.ok(commonFollowUserDTOs);
    }

    // 同时匹配发起方与目标方，保证关注关系的方向
    private boolean hasFollowRelation(Long currentUserId, Long targetUserId) {
        int existingFollowCount = query()
                .eq("user_id", currentUserId)
                .eq("follow_user_id", targetUserId)
                .count();
        return existingFollowCount > 0;
    }
}
