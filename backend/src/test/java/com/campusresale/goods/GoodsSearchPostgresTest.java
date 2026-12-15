package com.campusresale.goods;

import static org.assertj.core.api.Assertions.assertThat;

import com.campusresale.goods.GoodsRepository.SearchCriteria;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** 在独立 PostgreSQL 模式上运行真实迁移和商品检索，不依赖本地应用数据库。 */
@EnabledIfEnvironmentVariable(named = "CAMPUS_TEST_DB_URL", matches = ".+")
class GoodsSearchPostgresTest {
    private static final String SCHEMA = "search_" + UUID.randomUUID().toString().replace("-", "");
    private static JdbcTemplate db;
    private static GoodsRepository goods;

    @BeforeAll
    static void prepareDatabase() {
        var source = new DriverManagerDataSource(
                System.getenv("CAMPUS_TEST_DB_URL"),
                System.getenv("CAMPUS_TEST_DB_USER"),
                System.getenv("CAMPUS_TEST_DB_PASSWORD"));
        var properties = new Properties();
        properties.setProperty("currentSchema", SCHEMA + ",public");
        source.setConnectionProperties(properties);
        db = new JdbcTemplate(source);
        db.execute("CREATE SCHEMA " + SCHEMA);
        Flyway.configure().dataSource(source).defaultSchema(SCHEMA).load().migrate();
        goods = new GoodsRepository(db, new NamedParameterJdbcTemplate(db));
    }

    @AfterAll
    static void removeSchema() {
        if (db != null) db.execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
    }

    private static SearchCriteria query(String word, String sort) {
        return new SearchCriteria(word, null, null, null, null, null, sort);
    }

    /** 精确标题比描述更相关，按价格排序时仍服从用户指定顺序。 */
    @Test
    void recommendsTitleBeforeDescriptionAndKeepsExplicitSort() {
        long direct = insert("青松耳机", "一副全新降噪耳机，包装完好", 90);
        long prefix = insert("青松耳机配件", "原厂替换耳罩，外观无磕碰", 50);
        long loose = insert("通用耳机盒", "适用于青松耳机，可在宿舍楼下取", 10);
        var search = query("青松耳机", "RECOMMENDED");
        var first = goods.listPublic(search, 1, 2);
        assertThat(first).extracting(GoodsRecord::id).containsExactly(direct, prefix);
        assertThat(first.getFirst().recommendationReason()).contains("标题");
        assertThat(goods.listPublic(search, 2, 2)).extracting(GoodsRecord::id).containsExactly(loose);
        assertThat(goods.listPublic(query("青松耳机", "PRICE_ASC"), 1, 3))
                .extracting(GoodsRecord::id).containsExactly(loose, prefix, direct);
        assertThat(goods.listPublic(query("青松耳机", "LATEST"), 1, 3))
                .extracting(GoodsRecord::id).containsExactly(loose, prefix, direct);
    }

    @Test
    void wildcardCharactersAreLiteralAndBothQueriesRespectModeration() {
        long published = insert("测试折扣100%_OK", "有完整配件，附带原装包装和发票", 28);
        insert("测试折扣1000XOK", "仅用于校内转让，附带包装和发票", 21);
        for (String flag : List.of("audit_status='PENDING'", "is_deleted=true", "status='RESERVED'")) {
            long hidden = insert("测试折扣100%_OK", "这一条不能出现在公开商品搜索页", 19);
            db.update("UPDATE goods SET " + flag + " WHERE id=?", hidden);
        }
        var criteria = query("100%_OK", "RECOMMENDED");
        assertThat(goods.countPublic(criteria)).isOne();
        assertThat(goods.listPublic(criteria, 1, 20)).extracting(GoodsRecord::id).containsExactly(published);
    }

    @Test
    void findsChineseTermsAcrossFieldsAndKeepsTitleEvidence() {
        long item = insert("星野 无线机械键盘", "适合学习打字，原装配件含静音轴", 36);
        var search = query("无线键盘 静音轴", "RECOMMENDED");
        // 只测试按空白拆分的词，不要求把非连续的汉字当作连续子串。
        assertThat(goods.countPublic(search)).isZero();
        search = query("机械键盘 静音轴", "RECOMMENDED");
        assertThat(goods.countPublic(search)).isOne();
        assertThat(goods.listPublic(search, 1, 20)).extracting(GoodsRecord::id).containsExactly(item);
    }

