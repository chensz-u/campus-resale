package com.campusresale.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.campusresale.conversation.AcceptedBargainQuote;
import com.campusresale.conversation.ConversationService;
import com.campusresale.files.FileRepository;
import com.campusresale.files.FileService;
import com.campusresale.goods.ConditionLevel;
import com.campusresale.goods.GoodsAuditStatus;
import com.campusresale.goods.GoodsRecord;
import com.campusresale.goods.GoodsRepository;
import com.campusresale.goods.GoodsStatus;
import com.campusresale.governance.N3GovernanceRepository;
import com.campusresale.notification.NotificationService;
import com.campusresale.order.OrderRequests.CreateOrderRequest;
import com.campusresale.order.OrderRequests.ReviewRequest;
import com.campusresale.platform.api.ApiException;
import com.campusresale.platform.audit.AuditLogRepository;
import com.campusresale.platform.security.CurrentPrincipal;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

class OrderServiceTest {

    private final OrderRepository orderRepository = org.mockito.Mockito.mock(OrderRepository.class);
    private final GoodsRepository goodsRepository = org.mockito.Mockito.mock(GoodsRepository.class);
    private final ConversationService conversationService = org.mockito.Mockito.mock(ConversationService.class);
    private final NotificationService notificationService = org.mockito.Mockito.mock(NotificationService.class);
    private final PaymentProvider paymentProvider = org.mockito.Mockito.mock(PaymentProvider.class);
    private final FileService fileService = org.mockito.Mockito.mock(FileService.class);
    private final FileRepository fileRepository = org.mockito.Mockito.mock(FileRepository.class);
    private final AuditLogRepository auditLogRepository = org.mockito.Mockito.mock(AuditLogRepository.class);
    private final N3GovernanceRepository governanceRepository = org.mockito.Mockito.mock(N3GovernanceRepository.class);
    private final OrderService service = new OrderService(
            orderRepository,
            goodsRepository,
            conversationService,
            notificationService,
            paymentProvider,
            fileService,
            fileRepository,
            auditLogRepository,
            governanceRepository
    );

    @Test
    void createOrderReservesGoodsAndNotifiesSeller() {
        GoodsRecord goods = goods(GoodsStatus.ON_SALE, GoodsAuditStatus.APPROVED);
        when(goodsRepository.findByIdForUpdate(100L)).thenReturn(Optional.of(goods));
        when(goodsRepository.currentOccupiedOrderId(100L)).thenReturn(null);
        when(orderRepository.createOrder(any())).thenReturn(500L);
        when(goodsRepository.reserveForOrder(100L, 500L)).thenReturn(1);
        when(orderRepository.findOrderById(500L)).thenReturn(Optional.of(order(TradeOrderStatus.PENDING_SELLER_CONFIRM)));

        OrderResponse response = service.create(
                new CreateOrderRequest(100L, null, null, null, null, "今晚可面交"),
                principal(2L)
        );

        assertThat(response.status()).isEqualTo("PENDING_SELLER_CONFIRM");
        verify(goodsRepository).reserveForOrder(100L, 500L);
        verify(orderRepository).insertStateRecord(500L, null, TradeOrderStatus.PENDING_SELLER_CONFIRM, "ORDER_CREATED", 2L, null, null);
        verify(notificationService).notifyOrderCreated(1L, 500L, "九成新显示器");
    }

    @Test
    void createOrderUsesAcceptedBargainAmountFromConversation() {
        GoodsRecord goods = goods(GoodsStatus.ON_SALE, GoodsAuditStatus.APPROVED);
        when(goodsRepository.findByIdForUpdate(100L)).thenReturn(Optional.of(goods));
        when(goodsRepository.currentOccupiedOrderId(100L)).thenReturn(null);
        when(conversationService.validateAcceptedBargainForOrder(100L, 2L, 88L))
                .thenReturn(new AcceptedBargainQuote(20L, 88L, new BigDecimal("360.00")));
        when(orderRepository.createOrder(any())).thenReturn(500L);
        when(goodsRepository.reserveForOrder(100L, 500L)).thenReturn(1);
        when(orderRepository.findOrderById(500L)).thenReturn(Optional.of(order(TradeOrderStatus.PENDING_SELLER_CONFIRM)));

        service.create(new CreateOrderRequest(100L, 88L, null, null, null, null), principal(2L));

        verify(orderRepository).createOrder(org.mockito.ArgumentMatchers.argThat(data ->
                data.conversationId().equals(20L)
                        && data.acceptedBargainCardId().equals(88L)
                        && data.frozenAmount().compareTo(new BigDecimal("360.00")) == 0
        ));
    }

