package com.hmdp.service.impl;

import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.bean.copier.CopyOptions;
import cn.hutool.core.util.RandomUtil;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hmdp.dto.LoginFormDTO;
import com.hmdp.dto.Result;
import com.hmdp.dto.UserDTO;
import com.hmdp.entity.User;
import com.hmdp.mapper.UserMapper;
import com.hmdp.service.IUserService;
import com.hmdp.utils.RegexUtils;
import com.hmdp.utils.UserHolder;
import org.springframework.data.redis.connection.BitFieldSubCommands;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import javax.servlet.http.HttpSession;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static com.hmdp.utils.RedisConstants.*;
import static com.hmdp.utils.SystemConstants.USER_NICK_NAME_PREFIX;

/**
 * <p>
 * 服务实现类
 * </p>
 *
 * @author 虎哥
 * @since 2021-12-22
 */
@Service
public class UserServiceImpl extends ServiceImpl<UserMapper, User> implements IUserService {

    // 签到 Key 的月份后缀，确保每个自然月使用独立 Bitmap
    private static final DateTimeFormatter SIGN_MONTH_FORMATTER = DateTimeFormatter.ofPattern("yyyyMM");

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    @Override
    public Result sendCode(String phone, HttpSession session) {
        if (RegexUtils.isPhoneInvalid(phone))
        {
            return Result.fail("phone error");
        }
        String code = RandomUtil.randomNumbers(6);
//        session.setAttribute("code", code);
        stringRedisTemplate.opsForValue()
                .set(LOGIN_CODE_KEY + phone, code, LOGIN_CODE_TTL, TimeUnit.MINUTES);
        log.debug("发送短信验证码成功 "+ code);

        return Result.ok();
    }

    @Override
    public Result login(LoginFormDTO loginForm, HttpSession session) {
        // 校验手机号

        String phone = loginForm.getPhone();
        if (RegexUtils.isPhoneInvalid(phone))
        {
            return Result.fail("phone error");
        }
        //Object cacheCode = session.getAttribute("code");
        // 检查验证码
        String cacheCode = stringRedisTemplate.opsForValue().get(LOGIN_CODE_KEY + phone);

        if (cacheCode == null ||  !cacheCode.equals(loginForm.getCode()))
        {
            return Result.fail("code error");
        }

        // 查询手机号 mybatisplus
        User user = query().eq("phone", phone).one();
        if (user == null)
        {
            user = createUserWithPhone(phone);
        }
        // session.setAttribute("user", BeanUtil.copyProperties(user, UserDTO.class));
        // 保存到redis
        // 随机token作为登录令牌
        // User
        String token = UUID.randomUUID().toString();
        UserDTO userDTO = BeanUtil.copyProperties(user, UserDTO.class);
        Map<String, Object> userMap = BeanUtil.beanToMap(userDTO, new HashMap<>(),
                CopyOptions.
                        create().
                        setIgnoreNullValue(true).
                        setFieldValueEditor((fieldName, fieldValue) -> fieldValue.toString()));

        stringRedisTemplate.opsForHash().putAll(LOGIN_USER_KEY + token, userMap);
        stringRedisTemplate.expire(LOGIN_USER_KEY + token, LOGIN_USER_TTL, TimeUnit.MINUTES);

        return Result.ok(token);
    }

    @Override
    public Result sign() {
        // 1. 获取当前登录用户 ID
        UserDTO currentUser = UserHolder.getUser();
        if (currentUser == null || currentUser.getId() == null) {
            return Result.fail("请先登录");
        }
        Long userId = currentUser.getId();

        // 2. 使用同一个日期计算签到月份和当天日期
        LocalDate currentDate = LocalDate.now();
        String yearMonth = currentDate.format(SIGN_MONTH_FORMATTER);

        // 3. 每个用户每月使用一个签到 Bitmap
        String signKey = USER_SIGN_KEY + userId + ":" + yearMonth;

        // 4. 每月 1 日对应第 0 位
        int dayOfMonth = currentDate.getDayOfMonth();
        int offset = dayOfMonth - 1;

        // 5. 重复签到仍将同一位设为 1
        stringRedisTemplate.opsForValue().setBit(signKey, offset, true);

        // 6. 返回签到成功
        return Result.ok();
    }

    @Override
    public Result signCount() {
        // 1. 获取当前登录用户 ID
        UserDTO currentUser = UserHolder.getUser();
        if (currentUser == null || currentUser.getId() == null) {
            return Result.fail("请先登录");
        }
        Long userId = currentUser.getId();

        // 2. 使用同一个日期确定月份和读取位数
        LocalDate currentDate = LocalDate.now();
        String yearMonth = currentDate.format(SIGN_MONTH_FORMATTER);
        int dayOfMonth = currentDate.getDayOfMonth();

        // 3. 使用与每日签到相同的月度 Bitmap
        String signKey = USER_SIGN_KEY + userId + ":" + yearMonth;

        // 4. 一次读取本月 1 日到今天的签到位，今天位于结果的最低位
        List<Long> signBitFields = stringRedisTemplate.opsForValue().bitField(
                signKey,
                BitFieldSubCommands.create()
                        .get(BitFieldSubCommands.BitFieldType.unsigned(dayOfMonth))
                        .valueAt(0)
        );
        if (signBitFields == null || signBitFields.isEmpty() || signBitFields.get(0) == null) {
            return Result.ok(0);
        }

        // 5. 从今天倒推，遇到第一个未签到日就停止
        long signBits = signBitFields.get(0);
        int continuousSignDays = 0;
        while ((signBits & 1L) != 0) {
            continuousSignDays++;
            signBits >>>= 1;
        }

        // 6. 返回本月连续签到天数
        return Result.ok(continuousSignDays);
    }

    private User createUserWithPhone(String phone)
    {
        User user = new User();
        user.setPhone(phone);
        user.setNickName(USER_NICK_NAME_PREFIX + RandomUtil.randomNumbers(6));
        save(user);
        return user;
    }
}
