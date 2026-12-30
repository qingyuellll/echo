package com.echo.unit.service.core.order;

import com.baomidou.mybatisplus.extension.conditions.update.UpdateChainWrapper;
import com.echo.constants.AppMessages;
import com.echo.dto.Result;
import com.echo.dto.UserDTO;
import com.echo.entity.PreOrder;
import com.echo.entity.Seat;
import com.echo.entity.SeckillTicket;
import com.echo.entity.Show;
import com.echo.entity.Ticket;
import com.echo.entity.TicketOrder;
import com.echo.entity.UserInfo;
import com.echo.event.OrderStatusChangeEvent;
import com.echo.service.IOperationLogService;
import com.echo.service.IPreOrderService;
import com.echo.service.ISeatService;
import com.echo.service.ISeckillTicketService;
import com.echo.service.IShowService;
import com.echo.service.ITicketService;
import com.echo.service.IUserInfoService;
import com.echo.service.IUserService;
import com.echo.service.impl.TicketOrderServiceImpl;
import com.echo.service.strategy.SeatStrategy;
import com.echo.service.strategy.SeatStrategyFactory;
import com.echo.statemachine.OrderStateMachine;
import com.echo.utils.RedisWorker;
import com.echo.utils.TokenBucketLimiter;
import com.echo.utils.UserHolder;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@Slf4j
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class UnifiedPaymentFlowTest {

    @Mock
    private ITicketService ticketService;

    @Mock
    private IPreOrderService preOrderService;

    @Mock
    private ISeatService seatService;

    @Mock
    private RedisWorker redisWorker;

    @Mock
    private StringRedisTemplate stringRedisTemplate;

    @Mock
    private ValueOperations<String, String> valueOperations;

    @Mock
    private SetOperations<String, String> setOperations;

    @Mock
    private SeatStrategyFactory seatStrategyFactory;

    @Mock
    private SeatStrategy seatStrategy;

    @Mock
    private ISeckillTicketService seckillTicketService;

    @Mock
    private IShowService showService;

    @Mock
    private IUserInfoService userInfoService;

    @Mock
    private IUserService userService;

    @Mock
    private IOperationLogService operationLogService;

    @Mock
    private RocketMQTemplate rocketMQTemplate;

    @Mock
    private ApplicationEventPublisher applicationEventPublisher;

    @Mock
    private OrderStateMachine orderStateMachine;

    @Mock
    private TokenBucketLimiter seckillLocalLimiter;

    @Mock
    private com.github.benmanes.caffeine.cache.Cache<Long, SeckillTicket> seckillTicketLocalCache;

    @Mock
    private com.github.benmanes.caffeine.cache.Cache<Long, UserInfo> userCreditLocalCache;

    @Mock
    private com.github.benmanes.caffeine.cache.Cache<Long, Ticket> ticketLocalCache;

    @Mock
    private com.github.benmanes.caffeine.cache.Cache<String, Show> entryShowLocalCache;

    @Spy
    @InjectMocks
    private TicketOrderServiceImpl ticketOrderService;

    private UpdateChainWrapper<Seat> seatUpdateChain;
    private UpdateChainWrapper<Ticket> ticketUpdateChain;
    private UpdateChainWrapper<UserInfo> userInfoUpdateChain;

    private Ticket createTestTicket(boolean hasSeats) {
        Ticket ticket = new Ticket();
        ticket.setId(2001L);
        ticket.setTitle("测试演出");
        ticket.setShowId(3001L);
        ticket.setHasSeats(hasSeats);
        ticket.setPayValue(10000L); // 100元
        ticket.setActualValue(10000L);
        ticket.setStock(100);
        ticket.setStatus(1);
        ticket.setType(0);
        return ticket;
    }

    private PreOrder createTestPreOrder(String tempId) {
        PreOrder preOrder = new PreOrder();
        preOrder.setTempId(tempId);
        preOrder.setUserId(1001L);
        preOrder.setTicketId(2001L);
        preOrder.setShowId(3001L);
        preOrder.setQuantity(1);
        preOrder.setPayValue(10000L);
        preOrder.setActualValue(10000L);
        preOrder.setStatus(0);
        preOrder.setCreateTime(LocalDateTime.now());
        preOrder.setExpireTime(LocalDateTime.now().plusMinutes(30));
        return preOrder;
    }

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        UserHolder.saveUser(newUser(1001L));

        seatUpdateChain = mock(UpdateChainWrapper.class, org.mockito.Answers.RETURNS_SELF);
        ticketUpdateChain = mock(UpdateChainWrapper.class, org.mockito.Answers.RETURNS_SELF);
        userInfoUpdateChain = mock(UpdateChainWrapper.class, org.mockito.Answers.RETURNS_SELF);

        when(seatService.update()).thenReturn(seatUpdateChain);
        when(seatUpdateChain.update()).thenReturn(true);
        when(ticketService.update()).thenReturn(ticketUpdateChain);
        when(ticketUpdateChain.update()).thenReturn(true);
        when(userInfoService.update()).thenReturn(userInfoUpdateChain);
        when(userInfoUpdateChain.update()).thenReturn(true);

        when(seatStrategyFactory.getStrategy(anyBoolean())).thenReturn(seatStrategy);
        when(seatStrategy.validateSeats(anyLong(), anyList(), anyInt()))
                .thenReturn(SeatStrategy.SeatValidationResult.ok());
        when(seatStrategy.buildSubOrdersOnPayment(any(PreOrder.class), any(Ticket.class), anyInt(), anyLong()))
                .thenReturn(List.of(createMockSubOrder(8001L), createMockSubOrder(8002L)));

        when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        when(stringRedisTemplate.opsForSet()).thenReturn(setOperations);
        when(setOperations.isMember(anyString(), anyString())).thenReturn(false);
        when(valueOperations.get(anyString())).thenReturn("100");

        when(userInfoService.getById(anyLong())).thenReturn(createUserInfo(10000));
        when(orderStateMachine.transition(anyString(), anyInt(), anyInt(), any()))
                .thenReturn(OrderStateMachine.StateTransitionResult.success(
                        OrderStatusChangeEvent.builder().eventId("EVT_TEST").build()));

        when(seckillLocalLimiter.tryAcquire()).thenReturn(true);
        when(seckillTicketLocalCache.get(anyLong(), any())).thenAnswer(invocation ->
                applyMapper(invocation.getArgument(0), invocation.getArgument(1)));
        when(ticketLocalCache.get(anyLong(), any())).thenAnswer(invocation ->
                applyMapper(invocation.getArgument(0), invocation.getArgument(1)));
        when(seckillTicketService.getById(anyLong())).thenReturn(createSeckillTicket());

        doReturn(true).when(ticketOrderService).saveBatch(anyList());
        when(preOrderService.remove(any(com.baomidou.mybatisplus.core.conditions.query.QueryWrapper.class)))
                .thenReturn(true);
    }

    @AfterEach
    void tearDown() {
        UserHolder.removeUser();
    }

    @SuppressWarnings("unchecked")
    private <K, V> V applyMapper(K key, Object mapper) {
        return ((Function<K, V>) mapper).apply(key);
    }

    private UserDTO newUser(Long id) {
        UserDTO user = new UserDTO();
        user.setId(id);
        return user;
    }

    private UserInfo createUserInfo(int credits) {
        UserInfo userInfo = new UserInfo();
        userInfo.setUserId(1001L);
        userInfo.setCredits(credits);
        userInfo.setCreditScore(100);
        return userInfo;
    }

    private SeckillTicket createSeckillTicket() {
        SeckillTicket seckillTicket = new SeckillTicket();
        seckillTicket.setTicketId(2001L);
        seckillTicket.setBeginTime(LocalDateTime.now().minusMinutes(1));
        seckillTicket.setEndTime(LocalDateTime.now().plusHours(1));
        return seckillTicket;
    }

    @Test
    @DisplayName("1. createSeatOrder - 选座下单应创建预订单")
    @org.junit.jupiter.api.Order(1)
    void createSeatOrder_ShouldCreatePreOrder() {
        log.info("=========================================");
        log.info("[TEST] 测试选座下单创建预订单");

        Long ticketId = 2001L;
        List<Long> seatIds = Arrays.asList(4001L, 4002L, 4003L);
        Integer count = 3;

        Ticket ticket = createTestTicket(true);
        when(ticketService.getById(ticketId)).thenReturn(ticket);
        when(ticketService.isTicketActiveForPurchase(ticketId)).thenReturn(true);
        when(preOrderService.save(any(PreOrder.class))).thenReturn(true);

        Result<?> result = ticketOrderService.createSeatOrder(ticketId, seatIds, count);

        assertTrue(result.getSuccess(), "选座下单应该成功");
        assertNotNull(result.getData(), "返回数据不能为空");

        Map<String, Object> data = (Map<String, Object>) result.getData();
        assertNotNull(data.get("tempId"), "必须返回预订单ID");
        assertEquals(0, data.get("status"), "状态必须是0（待支付）");
        assertEquals(count, data.get("quantity"), "数量必须匹配");

        log.info("[PASS] 选座下单成功创建预订单 - tempId:{}", data.get("tempId"));
        verify(preOrderService, times(1)).save(any(PreOrder.class));
        verify(seatUpdateChain, times(3)).update();
    }

    @Test
    @DisplayName("2. seckillTicket - 秒杀下单应支持seatIds参数")
    @org.junit.jupiter.api.Order(2)
    void seckillTicket_WithSeatIds_ShouldSupportSeatSelection() {
        log.info("[TEST] 测试秒杀下单（带座位选择）");

        Long ticketId = 2001L;
        List<Long> seatIds = Arrays.asList(5001L);

        Ticket ticket = createTestTicket(true);
        when(ticketService.getById(ticketId)).thenReturn(ticket);
        when(stringRedisTemplate.hasKey(anyString())).thenReturn(true);

        Result<?> result = ticketOrderService.seckillTicket(ticketId, seatIds);

        assertNotNull(result, "秒杀请求必须返回明确结果");
        if (result.getSuccess()) {
            Map<String, Object> data = (Map<String, Object>) result.getData();
            assertNotNull(data.get("status"), "秒杀成功应返回排队状态");
            log.info("[PASS] 秒杀下单（带座位）进入排队 - status:{}", data.get("status"));
        } else {
            assertFalse(result.getMsg().isEmpty(), "失败时必须给出原因");
            log.info("[INFO] 秒杀请求被拒绝：{}", result.getMsg());
        }

        verify(preOrderService, atMost(1)).save(any(PreOrder.class));
    }

    @Test
    @DisplayName("2.1 seckillTicket - 秒杀票每人限购1张，多个座位请求在入口被拒绝")
    @org.junit.jupiter.api.Order(2)
    void seckillTicket_MultipleSeats_ShouldBeRejected() {
        Ticket ticket = createTestTicket(true);
        when(ticketService.getById(2001L)).thenReturn(ticket);
        when(stringRedisTemplate.hasKey(anyString())).thenReturn(true);

        Result<?> result = ticketOrderService.seckillTicket(2001L, Arrays.asList(5001L, 5002L));

        assertFalse(result.getSuccess());
        assertEquals(AppMessages.ORDER_SECKILL_LIMIT_1, result.getMsg());
        verify(rocketMQTemplate, never()).asyncSend(anyString(), any(org.springframework.messaging.Message.class), any());
    }

    @Test
    @DisplayName("3. createTicketOrder - 普通下单应创建预订单")
    @org.junit.jupiter.api.Order(3)
    void createTicketOrder_ShouldCreatePreOrder() {
        log.info("[TEST] 测试普通票下单创建预订单");

        Long ticketId = 2001L;
        Integer quantity = 2;

        Ticket ticket = createTestTicket(false);
        when(ticketService.getById(ticketId)).thenReturn(ticket);
        when(ticketService.isTicketActiveForPurchase(ticketId)).thenReturn(true);
        when(preOrderService.save(any(PreOrder.class))).thenReturn(true);

        Result<?> result = ticketOrderService.createTicketOrder(ticketId, quantity);

        assertTrue(result.getSuccess(), "普通下单应该成功");
        assertNotNull(result.getData(), "返回数据不能为空");

        Map<String, Object> data = (Map<String, Object>) result.getData();
        assertNotNull(data.get("tempId"), "必须返回预订单ID");
        assertEquals(quantity, data.get("quantity"), "购买数量必须匹配");

        log.info("[PASS] 普通下单成功创建预订单 - tempId:{}", data.get("tempId"));
        verify(preOrderService, times(1)).save(any(PreOrder.class));
    }

    @Test
    @DisplayName("4. payOrder - 支付时应调用策略模式拆单")
    @org.junit.jupiter.api.Order(4)
    void payOrder_ShouldCallStrategyForSplitting() {
        log.info("[TEST] 测试支付时调用策略模式拆单");

        String tempId = "TEMP_PAY_TEST";
        Integer usePoints = 100;

        PreOrder preOrder = createTestPreOrder(tempId);
        preOrder.setQuantity(2);
        when(preOrderService.getById(tempId)).thenReturn(preOrder);

        Ticket ticket = createTestTicket(false);
        when(ticketService.getById(2001L)).thenReturn(ticket);

        Result<?> result = ticketOrderService.payOrder(tempId, usePoints);

        assertTrue(result.getSuccess(), "支付流程应成功");
        verify(seatStrategy, atLeastOnce()).buildSubOrdersOnPayment(
                any(PreOrder.class), any(Ticket.class), anyInt(), anyLong());
        verify(preOrderService).remove(any(com.baomidou.mybatisplus.core.conditions.query.QueryWrapper.class));
        log.info("[PASS] 支付流程完成并清理预订单");
    }

    @Test
    @DisplayName("4b. payOrder - 抢占预订单失败（超时取消/重复支付抢先）应拒绝且不产生任何支付副作用")
    @org.junit.jupiter.api.Order(8)
    @SuppressWarnings("unchecked")
    void payOrder_ClaimFailed_ShouldRejectWithoutSideEffects() {
        String tempId = "TEMP_CLAIM_LOST";
        PreOrder preOrder = createTestPreOrder(tempId);
        when(preOrderService.getById(tempId)).thenReturn(preOrder);
        when(ticketService.getById(2001L)).thenReturn(createTestTicket(false));
        when(preOrderService.remove(any(com.baomidou.mybatisplus.core.conditions.query.QueryWrapper.class)))
                .thenReturn(false);

        Result<?> result = ticketOrderService.payOrder(tempId, 0);

        assertFalse(result.getSuccess(), "抢占失败必须拒绝支付");
        verify(seatStrategyFactory, never()).getStrategy(anyBoolean());
        verify(seatStrategy, never()).buildSubOrdersOnPayment(
                any(PreOrder.class), any(Ticket.class), anyInt(), anyLong());
        verify(ticketOrderService, never()).saveBatch(anyList());
        verify(userInfoService, never()).update();
    }

    @Test
    @DisplayName("5. payOrder - 预订单不存在应失败")
    @org.junit.jupiter.api.Order(5)
    void payOrder_NonExistentPreOrder_ShouldFail() {
        log.info("[TEST] 测试支付不存在的预订单");

        String nonExistentTempId = "TEMP_NOT_EXIST";

        when(preOrderService.getById(nonExistentTempId)).thenReturn(null);

        Result<?> result = ticketOrderService.payOrder(nonExistentTempId, 0);

        assertFalse(result.getSuccess(), "支付不存在的预订单应该失败");

        log.info("[PASS] 正确拒绝支付不存在的预订单");
    }

    @Test
    @DisplayName("6. payOrder - 预订单已取消应失败")
    @org.junit.jupiter.api.Order(6)
    void payOrder_CancelledPreOrder_ShouldFail() {
        log.info("[TEST] 测试支付已取消的预订单");

        String cancelledTempId = "TEMP_CANCELLED";

        PreOrder cancelledPreOrder = createTestPreOrder(cancelledTempId);
        cancelledPreOrder.setStatus(4); // 已取消

        when(preOrderService.getById(cancelledTempId)).thenReturn(cancelledPreOrder);

        Result<?> result = ticketOrderService.payOrder(cancelledTempId, 0);

        assertFalse(result.getSuccess(), "支付已取消的预订单应该失败");

        log.info("[PASS] 正确拒绝支付已取消的预订单");
    }

    @Test
    @DisplayName("7. 统一流程验证 - 下单→支付→清理预订单")
    @org.junit.jupiter.api.Order(7)
    void fullFlow_CreateOrderAndPay_ShouldCleanUpPreOrder() {
        log.info("=========================================");
        log.info("[TEST] 验证完整流程：下单→支付→自动清理预订单");

        String tempId = "TEMP_FULL_FLOW";

        PreOrder preOrder = createTestPreOrder(tempId);
        when(preOrderService.getById(tempId)).thenReturn(preOrder);

        Ticket ticket = createTestTicket(false);
        when(ticketService.getById(2001L)).thenReturn(ticket);

        TicketOrder subOrder = createMockSubOrder(9001L);
        when(seatStrategy.buildSubOrdersOnPayment(
                any(PreOrder.class), any(Ticket.class), anyInt(), anyLong()
        )).thenReturn(List.of(subOrder));

        Result<?> payResult = ticketOrderService.payOrder(tempId, 50);

        assertTrue(payResult.getSuccess(), "完整流程支付应成功");
        verify(preOrderService).remove(any(com.baomidou.mybatisplus.core.conditions.query.QueryWrapper.class));
        verify(userInfoUpdateChain).update();
        log.info("[PASS] 完整流程执行成功，预订单已清理");
    }

    private TicketOrder createMockSubOrder(Long orderId) {
        TicketOrder order = new TicketOrder();
        order.setId(orderId);
        order.setUserId(1001L);
        order.setTicketId(2001L);
        order.setShowId(3001L);
        order.setStatus(2);
        order.setQuantity(1);
        order.setSubOrderIndex("1/1");
        order.setVerificationCode("ABCD1234");
        order.setPayType(1);
        order.setPayTime(LocalDateTime.now());
        order.setCreateTime(LocalDateTime.now());
        order.setPayValue(10000L);
        return order;
    }
}
