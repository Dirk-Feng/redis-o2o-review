package com.hmdp.config;

import com.hmdp.utils.UserHolder;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(controllers = InterceptorFlowTest.TestController.class)
@ContextConfiguration(classes = InterceptorFlowTest.TestApplication.class)
class InterceptorFlowTest {
    @SpringBootConfiguration
    @EnableAutoConfiguration
    @Import({MvcConfig.class, TestController.class})
    static class TestApplication { }
    @Autowired private MockMvc mvc;
    @MockBean private StringRedisTemplate redis;

    @RestController
    static class TestController {
        @GetMapping({"/shop/test", "/protected-test"})
        public String user() {
            return UserHolder.getUser() == null ? "anonymous" : UserHolder.getUser().getId().toString();
        }
    }

    @Test
    void anonymousAndInvalidTokensOnlyBlockProtectedPaths() throws Exception {
        mvc.perform(get("/shop/test")).andExpect(status().isOk()).andExpect(content().string("anonymous"));
        mvc.perform(get("/protected-test")).andExpect(status().isUnauthorized());
        HashOperations<String, Object, Object> hashes = mock(HashOperations.class);
        when(redis.opsForHash()).thenReturn(hashes);
        when(hashes.entries(anyString())).thenReturn(Collections.emptyMap());
        mvc.perform(get("/shop/test").header("authorization", "invalid"))
                .andExpect(status().isOk()).andExpect(content().string("anonymous"));
        mvc.perform(get("/protected-test").header("authorization", "invalid"))
                .andExpect(status().isUnauthorized());
        verify(redis, never()).expire(anyString(), anyLong(), any(TimeUnit.class));
        assertNull(UserHolder.getUser());
    }

    @Test
    void validTokensRefreshOnBothPathsAndDoNotLeakBetweenRequests() throws Exception {
        HashOperations<String, Object, Object> hashes = mock(HashOperations.class);
        when(redis.opsForHash()).thenReturn(hashes);
        Map<Object, Object> first = new HashMap<>();
        first.put("id", "1");
        Map<Object, Object> second = new HashMap<>();
        second.put("id", "2");
        when(hashes.entries("login:token:first")).thenReturn(first);
        when(hashes.entries("login:token:second")).thenReturn(second);
        mvc.perform(get("/shop/test").header("authorization", "first"))
                .andExpect(status().isOk()).andExpect(content().string("1"));
        assertNull(UserHolder.getUser());
        mvc.perform(get("/protected-test").header("authorization", "second"))
                .andExpect(status().isOk()).andExpect(content().string("2"));
        assertNull(UserHolder.getUser());
        mvc.perform(get("/protected-test")).andExpect(status().isUnauthorized());
        verify(redis).expire("login:token:first", 30L, TimeUnit.MINUTES);
        verify(redis).expire("login:token:second", 30L, TimeUnit.MINUTES);
    }
}
