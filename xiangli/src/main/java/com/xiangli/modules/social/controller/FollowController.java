package com.xiangli.modules.social.controller;

import com.xiangli.modules.social.entity.Follow;


import com.xiangli.common.result.Result;
import com.xiangli.modules.social.service.IFollowService;
import org.springframework.web.bind.annotation.*;

import jakarta.annotation.Resource;

/**
 * <p>
 *  前端控制器
 * </p>
 *
 * @author 虎哥
 * @since 2021-12-22
 */
@RestController
@RequestMapping("/follow")
public class FollowController {

    @Resource
    private IFollowService followService;
    @PutMapping("/{id}/{isFollow}")
    public Result follow(@PathVariable("id") Long followUserId, @PathVariable("isFollow") Boolean isFollow){
        return followService.follow(followUserId,isFollow);
    }

    @PutMapping("/or/not/{id}")
    public Result isFollow(@PathVariable("id") Long followUserId){
        return followService.isFollow(followUserId);
    }

    @GetMapping("/common/{id}")
    public Result followCommons(@PathVariable("id") Long id){
        return followService.followCommons(id);
    }

    /**
     * 某个用户关注的人，keyset 分页。
     * <p>
     * 首页只传 size；之后把上一页返回的 nextCursor 拆成 lastTime / lastId 传回来。
     * 返回 {records, hasMore, nextCursor}。
     */
    @GetMapping("/follows/{id}")
    public Result queryFollows(@PathVariable("id") Long userId,
                               @RequestParam(value = "size", defaultValue = "20") Integer size,
                               @RequestParam(value = "lastTime", required = false) String lastTime,
                               @RequestParam(value = "lastId", required = false) Long lastId) {
        return followService.queryFollows(userId, size, lastTime, lastId);
    }

    /** 某个用户的粉丝，keyset 分页，返回结构同上。 */
    @GetMapping("/fans/{id}")
    public Result queryFans(@PathVariable("id") Long userId,
                            @RequestParam(value = "size", defaultValue = "20") Integer size,
                            @RequestParam(value = "lastTime", required = false) String lastTime,
                            @RequestParam(value = "lastId", required = false) Long lastId) {
        return followService.queryFans(userId, size, lastTime, lastId);
    }
}
