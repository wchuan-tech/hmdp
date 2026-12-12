package com.xiangli.modules.social.service;

import com.xiangli.common.result.Result;
import com.xiangli.modules.social.entity.Follow;
import com.baomidou.mybatisplus.extension.service.IService;

/**
 * <p>
 *  服务类
 * </p>
 *
 * @author 虎哥
 * @since 2021-12-22
 */
public interface IFollowService extends IService<Follow> {

    Result follow(Long followUserId, Boolean isFollow);

    Result isFollow(Long followUserId);

    Result followCommons(Long id);

    /** 某个用户关注的人（keyset 分页：首页传 null 游标，之后传上一页返回的 lastTime/lastId）。 */
    Result queryFollows(Long userId, Integer size, String lastTime, Long lastId);

    /** 某个用户的粉丝（keyset 分页，参数同上）。 */
    Result queryFans(Long userId, Integer size, String lastTime, Long lastId);
}
