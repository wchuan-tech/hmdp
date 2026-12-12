package com.xiangli.modules.user.service.impl;

import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.lang.UUID;
import cn.hutool.core.util.RandomUtil;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.xiangli.modules.user.dto.LoginFormDTO;
import com.xiangli.common.result.Result;
import com.xiangli.modules.user.dto.UserDTO;
import com.xiangli.modules.user.entity.User;
import com.xiangli.modules.user.mapper.UserMapper;
import com.xiangli.modules.user.service.IUserService;
import com.xiangli.common.util.RegexUtils;
import com.xiangli.common.context.UserHolder;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.connection.BitFieldSubCommands;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import jakarta.annotation.Resource;
import jakarta.servlet.http.HttpSession;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static com.xiangli.common.constant.RedisConstants.LOGIN_CODE_KEY;
import static com.xiangli.common.constant.RedisConstants.LOGIN_CODE_TTL;
import static com.xiangli.common.constant.RedisConstants.LOGIN_USER_KEY;
import static com.xiangli.common.constant.RedisConstants.LOGIN_USER_TTL;
import static com.xiangli.common.constant.RedisConstants.USER_SIGN_KEY;
import static com.xiangli.common.constant.SystemConstants.USER_NICK_NAME_PREFIX;

/**
 * 用户服务实现：验证码登录与签到统计。
 * <p>
 * 登录态不放在 Session 里，而是以 Hash 结构存 Redis（key 为 token），
 * 由拦截器解析后写入 {@link UserHolder}，因此服务本身无状态、可水平扩容。
 */
@Slf4j
@Service
public class UserServiceImpl extends ServiceImpl<UserMapper, User> implements IUserService {

    /** 签到 key 的月份后缀，例如 sign:1001:202611 */
    private static final DateTimeFormatter SIGN_MONTH_FORMATTER = DateTimeFormatter.ofPattern(":yyyyMM");

    /** 注册赠送余额（分）：演示用，真实业务不会这么做 */
    private static final long REGISTER_GIFT_BALANCE = 10_000L;

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    @Override
    public Result sendCode(String phone, HttpSession session) {
        if (RegexUtils.isPhoneInvalid(phone)) {
            return Result.fail("手机号格式错误！");
        }

        String code = RandomUtil.randomNumbers(6);
        stringRedisTemplate.opsForValue()
                .set(LOGIN_CODE_KEY + phone, code, LOGIN_CODE_TTL, TimeUnit.MINUTES);

        // 真实项目在这里接入短信服务商，当前仅打印到日志便于联调
        log.debug("发送短信验证码成功，验证码：{}", code);
        return Result.ok();
    }

    @Override
    public Result login(LoginFormDTO loginForm, HttpSession session) {
        String phone = loginForm.getPhone();
        if (RegexUtils.isPhoneInvalid(phone)) {
            return Result.fail("手机号格式错误！");
        }

        String cacheCode = stringRedisTemplate.opsForValue().get(LOGIN_CODE_KEY + phone);
        if (cacheCode == null || !cacheCode.equals(loginForm.getCode())) {
            return Result.fail("验证码错误！");
        }

        User user = query().eq("phone", phone).one();
        if (user == null) {
            user = createUserWithPhone(phone);
        }

        // 登录态以 Hash 存 Redis，字段名与 UserDTO 属性保持一致，便于拦截器直接填充
        UserDTO userDTO = BeanUtil.copyProperties(user, UserDTO.class);
        Map<String, String> userMap = new HashMap<>(4);
        userMap.put("id", String.valueOf(userDTO.getId()));
        userMap.put("nickName", userDTO.getNickName());
        userMap.put("icon", userDTO.getIcon());

        String token = UUID.randomUUID().toString(true);
        String tokenKey = LOGIN_USER_KEY + token;
        stringRedisTemplate.opsForHash().putAll(tokenKey, userMap);
        stringRedisTemplate.expire(tokenKey, LOGIN_USER_TTL, TimeUnit.MINUTES);

        return Result.ok(token);
    }

    @Override
    public Result sign() {
        Long userId = UserHolder.getUser().getId();
        LocalDateTime now = LocalDateTime.now();
        String key = USER_SIGN_KEY + userId + now.format(SIGN_MONTH_FORMATTER);
        // Bitmap 用「当月第几天 - 1」作为偏移量，一天一个 bit
        stringRedisTemplate.opsForValue().setBit(key, now.getDayOfMonth() - 1, true);
        return Result.ok();
    }

    @Override
    public Result signCount() {
        Long userId = UserHolder.getUser().getId();
        LocalDateTime now = LocalDateTime.now();
        String key = USER_SIGN_KEY + userId + now.format(SIGN_MONTH_FORMATTER);
        int dayOfMonth = now.getDayOfMonth();

        // 取出本月截止今天的所有 bit，得到一个十进制数，最低位是今天
        List<Long> result = stringRedisTemplate.opsForValue().bitField(
                key,
                BitFieldSubCommands.create()
                        .get(BitFieldSubCommands.BitFieldType.unsigned(dayOfMonth)).valueAt(0));
        if (result == null || result.isEmpty() || result.get(0) == null || result.get(0) == 0) {
            return Result.ok(0);
        }

        int count = 0;
        long num = result.get(0);
        while ((num & 1) == 1) {
            count++;
            num >>>= 1;
        }
        return Result.ok(count);
    }

    private User createUserWithPhone(String phone) {
        User user = new User();
        user.setPhone(phone);
        user.setNickName(USER_NICK_NAME_PREFIX + RandomUtil.randomString(10));
        // 演示环境：新用户送 100 元余额，方便直接体验秒杀支付
        user.setBalance(REGISTER_GIFT_BALANCE);
        save(user);
        return user;
    }
}
