package com.hmdp.service.impl;

import com.hmdp.entity.VoucherOrder;
import com.hmdp.mapper.VoucherOrderMapper;
import com.hmdp.service.IVoucherOrderService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class VoucherOrderStreamTest {
    private final VoucherOrderServiceImpl service = spy(new VoucherOrderServiceImpl());
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    private final StreamOperations<String, Object, Object> orderStream = mock(StreamOperations.class);
    private final VoucherOrderMapper mapper = mock(VoucherOrderMapper.class);
    private final VoucherOrder order = new VoucherOrder().setId(9007199254740993L).setUserId(2L).setVoucherId(3L);

    @BeforeEach
    void setup() {
        ReflectionTestUtils.setField(service, "baseMapper", mapper);
        ReflectionTestUtils.setField(service, "stringRedisTemplate", redis);
        when(redis.opsForStream()).thenReturn(orderStream);
    }

    private MapRecord<String, Object, Object> orderMessage() {
        Map<Object, Object> fields = new HashMap<>();
        fields.put("orderId", order.getId().toString());
        fields.put("userId", "2");
        fields.put("voucherId", "3");
        return StreamRecords.newRecord().in("stream.orders").ofMap(fields).withId(RecordId.of("123-0"));
    }

    @SuppressWarnings("unchecked")
    private IVoucherOrderService setupTransactionProxy() {
        ObjectProvider<IVoucherOrderService> provider = mock(ObjectProvider.class);
        IVoucherOrderService transactionProxy = mock(IVoucherOrderService.class);
        ReflectionTestUtils.setField(service, "orderServiceProvider", provider);
        when(provider.getObject()).thenReturn(transactionProxy);
        org.redisson.api.RedissonClient redisson = mock(org.redisson.api.RedissonClient.class);
        org.redisson.api.RLock userOrderLock = mock(org.redisson.api.RLock.class);
        ReflectionTestUtils.setField(service, "redissonClient", redisson);
        when(redisson.getLock("lock:order:2")).thenReturn(userOrderLock);
        when(userOrderLock.tryLock()).thenReturn(true);
        return transactionProxy;
    }

    @Test
    void acknowledgesStreamIdOnlyAfterTransactionReturns() {
        IVoucherOrderService transactionProxy = setupTransactionProxy();
        when(orderStream.acknowledge("stream.orders", "g1", RecordId.of("123-0"))).thenReturn(1L);

        ReflectionTestUtils.invokeMethod(service, "processOrderMessage", orderMessage());

        org.mockito.InOrder sequence = inOrder(transactionProxy, orderStream);
        sequence.verify(transactionProxy).createVoucherOrder(order);
        sequence.verify(orderStream).acknowledge("stream.orders", "g1", RecordId.of("123-0"));
    }

    @Test
    void doesNotAcknowledgeDatabaseFailure() {
        IVoucherOrderService transactionProxy = setupTransactionProxy();
        doThrow(new IllegalStateException("模拟事务失败"))
                .when(transactionProxy).createVoucherOrder(order);

        assertThrows(IllegalStateException.class,
                () -> ReflectionTestUtils.invokeMethod(service, "processOrderMessage", orderMessage()));
        verifyNoInteractions(orderStream);
    }

    @Test
    void propagatesAckFailureForPendingRecovery() {
        setupTransactionProxy();
        when(orderStream.acknowledge("stream.orders", "g1", RecordId.of("123-0")))
                .thenThrow(new IllegalStateException("模拟 ACK 连接失败"));

        assertThrows(IllegalStateException.class,
                () -> ReflectionTestUtils.invokeMethod(service, "processOrderMessage", orderMessage()));
    }

    @Test
    void alreadyPersistedOrderDoesNotDeductStockAgain() {
        when(mapper.selectById(order.getId())).thenReturn(order);

        service.createVoucherOrder(order);

        verify(mapper).selectById(order.getId());
        verifyNoMoreInteractions(mapper);
    }

    @Test
    void sameOrderIdWithDifferentBusinessIdentityIsRejected() {
        VoucherOrder conflictingOrder = new VoucherOrder()
                .setId(order.getId()).setUserId(99L).setVoucherId(order.getVoucherId());
        when(mapper.selectById(order.getId())).thenReturn(conflictingOrder);

        assertThrows(IllegalStateException.class, () -> service.createVoucherOrder(order));
        verifyNoMoreInteractions(orderStream);
    }
}
