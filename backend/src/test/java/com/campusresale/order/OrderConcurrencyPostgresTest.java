// 在独立 PostgreSQL schema 中验证真实的订单事务、行锁、约束、流水和通知。
package com.campusresale.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.campusresale.conversation.ConversationService;
import com.campusresale.files.FileRepository;
import com.campusresale.files.FileService;
import com.campusresale.goods.GoodsRepository;
import com.campusresale.governance.N3GovernanceRepository;
import com.campusresale.notification.NotificationRepository;
import com.campusresale.notification.NotificationService;
import com.campusresale.order.OrderRequests.CreateOrderRequest;
import com.campusresale.platform.api.ApiException;
import com.campusresale.platform.audit.AuditLogRepository;
import com.campusresale.platform.security.CurrentPrincipal;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.jdbc.JdbcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@EnabledIfEnvironmentVariable(named = "CAMPUS_TEST_DB_URL", matches = "jdbc:postgresql:.+")
@JdbcTest(properties = {
        "spring.datasource.url=${CAMPUS_TEST_DB_URL}",
        "spring.datasource.username=${CAMPUS_TEST_DB_USER}",
        "spring.datasource.password=${CAMPUS_TEST_DB_PASSWORD:}"
})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({OrderService.class, OrderRepository.class, GoodsRepository.class, NotificationService.class,
        NotificationRepository.class, AuditLogRepository.class, JacksonAutoConfiguration.class, SimulatedPaymentProvider.class})