    @Test
    void simulatePaymentEscrowsPaymentAndMovesOrderForward() {
        TradeOrderRecord order = order(TradeOrderStatus.PENDING_PAYMENT, Instant.now());
        PaymentOrderRecord pendingPayment = payment(PaymentOrderStatus.PENDING);
        PaymentOrderRecord escrowedPayment = payment(PaymentOrderStatus.ESCROWED);
        when(orderRepository.findOrderByIdForUpdate(500L)).thenReturn(Optional.of(order));
        when(goodsRepository.currentOccupiedOrderId(100L)).thenReturn(500L);
        when(orderRepository.findLatestPaymentByOrderForUpdate(500L)).thenReturn(Optional.of(pendingPayment));
        PaymentProviderCallback callback = new PaymentProviderCallback(
                "SIMULATED",
                "SIM-CB-PAY-1",
                "SIM-TXN-PAY-1",
                900L,
                new BigDecimal("399.00"),
                "SUCCEEDED",
                Instant.parse("2026-06-01T01:00:00Z"),
                "{\"source\":\"test\"}"
        );
        when(paymentProvider.simulateSuccessfulPayment(pendingPayment)).thenReturn(callback);
        when(orderRepository.markPaymentEscrowed(eq(900L), any())).thenReturn(1);
        when(orderRepository.insertPaymentTransaction(callback)).thenReturn(1);
        when(orderRepository.insertPaymentCallbackIfAbsent(eq(900L), eq("SIMULATED"), eq("SIM-CB-PAY-1"), any(), eq("SUCCEEDED"), any()))
                .thenReturn(1);
        when(orderRepository.updateOrderStatus(eq(500L), eq(TradeOrderStatus.PENDING_PAYMENT), eq(TradeOrderStatus.PAID_PENDING_MEETUP), any(), eq(false)))
                .thenReturn(1);
        when(orderRepository.findPaymentByIdForUpdate(900L)).thenReturn(Optional.of(escrowedPayment));

        PaymentResponse response = service.simulatePayment(500L, principal(2L));

        assertThat(response.status()).isEqualTo("ESCROWED");
        verify(orderRepository).markPaymentEscrowed(eq(900L), any());
        verify(orderRepository).insertPaymentTransaction(callback);
        verify(notificationService).notifyPaymentSucceeded(2L, 1L, 500L);
    }

    @Test
    void confirmCompletionCreatesSettlementAndMarksGoodsSold() {
        TradeOrderRecord order = order(TradeOrderStatus.PAID_PENDING_MEETUP);
        CompletionRequestRecord request = completionRequest(CompletionRequestStatus.PENDING);
        when(orderRepository.findCompletionRequestForUpdate(700L)).thenReturn(Optional.of(request));
        when(orderRepository.findOrderByIdForUpdate(500L)).thenReturn(Optional.of(order));
        when(orderRepository.updateOrderStatus(eq(500L), eq(TradeOrderStatus.PAID_PENDING_MEETUP), eq(TradeOrderStatus.COMPLETED_PENDING_SETTLEMENT), any(), eq(false)))
                .thenReturn(1);
        when(goodsRepository.markSoldFromOrder(100L, 500L)).thenReturn(1);
        when(orderRepository.findEscrowedPaymentByOrder(500L)).thenReturn(Optional.of(payment(PaymentOrderStatus.ESCROWED)));
        when(orderRepository.createSettlement(any(), eq(500L), eq(900L), eq(new BigDecimal("399.00")), any(), any()))
                .thenReturn(300L);
        when(orderRepository.findOrderById(500L)).thenReturn(Optional.of(order(TradeOrderStatus.COMPLETED_PENDING_SETTLEMENT)));

        OrderResponse response = service.confirmCompletion(500L, 700L, principal(2L));

        assertThat(response.status()).isEqualTo("COMPLETED_PENDING_SETTLEMENT");
        verify(orderRepository).markCompletionRequestConfirmed(eq(700L), any());
        verify(goodsRepository).markSoldFromOrder(100L, 500L);
        verify(notificationService).notifyOrderCompleted(2L, 1L, 500L);
    }

