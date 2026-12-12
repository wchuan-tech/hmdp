package com.xiangli.modules.user.controller;

import com.xiangli.common.interceptor.RefreshTokenInterceptor;

import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.util.StrUtil;
import com.xiangli.modules.user.dto.LoginFormDTO;
import com.xiangli.common.result.Result;
import com.xiangli.modules.user.dto.UserDTO;
import com.xiangli.modules.user.entity.User;
import com.xiangli.modules.user.entity.UserInfo;
import com.xiangli.modules.user.service.IUserInfoService;
import com.xiangli.modules.user.service.IUserService;
import com.xiangli.common.context.UserHolder;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import jakarta.annotation.Resource;
import jakarta.validation.Valid;
import jakarta.servlet.http.HttpSession;
import java.util.Map;

import static com.xiangli.common.constant.RedisConstants.LOGIN_USER_KEY;

/**
 * 用户相关接口：验证码登录/登出、当前登录用户、用户主页、签到。
 * <p>
 * 登录态用 token 表示，存放在 Redis 的 {@code login:token:{token}}，本类只负责协议层，
 * 用户上下文的解析与清理由 {@code RefreshTokenInterceptor} 完成。
 */
@Slf4j
@RestController
@RequestMapping("/user")
public class UserController {

    @Resource
    private IUserService userService;

    @Resource
    private IUserInfoService userInfoService;

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    /**
     * 发送手机验证码。
     */
    @PostMapping("code")
    public Result sendCode(@RequestParam("phone") String phone, HttpSession session) {
        return userService.sendCode(phone, session);
    }

    /**
     * 登录：手机号 + 验证码，成功后返回 token。
     */
    @PostMapping("/login")
    public Result login(@Valid @RequestBody LoginFormDTO loginForm, HttpSession session) {
        return userService.login(loginForm, session);
    }

    /**
     * 登出：删除服务端的登录态，使 token 立即失效。
     * <p>
     * 注意即使不调用，token 也会在 TTL 到期后自动失效。
     */
    @PostMapping("/logout")
    public Result logout(@RequestHeader(value = "authorization", required = false) String token) {
        if (token != null && !token.isEmpty()) {
            stringRedisTemplate.delete(LOGIN_USER_KEY + token);
        }
        return Result.ok();
    }

    /**
     * 获取当前登录用户，由拦截器写入 ThreadLocal 后从这里取出。
     */
    @GetMapping("/me")
    public Result me() {
        UserDTO user = UserHolder.getUser();
        return Result.ok(user);
    }

    /**
     * 当前用户余额（分）。
     * <p>
     * 单独查库而不是放进登录态：余额随时会变，登录态里的哈希放久了会读到旧值。
     */
    @GetMapping("/balance")
    public Result balance() {
        UserDTO current = UserHolder.getUser();
        if (current == null) {
            return Result.fail("请先登录");
        }
        User user = userService.getById(current.getId());
        return Result.ok(user == null || user.getBalance() == null ? 0L : user.getBalance());
    }

    /**
     * 修改当前用户的个人详情（城市、介绍、性别、生日）。
     */
    @PutMapping("/info")
    public Result updateInfo(@RequestBody UserInfo info) {
        UserDTO current = UserHolder.getUser();
        if (current == null) {
            return Result.fail("请先登录");
        }
        if (info == null) {
            return Result.fail("参数不能为空");
        }
        String city = StrUtil.trim(info.getCity());
        String introduce = StrUtil.trim(info.getIntroduce());
        if (city != null && city.length() > 64) {
            return Result.fail("城市名称不能超过 64 个字符");
        }
        if (introduce != null && introduce.length() > 128) {
            return Result.fail("个人介绍不能超过 128 个字符");
        }

        UserInfo update = new UserInfo();
        update.setUserId(current.getId());
        update.setCity(city);
        update.setIntroduce(introduce);
        update.setGender(info.getGender());
        update.setBirthday(info.getBirthday());
        if (!userInfoService.updateById(update)) {
            return Result.fail("用户信息不存在");
        }
        return Result.ok();
    }

    /**
     * 修改当前用户的昵称/头像。同步更新 Redis 登录态里的字段，
     * 否则 /user/me 会继续返回旧昵称。
     */
    @PutMapping("/profile")
    public Result updateProfile(@RequestBody Map<String, String> body,
                                @RequestHeader(value = "authorization", required = false) String token) {
        UserDTO current = UserHolder.getUser();
        if (current == null) {
            return Result.fail("请先登录");
        }
        String nickName = StrUtil.trim(body == null ? null : body.get("nickName"));
        if (StrUtil.isBlank(nickName)) {
            return Result.fail("昵称不能为空");
        }
        if (nickName.length() > 32) {
            return Result.fail("昵称不能超过 32 个字符");
        }
        String icon = StrUtil.trim(body.get("icon"));
        if (icon != null && icon.length() > 255) {
            return Result.fail("头像地址过长");
        }

        User user = new User();
        user.setId(current.getId());
        user.setNickName(nickName);
        if (StrUtil.isNotBlank(icon)) {
            user.setIcon(icon);
        }
        if (!userService.updateById(user)) {
            return Result.fail("保存失败");
        }

        if (StrUtil.isNotBlank(token)) {
            String key = LOGIN_USER_KEY + token;
            stringRedisTemplate.opsForHash().put(key, "nickName", nickName);
            if (StrUtil.isNotBlank(icon)) {
                stringRedisTemplate.opsForHash().put(key, "icon", icon);
            }
        }
        return Result.ok();
    }

    /**
     * 查询用户详情；第一次查看时数据库还没有记录，直接返回空。
     */
    @GetMapping("/info/{id}")
    public Result info(@PathVariable("id") Long userId) {
        UserInfo info = userInfoService.getById(userId);
        if (info == null) {
            return Result.ok();
        }
        info.setCreateTime(null);
        info.setUpdateTime(null);
        return Result.ok(info);
    }

    /**
     * 查询用户基本信息，字段裁剪为 UserDTO 以免泄露手机号等敏感信息。
     */
    @GetMapping("/{id}")
    public Result queryUserById(@PathVariable("id") Long userId) {
        User user = userService.getById(userId);
        if (user == null) {
            return Result.ok();
        }
        return Result.ok(BeanUtil.copyProperties(user, UserDTO.class));
    }

    /**
     * 当天签到，按 Bitmap 写入。
     */
    @PostMapping("/sign")
    public Result sign() {
        return userService.sign();
    }

    /**
     * 统计截止今天连续签到的天数。
     */
    @PostMapping("/sign/count")
    public Result signCount() {
        return userService.signCount();
    }
}