@MockBean({ConversationService.class, FileService.class, FileRepository.class, N3GovernanceRepository.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class OrderConcurrencyPostgresTest {

    private static final String SCHEMA = "trade_" + UUID.randomUUID().toString().replace("-", "");
    private static final int BUYERS = 32;

    @Autowired JdbcTemplate db;
    @Autowired OrderService orders;
    @Autowired OrderRepository repository;
    @Autowired PaymentProvider provider;
    @Autowired TransactionTemplate transactions;
    private CurrentPrincipal seller;
    private List<CurrentPrincipal> buyers;

    @DynamicPropertySource
    static void isolateSchema(DynamicPropertyRegistry properties) {
        properties.add("spring.flyway.default-schema", () -> SCHEMA);
        properties.add("spring.datasource.hikari.connection-init-sql", () -> "SET search_path TO " + SCHEMA + ",public");
    }

    @BeforeAll
    void prepareParticipants() {
        assertThat(db.queryForObject("SELECT current_schema()", String.class)).isEqualTo(SCHEMA);
        seller = participant(db.queryForObject("SELECT id FROM users WHERE username = 'seller_demo'", Long.class));
        buyers = db.queryForList("""
                INSERT INTO users (username, nickname, password_hash)
                SELECT 'trade_buyer_' || i, 'buyer ' || i, 'test' FROM generate_series(1, ?) AS i
                RETURNING id
                """, Long.class, BUYERS).stream().map(this::participant).toList();
    }

    @AfterAll
    void dropTestSchema() {
        db.execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
    }

    @Test
    void competingBuyersReserveExactlyOneOrder() throws Exception {
        var request = newRequest();
        var results = concurrently(BUYERS, i -> {
            try {
                return orders.create(request, buyers.get(i)).id();
            } catch (ApiException conflict) {
                assertThat(conflict.status()).isEqualTo(HttpStatus.CONFLICT);
                return null;
            }
        });
        var winners = results.stream().filter(id -> id != null).toList();
        assertThat(winners).hasSize(1);
        assertSingleReservation(request.goodsId(), winners.getFirst());
    }

    @Test
    void identicalRetriesReturnTheSameReservationButChangedTermsConflict() throws Exception {
        var request = newRequest();
        var results = concurrently(BUYERS, i -> orders.create(request, buyers.getFirst()).id());
        assertThat(results).containsOnly(results.getFirst());
        assertSingleReservation(request.goodsId(), results.getFirst());
        var changed = new CreateOrderRequest(request.goodsId(), null, null, null, request.meetupTime(), "变更约定");
        assertConflict(() -> orders.create(changed, buyers.getFirst()));
        orders.buyerCancel(results.getFirst(), null, buyers.getFirst());
        assertThat(orders.create(request, buyers.getFirst()).id()).isNotEqualTo(results.getFirst());
    }

    @Test
    void parallelSimulationAndCallbacksProduceOneEscrowAndOneTransaction() throws Exception {
        var pending = pendingPayment();
        var callback = provider.simulateSuccessfulPayment(pending);
        var results = concurrently(BUYERS, i -> i % 2 == 0
                ? orders.simulatePayment(pending.orderId(), buyers.getFirst())
                : orders.processPaymentCallback(callback, null));
        assertThat(results).allSatisfy(result -> {
            assertThat(result.id()).isEqualTo(pending.id());
            assertThat(result.status()).isEqualTo("ESCROWED");
        });
        assertThat(orderStatus(pending.orderId())).isEqualTo("PAID_PENDING_MEETUP");
        assertThat(count("SELECT count(*) FROM payment_orders WHERE order_id = ?", pending.orderId())).isOne();
        assertThat(count("SELECT count(*) FROM payment_callback_logs WHERE payment_order_id = ?", pending.id())).isOne();
        assertThat(count("SELECT count(*) FROM payment_transactions WHERE payment_order_id = ?", pending.id())).isOne();
        assertThat(count("SELECT count(*) FROM order_state_records WHERE order_id = ? AND event_type = 'PAYMENT_ESCROWED'",
                pending.orderId())).isOne();
        assertThat(count("SELECT count(*) FROM notifications WHERE related_id = ? AND type = 'PAYMENT_ESCROWED'",
                pending.orderId())).isEqualTo(2);
        assertThat(count("SELECT count(*) FROM operation_logs WHERE target_id = ? AND action = 'PAYMENT_CALLBACK_PROCESSED'",
                pending.id())).isOne();
    }

    @Test
    void expiredPaymentCommitsCancellationBeforeReportingConflict() {
        var pending = pendingPayment();
        expire(pending);
        assertConflict(() -> orders.simulatePayment(pending.orderId(), buyers.getFirst()));
        assertCancelledAndReleased(pending);
    }

    @Test
    void timeoutWorkerSkipsBusyOrdersAndClaimsThemNextTime() {
        var busy = pendingPayment();
        var available = pendingPayment();
        expire(busy);
        expire(available);
        // 一个事务持有订单锁，另一个连接应跳过它并处理其余超时订单。
        try (var executor = Executors.newSingleThreadExecutor()) {
            transactions.executeWithoutResult(status -> {
                repository.findOrderByIdForUpdate(busy.orderId()).orElseThrow();
                var result = java.util.concurrent.CompletableFuture.supplyAsync(() ->
                        transactions.execute(worker -> {
                            db.execute("SET LOCAL lock_timeout = '2s'");
                            return orders.cancelExpiredPendingPayments();
                        }), executor);
                assertThat(result.join()).isOne();
                assertThat(orderStatus(busy.orderId())).isEqualTo("PENDING_PAYMENT");
                assertCancelledAndReleased(available);
            });
        }
        assertThat(orders.cancelExpiredPendingPayments()).isOne();
        assertCancelledAndReleased(busy);
        assertThat(orders.cancelExpiredPendingPayments()).isZero();
    }

    @Test
    void aDelayedCallbackCannotCollectAnExpiredOrCancelledOrder() {
        var pending = pendingPayment();
        expire(pending);
        assertConflict(() -> orders.processPaymentCallback(provider.simulateSuccessfulPayment(pending), null));
        assertCancelledAndReleased(pending);
        assertConflict(() -> orders.processPaymentCallback(provider.simulateSuccessfulPayment(pending), null));
        assertNoMoneyMovement(pending);
    }

    @Test
    void buyerCancellationClosesAnOpenPaymentAndPreventsLateCollection() {
        var pending = pendingPayment();
        orders.buyerCancel(pending.orderId(), null, buyers.getFirst());
        assertCancelledAndReleased(pending);
        assertConflict(() -> orders.processPaymentCallback(provider.simulateSuccessfulPayment(pending), null));
        assertNoMoneyMovement(pending);
    }

    @Test
    void failedReleaseDoesNotCommitAPartialCancellation() {
        var pending = pendingPayment();
        db.update("UPDATE goods SET current_occupied_order_id = NULL WHERE current_occupied_order_id = ?", pending.orderId());
        assertConflict(() -> orders.buyerCancel(pending.orderId(), null, buyers.getFirst()));
        assertThat(orderStatus(pending.orderId())).isEqualTo("PENDING_PAYMENT");
        assertThat(repository.findLatestPaymentByOrder(pending.orderId())).contains(pending);
    }

    @Test
    void callbackCannotBypassFrozenAmountAndPaymentStatusChecks() {
        var pending = pendingPayment();
        var callback = provider.simulateSuccessfulPayment(pending);
        db.update("UPDATE trade_orders SET frozen_amount = 100.00 WHERE id = ?", pending.orderId());
        assertConflict(() -> orders.processPaymentCallback(callback, null));
        db.update("UPDATE trade_orders SET frozen_amount = 99.50 WHERE id = ?", pending.orderId());
        repository.closeActivePaymentsByOrder(pending.orderId(), Instant.now());
        assertConflict(() -> orders.processPaymentCallback(callback, null));
        assertThat(orderStatus(pending.orderId())).isEqualTo("PENDING_PAYMENT");
        assertNoMoneyMovement(pending);
    }

    @Test
    void replayCannotReplaceTheAmountOfAnEscrowedPayment() {
        var pending = pendingPayment();
        var callback = provider.simulateSuccessfulPayment(pending);
        orders.processPaymentCallback(callback, null);
        assertConflict(() -> orders.processPaymentCallback(new PaymentProviderCallback(callback.provider(),
                callback.callbackNo(), callback.transactionNo(), pending.id(), BigDecimal.ONE, callback.status(),
                callback.occurredAt(), callback.payloadSummary()), null));
    }

    @Test
    void reusedCallbackOrTransactionNumberCannotPayAnotherOrder() {
        var paid = pendingPayment();
        var callback = provider.simulateSuccessfulPayment(paid);
        orders.processPaymentCallback(callback, null);
        var pending = pendingPayment();
        var other = provider.simulateSuccessfulPayment(pending);
        assertConflict(() -> orders.processPaymentCallback(new PaymentProviderCallback(other.provider(),
                callback.callbackNo(), other.transactionNo(), pending.id(), pending.amount(), other.status(),
                other.occurredAt(), other.payloadSummary()), null));
        assertConflict(() -> orders.processPaymentCallback(new PaymentProviderCallback(other.provider(),
                other.callbackNo(), callback.transactionNo(), pending.id(), pending.amount(), other.status(),
                other.occurredAt(), other.payloadSummary()), null));
        assertThat(orderStatus(pending.orderId())).isEqualTo("PENDING_PAYMENT");
        assertNoMoneyMovement(pending);
    }

    @Test
    void failedStateHistoryInsertRollsBackPaymentCallbackAndTransaction() {
        var pending = pendingPayment();
        var callback = provider.simulateSuccessfulPayment(pending);
        // 操作者外键校验发生在托管、流水和订单更新之后。
        assertThatThrownBy(() -> orders.processPaymentCallback(callback, -1L))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(orderStatus(pending.orderId())).isEqualTo("PENDING_PAYMENT");
        assertThat(repository.findLatestPaymentByOrder(pending.orderId())).contains(pending);
        assertNoMoneyMovement(pending);
        assertThat(orders.processPaymentCallback(callback, null).status()).isEqualTo("ESCROWED");
    }

    @Test
    void failedSellerNotificationRollsBackOrderAndReservation() {
        var request = newRequest();
        db.execute("ALTER TABLE notifications ADD CONSTRAINT fail_order_notice CHECK (type <> 'ORDER_CREATED') NOT VALID");
        try {
            assertThatThrownBy(() -> orders.create(request, buyers.getFirst()))
                    .isInstanceOf(DataIntegrityViolationException.class);
        } finally {
            db.execute("ALTER TABLE notifications DROP CONSTRAINT fail_order_notice");
        }
        assertThat(count("SELECT count(*) FROM trade_orders WHERE goods_id = ?", request.goodsId())).isZero();
        assertThat(count("SELECT count(*) FROM goods WHERE id = ? AND status = 'ON_SALE' AND current_occupied_order_id IS NULL",
                request.goodsId())).isOne();
    }

    private void assertSingleReservation(long goodsId, long orderId) {
        assertThat(count("SELECT count(*) FROM trade_orders WHERE goods_id = ?", goodsId)).isOne();
        assertThat(db.queryForObject("SELECT current_occupied_order_id FROM goods WHERE id = ? AND status = 'RESERVED'",
                Long.class, goodsId)).isEqualTo(orderId);
        assertThat(count("SELECT count(*) FROM order_state_records WHERE order_id = ? AND event_type = 'ORDER_CREATED'",
                orderId)).isOne();
        assertThat(count("SELECT count(*) FROM notifications WHERE related_id = ? AND type = 'ORDER_CREATED'", orderId)).isOne();
    }

    private void assertCancelledAndReleased(PaymentOrderRecord payment) {
        assertThat(orderStatus(payment.orderId())).isEqualTo("CANCELLED");
        assertThat(repository.findLatestPaymentByOrder(payment.orderId()).orElseThrow().status())
                .isEqualTo(PaymentOrderStatus.CLOSED);
        assertThat(count("""
                SELECT count(*) FROM goods g JOIN trade_orders o ON o.goods_id = g.id
                WHERE o.id = ? AND g.status = 'ON_SALE' AND g.current_occupied_order_id IS NULL
                """, payment.orderId())).isOne();
        assertNoMoneyMovement(payment);
    }

    private void assertNoMoneyMovement(PaymentOrderRecord payment) {
        assertThat(count("SELECT count(*) FROM payment_transactions WHERE payment_order_id = ?", payment.id())).isZero();
        assertThat(count("SELECT count(*) FROM payment_callback_logs WHERE payment_order_id = ?", payment.id())).isZero();
        assertThat(count("SELECT count(*) FROM notifications WHERE related_id = ? AND type = 'PAYMENT_ESCROWED'",
                payment.orderId())).isZero();
    }

    private void assertConflict(Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ApiException.class,
                error -> assertThat(error.status()).isEqualTo(HttpStatus.CONFLICT));
    }

    private CreateOrderRequest newRequest() {
        long goodsId = db.queryForObject("""
                INSERT INTO goods (seller_id, category_id, title, description, condition_level, list_price, status, audit_status)
                VALUES (?, (SELECT min(id) FROM categories), '并发测试商品', '用于验证单件商品并发交易的测试商品',
                        'NEW', 99.50, 'ON_SALE', 'APPROVED') RETURNING id
                """, Long.class, seller.id());
        return new CreateOrderRequest(goodsId, null, null, null, Instant.parse("2030-01-02T03:04:05.123456789Z"), "  面交  ");
    }

    private PaymentOrderRecord pendingPayment() {
        long orderId = orders.create(newRequest(), buyers.getFirst()).id();
        orders.sellerConfirm(orderId, seller);
        repository.createPayment("PAY-" + orderId, orderId, new BigDecimal("99.50"), Instant.now());
        return repository.findLatestPaymentByOrder(orderId).orElseThrow();
    }

    private void expire(PaymentOrderRecord payment) {
        db.update("UPDATE trade_orders SET updated_at = now() - interval '16 minutes' WHERE id = ?", payment.orderId());
    }

    private String orderStatus(long orderId) {
        return db.queryForObject("SELECT status FROM trade_orders WHERE id = ?", String.class, orderId);
    }

    private int count(String sql, long id) {
        return db.queryForObject(sql, Integer.class, id);
    }

    private CurrentPrincipal participant(long id) {
        return new CurrentPrincipal(id, "user" + id, "user" + id, "ACTIVE", Set.of("VERIFIED_STUDENT"), id,
                Instant.MAX, Instant.MAX);
    }

    // 在事务外同步起跑。每个线程独立调用 Spring 代理，连接由真实连接池分配。
    private <T> List<T> concurrently(int requests, IntFunction<T> operation) throws Exception {
        var start = new CyclicBarrier(requests);
        try (var executor = Executors.newFixedThreadPool(requests)) {
            List<Future<T>> futures = new ArrayList<>();
            for (int i = 0; i < requests; i++) {
                int index = i;
                futures.add(executor.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    return operation.apply(index);
                }));
            }
            List<T> results = new ArrayList<>();
            for (var future : futures) {
                results.add(future.get(30, TimeUnit.SECONDS));
            }
            return results;
        }
    }
}
