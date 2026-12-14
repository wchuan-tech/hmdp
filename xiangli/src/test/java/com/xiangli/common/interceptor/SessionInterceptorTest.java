package com.xiangli.common.interceptor;

import com.xiangli.common.context.UserHolder;
import com.xiangli.modules.user.dto.UserDTO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SessionInterceptorTest {
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final HashOperations<String, Object, Object> hashes = mock(HashOperations.class);
    private final RefreshTokenInterceptor refresh = new RefreshTokenInterceptor(redis);
    private final LoginInterceptor login = new LoginInterceptor();
    private final MockHttpServletRequest request = new MockHttpServletRequest();
    private final MockHttpServletResponse response = new MockHttpServletResponse();

    @AfterEach
    void cleanup() {
        UserHolder.removeUser();
    }

    @Test
    void noTokenSkipsRedisAndProtectedRequestsReturn401() throws Exception {
        UserHolder.saveUser(new UserDTO());
        assertTrue(refresh.preHandle(request, response, this));
        assertFalse(login.preHandle(request, response, this));
        assertEquals(401, response.getStatus());
        verifyNoInteractions(redis);
    }

    @Test
    void timeoutDegradesToGuestAndProtectedRequestsReturn503() throws Exception {
        when(redis.opsForHash()).thenReturn(hashes);
        when(hashes.entries(anyString())).thenThrow(new QueryTimeoutException("timeout"));
        for (int i = 0; i < 2; i++) {
            var req = new MockHttpServletRequest();
            req.addHeader("authorization", "demo");
            assertTrue(refresh.preHandle(req, response, this));
            assertNull(UserHolder.getUser());
            assertFalse(login.preHandle(req, response, this));
            assertEquals(503, response.getStatus());
        }
        verify(hashes).entries(anyString());
    }

    @Test
    void failedRenewalRetainsVerifiedIdentityOnlyDuringRequest() throws Exception {
        request.addHeader("authorization", "demo");
        when(redis.opsForHash()).thenReturn(hashes);
        when(hashes.entries(anyString())).thenReturn(Map.of("id", "7"));
        when(redis.expire(anyString(), anyLong(), any(TimeUnit.class))).thenThrow(new QueryTimeoutException("timeout"));
        assertTrue(refresh.preHandle(request, response, this));
        assertTrue(login.preHandle(request, response, this));
        assertEquals(7L, UserHolder.getUser().getId());
        refresh.afterCompletion(request, response, this, null);
        assertNull(UserHolder.getUser());
    }
}
