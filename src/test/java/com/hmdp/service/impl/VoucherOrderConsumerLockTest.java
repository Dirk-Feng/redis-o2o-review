package com.hmdp.service.impl;

import com.hmdp.entity.VoucherOrder;
import com.hmdp.service.IVoucherOrderService;
import org.junit.jupiter.api.Test;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.SimpleTransactionStatus;
import com.hmdp.mapper.VoucherOrderMapper;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class VoucherOrderConsumerLockTest {
    private final VoucherOrderServiceImpl service = new VoucherOrderServiceImpl();
    private final RedissonClient redisson = mock(RedissonClient.class);
    private final RLock lock = mock(RLock.class);
    private final IVoucherOrderService proxy = mock(IVoucherOrderService.class);
    @SuppressWarnings("unchecked")
    private final ObjectProvider<IVoucherOrderService> provider = mock(ObjectProvider.class);
    private final VoucherOrder order = new VoucherOrder()
            .setId(1L)
            .setUserId(2L)
            .setVoucherId(3L);

    private void setup() {
        ReflectionTestUtils.setField(service, "redissonClient", redisson);
        ReflectionTestUtils.setField(service, "orderServiceProvider", provider);
        when(provider.getObject()).thenReturn(proxy);
        when(redisson.getLock("lock:order:2")).thenReturn(lock);
    }

    @Test
    void releasesLockAfterPersistence() {
        setup();
        when(lock.tryLock()).thenReturn(true);
        ReflectionTestUtils.invokeMethod(service, "handleVoucherOrder", order);
        org.mockito.InOrder sequence = inOrder(lock, proxy);
        sequence.verify(lock).tryLock();
        sequence.verify(proxy).createVoucherOrder(order);
        sequence.verify(lock).unlock();
    }

    @Test
    void releasesLockWhenPersistenceFails() {
        setup();
        when(lock.tryLock()).thenReturn(true);
        doThrow(new IllegalStateException("failure")).when(proxy).createVoucherOrder(order);
        assertThrows(IllegalStateException.class, () -> ReflectionTestUtils.invokeMethod(service, "handleVoucherOrder", order));
        verify(lock).unlock();
    }

    @Test
    void rejectsConsumptionIfLockUnavailable() {
        setup();
        when(lock.tryLock()).thenReturn(false);
        assertThrows(IllegalStateException.class,
                () -> ReflectionTestUtils.invokeMethod(service, "handleVoucherOrder", order));
        verifyNoInteractions(proxy);
        verify(lock, never()).unlock();
    }

    @Test
    void transactionalProxyRollsBackOnDatabaseFailure() {
        VoucherOrderMapper mapper = mock(VoucherOrderMapper.class);
        ReflectionTestUtils.setField(service, "baseMapper", mapper);
        when(mapper.selectCount(any())).thenReturn(1);
        PlatformTransactionManager manager = mock(PlatformTransactionManager.class);
        SimpleTransactionStatus status = new SimpleTransactionStatus();
        when(manager.getTransaction(any())).thenReturn(status);
        ProxyFactory factory = new ProxyFactory(service);
        factory.setInterfaces(IVoucherOrderService.class);
        factory.addAdvice(new TransactionInterceptor(manager, new AnnotationTransactionAttributeSource()));
        IVoucherOrderService transactionalProxy = (IVoucherOrderService) factory.getProxy();

        assertThrows(IllegalStateException.class, () -> transactionalProxy.createVoucherOrder(order));
        verify(manager).rollback(status);
        verify(manager, never()).commit(any());
    }
}
