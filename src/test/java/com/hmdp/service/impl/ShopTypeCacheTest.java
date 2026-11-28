package com.hmdp.service.impl;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.hmdp.entity.ShopType;
import com.hmdp.mapper.ShopTypeMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static com.hmdp.utils.RedisConstants.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ShopTypeCacheTest {
    private final ShopTypeServiceImpl service = new ShopTypeServiceImpl();
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final ValueOperations<String, String> values = mock(ValueOperations.class);
    private final ShopTypeMapper mapper = mock(ShopTypeMapper.class);

    @BeforeEach
    void setup() {
        ReflectionTestUtils.setField(service, "stringRedisTemplate", redis);
        ReflectionTestUtils.setField(service, "baseMapper", mapper);
        when(redis.opsForValue()).thenReturn(values);
    }

    @Test
    void missQueriesSortedListAndStoresIt() {
        ShopType first = new ShopType().setId(1L).setSort(1);
        ShopType second = new ShopType().setId(2L).setSort(2);
        when(mapper.selectList(any(Wrapper.class))).thenReturn(Arrays.asList(first, second));
        List<ShopType> result = service.queryTypeList();
        assertEquals(Arrays.asList(first, second), result);
        verify(mapper).selectList(argThat(query -> query.getSqlSegment().contains("ORDER BY sort ASC")));
        verify(values).set(eq(CACHE_SHOP_TYPE_LIST_KEY), contains("\"id\":1"), eq(CACHE_SHOP_TYPE_LIST_TTL), eq(TimeUnit.MINUTES));
    }

    @Test
    void hitReturnsCachedListWithoutDatabaseQuery() {
        when(values.get(CACHE_SHOP_TYPE_LIST_KEY)).thenReturn("[{\"id\":1,\"sort\":1},{\"id\":2,\"sort\":2}]");
        List<ShopType> result = service.queryTypeList();
        assertEquals(2, result.size());
        assertEquals(1L, result.get(0).getId());
        assertEquals(2L, result.get(1).getId());
        verifyNoInteractions(mapper);
    }

    @Test
    void emptyListIsCachedAndRecognizedAsAHit() {
        when(values.get(CACHE_SHOP_TYPE_LIST_KEY)).thenReturn(null, "[]");
        when(mapper.selectList(any(Wrapper.class))).thenReturn(Collections.emptyList());
        assertTrue(service.queryTypeList().isEmpty());
        assertTrue(service.queryTypeList().isEmpty());
        verify(mapper, times(1)).selectList(any(Wrapper.class));
        verify(values).set(CACHE_SHOP_TYPE_LIST_KEY, "[]", CACHE_NULL_TTL, TimeUnit.MINUTES);
    }
}
