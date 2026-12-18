package com.xiangli.modules.content.service.impl;

import com.xiangli.common.context.UserHolder;
import com.xiangli.modules.content.entity.Blog;
import com.xiangli.modules.user.dto.UserDTO;
import com.xiangli.modules.user.service.UserProfileQuery;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BlogServiceImplTest {
    private final BlogServiceImpl service = new BlogServiceImpl();
    private final UserProfileQuery userProfiles = mock(UserProfileQuery.class);
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(service, "userProfiles", userProfiles);
        ReflectionTestUtils.setField(service, "stringRedisTemplate", redis);
    }

    @AfterEach
    void clearUser() {
        UserHolder.removeUser();
    }

    @Test
    void enrichesLikeStatesFromOnePipelineAndKeepsBlogOrderAndOtherFields() throws Exception {
        UserDTO viewer = new UserDTO();
        viewer.setId(42L);
        UserHolder.saveUser(viewer);
        UserDTO author = new UserDTO();
        author.setNickName("author");
        author.setIcon("author.png");
        when(userProfiles.byId(List.of(10L, 11L, 10L))).thenReturn(Map.of(10L, author));

        List<Blog> blogs = List.of(
                new Blog().setId(1L).setUserId(10L).setLiked(8),
                new Blog().setId(2L).setUserId(11L).setLiked(3),
                new Blog().setId(3L).setUserId(10L).setLiked(1));
        AtomicReference<RedisConnection> usedConnection = new AtomicReference<>();
        doAnswer(invocation -> {
            RedisCallback<?> callback = invocation.getArgument(0);
            RedisConnection connection = mock(RedisConnection.class);
            usedConnection.set(connection);
            callback.doInRedis(connection);
            return Arrays.asList(0.5d, null, 0.0d);
        }).when(redis).executePipelined(any(RedisCallback.class));

        invokeEnrich(blogs);

        assertEquals(List.of(1L, 2L, 3L), blogs.stream().map(Blog::getId).toList());
        assertEquals(List.of(true, false, true), blogs.stream().map(Blog::getIsLike).toList());
        assertEquals(List.of(8, 3, 1), blogs.stream().map(Blog::getLiked).toList());
        assertEquals("author", blogs.get(0).getName());
        assertEquals("author.png", blogs.get(0).getIcon());
        assertNull(blogs.get(1).getName());
        verify(usedConnection.get(), times(3)).zScore(any(byte[].class), any(byte[].class));
        verify(redis, never()).opsForZSet();
    }

    @Test
    void anonymousAndEmptyRequestsDoNotReadLikeZsetsOrChangeExistingLikeField() throws Exception {
        Blog blog = new Blog().setId(1L).setUserId(7L).setIsLike(true);
        when(userProfiles.byId(List.of(7L))).thenReturn(Map.of());

        invokeEnrich(List.of(blog));
        invokeEnrich(List.of());

        assertTrue(blog.getIsLike());
        verify(userProfiles).byId(List.of(7L));
        verify(userProfiles).byId(List.of());
        verify(redis, never()).executePipelined(any(RedisCallback.class));
        verify(redis, never()).opsForZSet();
    }

    @Test
    void singleBlogUsesOnePipelinedScoreAndKeepsUnlikedFalse() throws Exception {
        UserDTO viewer = new UserDTO();
        viewer.setId(42L);
        UserHolder.saveUser(viewer);
        when(userProfiles.byId(List.of(7L))).thenReturn(Map.of());
        AtomicReference<RedisConnection> usedConnection = new AtomicReference<>();
        doAnswer(invocation -> {
            RedisCallback<?> callback = invocation.getArgument(0);
            RedisConnection connection = mock(RedisConnection.class);
            usedConnection.set(connection);
            callback.doInRedis(connection);
            return Arrays.asList((Object) null);
        }).when(redis).executePipelined(any(RedisCallback.class));

        Blog blog = new Blog().setId(5L).setUserId(7L);
        invokeEnrich(List.of(blog));

        assertFalse(blog.getIsLike());
        verify(usedConnection.get()).zScore(any(byte[].class), any(byte[].class));
        verify(redis, never()).opsForZSet();
    }

    @SuppressWarnings("unchecked")
    @Test
    void fallsBackToOriginalPerBlogQueriesWhenPipelineFails() throws Exception {
        UserDTO viewer = new UserDTO();
        viewer.setId(42L);
        UserHolder.saveUser(viewer);
        when(userProfiles.byId(anyList())).thenReturn(Map.of());
        ZSetOperations<String, String> zset = mock(ZSetOperations.class);
        when(redis.opsForZSet()).thenReturn(zset);
        when(zset.score("blog:liked:1", "42")).thenReturn(10.0);
        when(zset.score("blog:liked:2", "42")).thenReturn(null);
        doThrow(new IllegalStateException("pipeline unavailable"))
                .when(redis).executePipelined(any(RedisCallback.class));

        List<Blog> blogs = List.of(new Blog().setId(1L).setUserId(10L),
                new Blog().setId(2L).setUserId(11L));
        invokeEnrich(blogs);

        assertEquals(List.of(true, false), blogs.stream().map(Blog::getIsLike).toList());
        verify(zset).score("blog:liked:1", "42");
        verify(zset).score("blog:liked:2", "42");
    }

    private void invokeEnrich(List<Blog> blogs) throws Exception {
        var method = BlogServiceImpl.class.getDeclaredMethod("enrich", List.class);
        method.setAccessible(true);
        method.invoke(service, blogs);
    }
}
