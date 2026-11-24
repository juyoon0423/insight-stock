package com.insightstock.insightstock.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import com.insightstock.insightstock.embedding.EmbeddingClient;
import com.insightstock.insightstock.search.dto.KeywordMatch;
import com.insightstock.insightstock.search.dto.RankedChunk;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.metrics.IMetricsTracker;
import com.zaxxer.hikari.metrics.MetricsTrackerFactory;
import com.zaxxer.hikari.metrics.PoolStats;
import java.sql.SQLTransientConnectionException;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

// 검색 1건이 DB 커넥션을 몇 개, 어느 스레드에서 쓰는지 확인하는 회귀 테스트(2026-11-24).
//
// 예전 HybridSearchService.search()에는 메서드 전체에 @Transactional(readOnly = true)가 있었다.
// 그러면 요청 스레드가 트랜잭션 시작과 함께 커넥션을 잡은 채 join()으로 기다리고, 그동안 벡터
// 태스크(search-* 스레드)가 커넥션을 하나 더 요청한다. 풀이 1이면 벡터 태스크는 커넥션을 영영 못
// 받고 connection-timeout(운영 기본 30초)까지 멈췄다가 실패했다. 실측 기록은 docs/loadtest.md
// "후속 검증" 참고.
//
// - 커넥션 풀을 1개로 고정한다. 검색이 동시에 2개를 필요로 하면 곧바로 타임아웃이 나므로,
//   "풀 1에서 멈추지 않고 끝난다"는 것 자체가 "검색 1건이 커넥션을 한 번에 1개만 쓴다"는 증거다.
//   여기에 Hikari 메트릭 훅으로 대여/반납/타임아웃을 스레드 이름과 함께 기록해 직접 확인한다.
// - connection-timeout은 테스트가 오래 걸리지 않게 1초로 줄인다(운영은 기본값 30초).
// - DB: Testcontainers로 docker-compose와 같은 pgvector/pgvector:pg16을 새로 띄운다(로컬 DB 무관).
//   Docker가 없으면 실패하지 않고 건너뛴다.
// - ES 검색과 질의 임베딩(OpenAI)은 대역으로 바꾼다 - 유료 API 호출 없음. 벡터 검색(pgvector
//   쿼리)과 hydrate(지연 로딩 포함)는 실제 코드와 실제 DB로 돈다.
@DataJpaTest(properties = {
        "spring.datasource.hikari.maximum-pool-size=1",
        "spring.datasource.hikari.minimum-idle=1",
        "spring.datasource.hikari.connection-timeout=" + SearchConnectionUsageTest.CONNECTION_TIMEOUT_MS
})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({HybridSearchService.class, VectorSearchService.class, RrfFuser.class, SearchExecutorConfig.class,
        SearchConnectionUsageTest.RecorderConfig.class})
