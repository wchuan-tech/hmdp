package com.xiangli.modules.user.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.xiangli.modules.user.dto.LoginFormDTO;
import com.xiangli.common.result.Result;
import com.xiangli.modules.user.entity.User;

import jakarta.servlet.http.HttpSession;

/**
 * <p>
 *  服务类
 * </p>
 *
 * @author 虎哥
 * @since 2021-12-22
 */
public interface IUserService extends IService<User> {

    Result sendCode(String phone, HttpSession session);

    Result login(LoginFormDTO loginForm, HttpSession session);

    Result sign();

    Result signCount();
}
