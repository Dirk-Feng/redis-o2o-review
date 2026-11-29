package com.hmdp.controller;

import com.hmdp.dto.Result;
import com.hmdp.service.IShopService;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.*;

class ShopControllerTest {
    @Test
    void shopDetailDelegatesToCachedQuery() {
        IShopService service = mock(IShopService.class);
        ShopController controller = new ShopController();
        controller.shopService = service;
        Result result = Result.ok("shop");
        when(service.queryById(1L)).thenReturn(result);

        assertSame(result, controller.queryShopById(1L));
        verify(service).queryById(1L);
        verifyNoMoreInteractions(service);
    }
}
