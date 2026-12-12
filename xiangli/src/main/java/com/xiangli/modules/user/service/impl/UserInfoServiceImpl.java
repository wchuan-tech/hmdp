package com.xiangli.modules.user.service.impl;

import com.xiangli.modules.user.entity.UserInfo;
import com.xiangli.modules.user.mapper.UserInfoMapper;
import com.xiangli.modules.user.service.IUserInfoService;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import org.springframework.stereotype.Service;

/**
 * 用户详情（tb_user_info）服务实现，当前只提供 MyBatis-Plus 的通用 CRUD。
 */
@Service
public class UserInfoServiceImpl extends ServiceImpl<UserInfoMapper, UserInfo> implements IUserInfoService {

}