    @Test
    void cancelExpiredPendingPaymentsClosesOrderAndReleasesGoods() {
        when(orderRepository.listExpiredPendingPaymentOrderIds(any(), eq(20))).thenReturn(List.of(500L));
        when(orderRepository.findOrderByIdForUpdate(500L)).thenReturn(Optional.of(order(TradeOrderStatus.PENDING_PAYMENT)));
        when(orderRepository.updateOrderStatus(eq(500L), eq(TradeOrderStatus.PENDING_PAYMENT), eq(TradeOrderStatus.CANCELLED), any(), eq(true)))
                .thenReturn(1);
        when(goodsRepository.releaseReservation(100L, 500L)).thenReturn(1);

        int cancelled = service.cancelExpiredPendingPayments();

        assertThat(cancelled).isEqualTo(1);
        verify(orderRepository).insertStateRecord(
                500L,
                TradeOrderStatus.PENDING_PAYMENT,
                TradeOrderStatus.CANCELLED,
                "PAYMENT_TIMEOUT_CANCELLED",
                null,
                null,
                "待付款超过 15 分钟自动取消"
        );
        verify(goodsRepository).releaseReservation(100L, 500L);
        verify(orderRepository).closeActivePaymentsByOrder(eq(500L), any());
    }

    @Test
    void automaticSettlementAdvancesDueSettlementAsSystemOperation() {
        TradeOrderRecord order = order(TradeOrderStatus.COMPLETED_PENDING_SETTLEMENT);
        SettlementRecord pendingSettlement = settlement(SettlementStatus.PENDING);
        SettlementRecord settledSettlement = settlement(SettlementStatus.SETTLED);
        when(orderRepository.listDueSettlementIds(any(), eq(20))).thenReturn(List.of(300L));
        when(orderRepository.findSettlementByIdForUpdate(300L))
                .thenReturn(Optional.of(pendingSettlement), Optional.of(settledSettlement), Optional.of(settledSettlement));
        when(orderRepository.findOrderByIdForUpdate(500L)).thenReturn(Optional.of(order));
        when(orderRepository.nextSettlementAttemptNo(300L)).thenReturn(1);
        when(orderRepository.updateOrderStatus(eq(500L), eq(TradeOrderStatus.COMPLETED_PENDING_SETTLEMENT), eq(TradeOrderStatus.COMPLETED), any(), eq(false)))
                .thenReturn(1);

        List<SettlementResponse> responses = service.advanceDueSettlementsAutomatically();

        assertThat(responses).hasSize(1);
        assertThat(responses.get(0).status()).isEqualTo("SETTLED");
        verify(orderRepository).createSucceededSettlementAttempt(eq(300L), eq(1), eq(new BigDecimal("399.00")), isNull(), any());
        verify(auditLogRepository).recordOperation(
                isNull(),
                eq("SETTLEMENT_AUTO_ADVANCE"),
                eq("SETTLEMENT"),
                eq(300L),
                eq(pendingSettlement),
                eq(settledSettlement),
                isNull(),
                isNull(),
                isNull(),
                isNull(),
                eq("SUCCESS"),
                eq("SYSTEM")
        );
    }

    @Test
    void createReviewRequiresCompletedOrderAndSingleReviewPerParticipant() {
        when(orderRepository.findOrderByIdForUpdate(500L)).thenReturn(Optional.of(order(TradeOrderStatus.COMPLETED_PENDING_SETTLEMENT)));
        when(orderRepository.reviewExists(500L, 2L)).thenReturn(false);
        when(orderRepository.createReview(eq(500L), eq(2L), eq(1L), eq(5), eq("交易顺利"), any()))
                .thenReturn(800L);
        when(orderRepository.orderHasBothReviews(500L)).thenReturn(false);
        when(orderRepository.findReviewById(800L)).thenReturn(Optional.of(review()));

        ReviewResponse response = service.createReview(500L, new ReviewRequest(5, "交易顺利"), principal(2L));

        assertThat(response.reviewedUserId()).isEqualTo(1L);
        assertThat(response.rating()).isEqualTo(5);
        verify(governanceRepository).insertCreditRecord(1L, "REVIEW", 800L, "收到 4 星及以上交易好评", 3, "收到好评", null);
        verify(conversationService).notifyReviewSubmitted(20L, 2L, 1L, 500L);
    }

    @Test
    void secondReviewMakesBothReviewsVisible() {
        when(orderRepository.findOrderByIdForUpdate(500L)).thenReturn(Optional.of(order(TradeOrderStatus.COMPLETED)));
        when(orderRepository.reviewExists(500L, 1L)).thenReturn(false);
        when(orderRepository.createReview(eq(500L), eq(1L), eq(2L), eq(2), eq("迟到较久"), any()))
                .thenReturn(801L);
        when(orderRepository.orderHasBothReviews(500L)).thenReturn(true);
        when(orderRepository.findReviewById(801L)).thenReturn(Optional.of(new ReviewRecord(
                801L,
                500L,
                1L,
                2L,
                2,
                "迟到较久",
                ReviewStatus.VISIBLE,
                Instant.parse("2026-06-01T02:00:00Z"),
                Instant.parse("2026-06-04T02:00:00Z"),
                Instant.parse("2026-06-01T02:00:00Z")
        )));

        ReviewResponse response = service.createReview(500L, new ReviewRequest(2, "迟到较久"), principal(1L));

        assertThat(response.reviewedUserId()).isEqualTo(2L);
        verify(orderRepository).markOrderReviewsVisible(eq(500L), any());
        verify(governanceRepository).insertCreditRecord(2L, "REVIEW", 801L, "收到 2 星及以下交易评价", -3, "收到低分评价", null);
    }