    /** 有结果的关键字页一次完成取数和总数，越界页也应保留总数。 */
    @Test
    void keywordPagesCountOnceAndPreserveTotalsPastTheLastPage() {
        insert("紫桐耳罩", "耳机配套维护组件，支持校内取货", 50);
        insert("紫桐耳罩套装", "耳机配套维护组件，支持校内取货", 55);
        var template = new PlanTemplate(db);
        var service = new GoodsService(new GoodsRepository(db, template), null, null, null);
        var first = service.publicList("紫桐耳罩", null, null, null, null, null, null, 1, 1);
        assertThat(first.items()).extracting(GoodsSummary::title).containsExactly("紫桐耳罩");
        assertThat(first.total()).isEqualTo(2);
        assertThat(template.countQueries).isZero();
        var past = service.publicList("紫桐耳罩", null, null, null, null, null, null, 3, 1);
        assertThat(past.items()).isEmpty();
        assertThat(past.total()).isEqualTo(2);
    }

    /** 只在显式请求时扩容数据，统计同一事务里取首页和精确总数的用时，并输出实际查询的执行计划。 */
    @Test
    @EnabledIfEnvironmentVariable(named = "CAMPUS_SEARCH_BENCHMARK", matches = "true")
    void benchmarkSearch() {
        db.execute("""
            INSERT INTO goods(seller_id, category_id, title, description, condition_level, list_price,
                              status, audit_status, published_at)
            SELECT u.id, c.id,
                   CASE WHEN n % 100 = 0 THEN 'MapleDock'
                        WHEN n % 50 = 0 THEN 'MapleDock adapter ' || n
                        ELSE 'Notebook ' || n END,
                   CASE WHEN n % 10 = 0 THEN 'Campus accessory for MapleDock ' || n
                        ELSE 'Campus accessory model ' || n END,
                   'LIKE_NEW', 10 + n % 100, 'ON_SALE', 'APPROVED',
                   TIMESTAMPTZ '2026-01-01 00:00:00Z' + n * INTERVAL '1 minute'
            FROM generate_series(1,100000) AS n CROSS JOIN users u CROSS JOIN categories c
            WHERE u.username='seller_demo' AND c.code='BOOKS'
            """);
        db.execute("ANALYZE goods");
        var template = new PlanTemplate(db);
        var service = new GoodsService(new GoodsRepository(db, template), null, null, null);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(db.getDataSource()));
        tx.setReadOnly(true);
        tx.setIsolationLevel(TransactionTemplate.ISOLATION_REPEATABLE_READ);
        double[] elapsed = new double[20];
        long exact = 0;
        for (int run = -3; run < elapsed.length; run++) {
            long start = System.nanoTime();
            var items = tx.execute(status -> {
                var page = service.publicList("MapleDock", null, null, null, null, null, "RECOMMENDED", 1, 20);
                if (page.total() != 10_000L) throw new AssertionError("Unexpected match count");
                return page.items();
            });
            if (run >= 0) elapsed[run] = (System.nanoTime() - start) / 1_000_000.0;
            assertThat(items).hasSize(20);
            exact = items.stream().filter(row -> row.title().equals("MapleDock")).count();
        }
        Arrays.sort(elapsed);
        System.out.printf(Locale.ROOT, "SEARCH_BENCHMARK exact=%d/20 median=%.2fms p95=%.2fms%n",
                exact, (elapsed[9] + elapsed[10]) / 2, elapsed[18]);
        template.explain();
    }

    /** 记录真实列表语句，避免基准 SQL 和线上逻辑分别维护。 */
    private static final class PlanTemplate extends NamedParameterJdbcTemplate {
        private int countQueries;
        private String listSql;
        private SqlParameterSource parameters;

        PlanTemplate(JdbcTemplate jdbc) {
            super(jdbc);
        }

        @Override
        public <T> T queryForObject(String sql, SqlParameterSource params, Class<T> type) {
            countQueries++;
            return super.queryForObject(sql, params, type);
        }

        @Override
        public <T> List<T> query(String sql, SqlParameterSource params, RowMapper<T> mapper) {
            listSql = sql;
            parameters = params;
            return super.query(sql, params, mapper);
        }

        void explain() {
            super.query("EXPLAIN (ANALYZE, BUFFERS, TIMING OFF) " + listSql, parameters,
                    (rs, row) -> rs.getString(1)).forEach(System.out::println);
        }
    }

    private static long insert(String title, String description, int price) {
        return db.queryForObject("""
                INSERT INTO goods(seller_id, category_id, title, description, condition_level, list_price,
                                  status, audit_status, published_at)
                SELECT u.id, c.id, ?, ?, 'LIKE_NEW', ?, 'ON_SALE', 'APPROVED', TIMESTAMPTZ '2026-01-02 00:00:00Z'
                FROM users u CROSS JOIN categories c WHERE u.username='seller_demo' AND c.code='BOOKS'
                RETURNING id
                """, Long.class, title, description, price);
    }
}