@Testcontainers(disabledWithoutDocker = true)
// @DataJpaTest는 기본으로 테스트 메서드를 트랜잭션으로 감싸는데, 그러면 테스트 스레드가 시작부터
// 커넥션을 쥐게 된다. 트랜잭션 경계 자체가 검증 대상이라 끈다.
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class SearchConnectionUsageTest {

    static final long CONNECTION_TIMEOUT_MS = 1000;

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres"));

    // Flyway는 기동 시 커넥션을 동시에 2개 쓴다(잠금용 + 마이그레이션용). 풀 1로는 앱이 뜨지 않아서
    // (2026-11-24 실측) Flyway에만 별도 접속 정보를 줘 메인 풀과 분리한다.
    @DynamicPropertySource
    static void flywayUsesOwnConnection(DynamicPropertyRegistry registry) {
        registry.add("spring.flyway.url", POSTGRES::getJdbcUrl);
        registry.add("spring.flyway.user", POSTGRES::getUsername);
        registry.add("spring.flyway.password", POSTGRES::getPassword);
    }

    @MockitoBean
    private KeywordSearchService keywordSearchService;
    @MockitoBean
    private EmbeddingClient embeddingClient;

    @Autowired
    private HybridSearchService hybridSearchService;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @Autowired
    private DataSource dataSource;

    private long chunkId;

    @BeforeEach
    void setUp() {
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.update("DELETE FROM chunks");
        jdbc.update("DELETE FROM disclosures");
        jdbc.update("DELETE FROM companies");
        Long companyId = jdbc.queryForObject(
                "INSERT INTO companies (corp_code, corp_name, corp_cls) VALUES ('00126380', '테스트전자', 'Y') RETURNING id",
                Long.class);
        Long disclosureId = jdbc.queryForObject(
                "INSERT INTO disclosures (company_id, rcept_no, report_nm, rcept_dt) "
                        + "VALUES (?, '20260101000001', '현금ㆍ현물배당결정', '20260101') RETURNING id",
                Long.class, companyId);
        chunkId = jdbc.queryForObject(
                "INSERT INTO chunks (disclosure_id, chunk_index, chunk_type, chunk_source, content, embedding) "
                        + "VALUES (?, 0, 'TEXT', 'WHOLE_DOCUMENT', '1주당 배당금 1,000원', CAST(? AS vector)) RETURNING id",
                Long.class, disclosureId, vectorLiteral());

        // ES 갈래는 같은 청크를 1위로 돌려주고, 임베딩은 청크와 같은 벡터를 돌려준다 -
        // 두 갈래 모두 같은 청크를 찾으니 결과는 1건이어야 한다.
        when(keywordSearchService.search(anyString(), anyInt())).thenReturn(List.of(new KeywordMatch(chunkId, 1, 9.0f)));
        when(embeddingClient.embedQuery(anyString())).thenReturn(queryVector());

        RecorderConfig.RECORDER.reset();
    }

    @Test
    void 검색_1건은_커넥션을_한_번에_1개만_쓰고_풀_1에서도_멈추지_않는다() {
        String caller = Thread.currentThread().getName();
        long startedAt = System.nanoTime();

        List<RankedChunk> results = hybridSearchService.search("배당금", 10);

        long elapsedMs = (System.nanoTime() - startedAt) / 1_000_000;
        ConnectionUsageRecorder recorder = RecorderConfig.RECORDER;
        assertThat(results).extracting(RankedChunk::chunkId).containsExactly(chunkId);
        // hydrate가 트랜잭션 안에서 Disclosure/Company 지연 로딩까지 끝냈는지(LazyInitializationException 없음)
        assertThat(results.get(0).corpName()).isEqualTo("테스트전자");
        assertThat(recorder.timeoutThreads).isEmpty();
        assertThat(recorder.peakInUse.get()).isEqualTo(1);
        // 벡터 태스크(search-*)가 먼저 쓰고 반납한 뒤, 요청 스레드가 hydrate에서 쓴다.
        assertThat(recorder.borrowThreads).hasSize(2);
        assertThat(recorder.borrowThreads.get(0)).startsWith("search-");
        assertThat(recorder.borrowThreads.get(1)).isEqualTo(caller);
        assertThat(elapsedMs).isLessThan(CONNECTION_TIMEOUT_MS);
    }

    // 수정 전 구조 재현: 예전 @Transactional(readOnly = true)와 같은 경계(메서드 전체)를
    // TransactionTemplate으로 바깥에서 씌운다. 요청 스레드가 커넥션 1개를 쥔 채 기다리고,
    // 벡터 태스크가 두 번째 커넥션을 기다리다 connection-timeout으로 실패해야 한다.
    @Test
    void 수정_전처럼_search_전체를_트랜잭션으로_감싸면_풀_1에서_벡터_태스크가_타임아웃된다() {
        String caller = Thread.currentThread().getName();
        TransactionTemplate wholeMethodTransaction = new TransactionTemplate(transactionManager);
        wholeMethodTransaction.setReadOnly(true);
        long startedAt = System.nanoTime();

        assertThatThrownBy(() -> wholeMethodTransaction.execute(status -> hybridSearchService.search("배당금", 10)))
                .hasRootCauseInstanceOf(SQLTransientConnectionException.class);

        long elapsedMs = (System.nanoTime() - startedAt) / 1_000_000;
        ConnectionUsageRecorder recorder = RecorderConfig.RECORDER;
        // 커넥션을 먼저 잡은 것은 요청 스레드(트랜잭션 시작 시점). 타임아웃 뒤 요청 스레드가 반납하고
        // 나면 search-* 스레드가 한 번 더 빌릴 수 있는데(예외 변환 과정의 추가 조회로 보임), 이 테스트의
        // 관심사가 아니라 첫 대여만 본다.
        assertThat(recorder.borrowThreads.get(0)).isEqualTo(caller);
        // 기다리다 포기한 것은 벡터 태스크
        assertThat(recorder.timeoutThreads).hasSize(1);
        assertThat(recorder.timeoutThreads.get(0)).startsWith("search-");
        assertThat(elapsedMs).isGreaterThanOrEqualTo(CONNECTION_TIMEOUT_MS);
    }

    private static float[] queryVector() {
        float[] vector = new float[1536];
        Arrays.fill(vector, 0.01f);
        return vector;
    }

    private static String vectorLiteral() {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < 1536; i++) {
            sb.append(i == 0 ? "" : ",").append("0.01");
        }
        return sb.append(']').toString();
    }

    // Hikari 메트릭 훅으로 커넥션 대여/반납/타임아웃을 기록한다. DataSource를 다른 객체로 감싸지
    // 않으므로 Flyway/JPA 자동 설정에는 영향이 없다. 대여와 타임아웃은 해당 스레드에서 호출된다.
    @TestConfiguration
    static class RecorderConfig {
        static final ConnectionUsageRecorder RECORDER = new ConnectionUsageRecorder();

        @Bean
        static BeanPostProcessor hikariMetricsRecorder() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String beanName) {
                    if (bean instanceof HikariDataSource hikari) {
                        hikari.setMetricsTrackerFactory(RECORDER);
                    }
                    return bean;
                }
            };
        }
    }

    static class ConnectionUsageRecorder implements MetricsTrackerFactory {
        final AtomicInteger inUse = new AtomicInteger();
        final AtomicInteger peakInUse = new AtomicInteger();
        final List<String> borrowThreads = new CopyOnWriteArrayList<>();
        final List<String> timeoutThreads = new CopyOnWriteArrayList<>();

        void reset() {
            inUse.set(0);
            peakInUse.set(0);
            borrowThreads.clear();
            timeoutThreads.clear();
        }

        @Override
        public IMetricsTracker create(String poolName, PoolStats poolStats) {
            return new IMetricsTracker() {
                @Override
                public void recordConnectionAcquiredNanos(long elapsedAcquiredNanos) {
                    peakInUse.accumulateAndGet(inUse.incrementAndGet(), Math::max);
                    borrowThreads.add(Thread.currentThread().getName());
                }

                @Override
                public void recordConnectionUsageMillis(long elapsedBorrowedMillis) {
                    inUse.decrementAndGet();
                }

                @Override
                public void recordConnectionTimeout() {
                    timeoutThreads.add(Thread.currentThread().getName());
                }
            };
        }
    }
}