    @Test
    void detailHidesOrderFromNonParticipant() {
        when(orderRepository.findOrderById(500L)).thenReturn(Optional.of(order(TradeOrderStatus.PENDING_PAYMENT)));

        assertThatThrownBy(() -> service.detail(500L, principal(99L)))
                .isInstanceOfSatisfying(ApiException.class,
                        exception -> assertThat(exception.code()).isEqualTo("NOT_FOUND"));
    }

    private GoodsRecord goods(GoodsStatus status, GoodsAuditStatus auditStatus) {
        return new GoodsRecord(
                100L,
                1L,
                "卖家",
                1L,
                "DIGITAL",
                "数码电子",
                "九成新显示器",
                "自用显示器，配件齐全。",
                ConditionLevel.LIKE_NEW,
                new BigDecimal("399.00"),
                1L,
                "图书馆门口",
                "工作日晚上",
                status,
                auditStatus,
                10L,
                "成色较新，适合优先比较",
                Instant.parse("2026-06-01T00:00:00Z"),
                Instant.parse("2026-06-01T00:00:00Z"),
                Instant.parse("2026-06-01T00:00:00Z")
        );
    }

    private TradeOrderRecord order(TradeOrderStatus status) {
        return order(status, Instant.parse("2026-06-01T00:00:00Z"));
    }

    private TradeOrderRecord order(TradeOrderStatus status, Instant updatedAt) {
        return new TradeOrderRecord(
                500L,
                "ORD-1",
                100L,
                "九成新显示器",
                10L,
                20L,
                null,
                2L,
                "买家",
                1L,
                "卖家",
                new BigDecimal("399.00"),
                status,
                1L,
                "图书馆",
                "门口",
                null,
                "今晚可面交",
                Instant.parse("2026-06-01T00:00:00Z"),
                updatedAt,
                null
        );
    }

    private PaymentOrderRecord payment(PaymentOrderStatus status) {
        return new PaymentOrderRecord(
                900L,
                "PAY-1",
                500L,
                new BigDecimal("399.00"),
                status,
                "SIMULATED",
                Instant.parse("2026-06-01T00:00:00Z"),
                status == PaymentOrderStatus.ESCROWED ? Instant.parse("2026-06-01T01:00:00Z") : null,
                null
        );
    }

    private CompletionRequestRecord completionRequest(CompletionRequestStatus status) {
        return new CompletionRequestRecord(
                700L,
                500L,
                1L,
                2L,
                status,
                Instant.now().minusSeconds(60),
                Instant.now().plusSeconds(60),
                null,
                Instant.now().minusSeconds(60),
                Instant.now().minusSeconds(60)
        );
    }

    private SettlementRecord settlement(SettlementStatus status) {
        return new SettlementRecord(
                300L,
                500L,
                900L,
                "SET-1",
                new BigDecimal("399.00"),
                status,
                Instant.parse("2026-06-01T02:00:00Z"),
                Instant.parse("2026-06-08T02:00:00Z"),
                status == SettlementStatus.SETTLED ? Instant.parse("2026-06-08T02:00:00Z") : null,
                null,
                Instant.parse("2026-06-01T02:00:00Z"),
                Instant.parse("2026-06-08T02:00:00Z")
        );
    }

    private ReviewRecord review() {
        return new ReviewRecord(
                800L,
                500L,
                2L,
                1L,
                5,
                "交易顺利",
                ReviewStatus.VISIBLE,
                Instant.parse("2026-06-01T02:00:00Z"),
                Instant.parse("2026-06-04T02:00:00Z"),
                Instant.parse("2026-06-01T02:00:00Z")
        );
    }

    private CurrentPrincipal principal(long id) {
        return new CurrentPrincipal(
                id,
                "user" + id,
                "User " + id,
                "ACTIVE",
                Set.of("REGISTERED_USER", "VERIFIED_STUDENT"),
                100L,
                Instant.now().plusSeconds(60),
                Instant.now().plusSeconds(120)
        );
    }
}
