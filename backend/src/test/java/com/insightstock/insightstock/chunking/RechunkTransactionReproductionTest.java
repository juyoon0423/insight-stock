package com.insightstock.insightstock.chunking;

import static org.assertj.core.api.Assertions.assertThat;

import com.insightstock.insightstock.domain.Chunk;
import com.insightstock.insightstock.domain.Disclosure;
import com.insightstock.insightstock.domain.DocumentStatus;
import com.insightstock.insightstock.repository.DisclosureRepository;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import org.hibernate.resource.jdbc.spi.StatementInspector;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

// 재청킹 배치 연쇄 실패(커밋 f24dfbf, 2026-07-22) 재현 및 회귀 테스트.
//
// 당시에는 원본 로그가 남지 않았고 회귀 테스트도 없어서, 같은 조건을 실제 PostgreSQL에서 다시
// 만들어 두 원인을 따로 확인한다.
//   1) flush 순서: clear() 뒤 flush 없이 같은 chunk_index로 새 청크를 넣으면 유니크 제약 위반
//   2) 트랜잭션 범위: 배치 전체가 트랜잭션 하나면 한 문서의 DB 오류가 나머지 문서까지 실패시킴
//
// - DB: Testcontainers로 docker-compose와 같은 pgvector/pgvector:pg16을 새로 띄우고 Flyway
//   마이그레이션(V1의 uk_chunks_disclosure_chunk_index 포함)으로 실제 스키마를 만든다. 로컬
//   DB(insight-stock-postgres)는 건드리지 않는다. Docker가 없으면 실패하지 않고 건너뛴다.
// - 운영 코드(ChunkingService)는 바꾸지 않는다. 수정 전 동작은 f24dfbf 직전 코드를 이 클래스의
//   legacy* 메서드로 옮겨 재현하고, 수정 후 동작은 운영 ChunkingService를 그대로 호출한다.
// - 유료 API 호출 없음(청킹은 순수 문자열 처리 + DB).
@DataJpaTest(properties = {
        "spring.jpa.properties.hibernate.session_factory.statement_inspector="
                + "com.insightstock.insightstock.chunking.RechunkTransactionReproductionTest$SqlRecorder"
})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import(ChunkingService.class)
@Testcontainers(disabledWithoutDocker = true)
// @DataJpaTest는 기본으로 테스트 메서드를 트랜잭션 하나로 감싸는데, 여기서는 트랜잭션 경계
// 자체가 검증 대상이라 끈다(각 시나리오가 직접 트랜잭션을 연다).
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@ExtendWith(OutputCaptureExtension.class)
public class RechunkTransactionReproductionTest {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres"));

    private static final int BATCH_SIZE = 20;
    private static final int EXISTING_CHUNKS_PER_DOC = 3;
    private static final int RUNS = 3;
    // 시나리오 2에서 일부러 실패시킬 문서의 위치(id 순서 기준 1부터). 가운데에 두어
    // "실패 전에 처리된 문서"와 "실패 뒤 문서"가 각각 어떻게 되는지 함께 본다.
    private static final int POISON_POSITION = 10;
    private static final String POISON_MARKER = "POISON";
    private static final String UNIQUE_CONSTRAINT = "uk_chunks_disclosure_chunk_index";

    @Autowired
    private ChunkingService chunkingService;
    @Autowired
    private DisclosureRepository disclosureRepository;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @Autowired
    private DataSource dataSource;

    private JdbcTemplate jdbc;
    private TransactionTemplate transactionTemplate;

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(dataSource);
        transactionTemplate = new TransactionTemplate(transactionManager);
        // 시나리오 2의 "일부러 실패하는 문서"용 트리거. 테스트 컨테이너 DB에만 만든다(운영
        // 스키마/마이그레이션에는 없음). content에 POISON이 들어간 청크 INSERT만 거부하므로
        // 다른 시나리오에는 영향이 없다. 수정 전/후 어느 방식이든 똑같이 DB 오류가 나게 하려고
        // Java 예외가 아니라 DB 쪽에서 실패시킨다.
        jdbc.execute("""
                CREATE OR REPLACE FUNCTION test_reject_poison_chunk() RETURNS trigger AS $$
                BEGIN
                    IF NEW.content LIKE '%POISON%' THEN
                        RAISE EXCEPTION 'test: injected chunk insert failure';
                    END IF;
                    RETURN NEW;
                END;
                $$ LANGUAGE plpgsql
                """);
        jdbc.execute("DROP TRIGGER IF EXISTS test_reject_poison_chunk ON chunks");
        jdbc.execute("""
                CREATE TRIGGER test_reject_poison_chunk BEFORE INSERT ON chunks
                FOR EACH ROW EXECUTE FUNCTION test_reject_poison_chunk()
                """);
    }

    // =====================================================================
    // 시나리오 1: flush 순서 (이미 청크 3개가 있는 문서 1건을 재청킹)
    // =====================================================================
    @Test
    void scenario1_flushOrder() {
        List<RunResult> legacy = new ArrayList<>();
        List<RunResult> current = new ArrayList<>();
        List<String> legacySql = null;
        List<String> currentSql = null;

        for (int run = 1; run <= RUNS; run++) {
            resetDatabase();
            seedDisclosures(1, true, -1);
            SqlRecorder.start();
            legacy.add(runLegacyPerDocument("S1", "수정 전(flush 없음)", run, false));
            legacySql = SqlRecorder.stopAndGetChunkStatements();

            resetDatabase();
            seedDisclosures(1, true, -1);
            SqlRecorder.start();
            current.add(runCurrent("S1", "수정 후(운영 코드)", run));
            currentSql = SqlRecorder.stopAndGetChunkStatements();
        }

        print("시나리오 1: flush 순서", legacy, current);
        System.out.println("[S1] 수정 전 chunks 테이블 SQL 순서: " + legacySql);
        System.out.println("[S1] 수정 후 chunks 테이블 SQL 순서: " + currentSql);

        assertSameEveryRun(legacy);
        assertSameEveryRun(current);
        // 수정 전: DELETE가 나가기 전에 INSERT가 나가 유니크 제약 위반으로 실패
        assertThat(legacy.get(0).succeeded()).isZero();
        assertThat(legacy.get(0).loopExceptions().keySet()).singleElement().asString()
                .contains("PSQLException[23505").contains(UNIQUE_CONSTRAINT);
        assertThat(legacySql).first().isEqualTo("INSERT");
        assertThat(legacySql).doesNotContain("DELETE");
        // 수정 후: 기존 청크 DELETE 3건이 모두 INSERT보다 먼저 나가고 성공
        assertThat(current.get(0).succeeded()).isEqualTo(1);
        assertThat(currentSql).containsExactly("DELETE", "DELETE", "DELETE", "INSERT");
    }

    // =====================================================================
    // 시나리오 2: 트랜잭션 범위 (기존 청크 없는 20건 중 10번째 1건이 DB 오류)
    // =====================================================================
    @Test
    void scenario2_transactionScope(CapturedOutput output) {
        List<RunResult> legacy = new ArrayList<>();
        List<RunResult> current = new ArrayList<>();

        for (int run = 1; run <= RUNS; run++) {
            resetDatabase();
            seedDisclosures(BATCH_SIZE, false, POISON_POSITION);
            legacy.add(runLegacyBatch("S2", "수정 전(배치 트랜잭션 1개)", run, false));

            resetDatabase();
            seedDisclosures(BATCH_SIZE, false, POISON_POSITION);
            int logStart = output.getOut().length();
            RunResult result = runCurrent("S2", "수정 후(문서별 트랜잭션)", run);
            current.add(result.withLoopExceptions(failuresFromLog(output.getOut().substring(logStart))));
        }

        print("시나리오 2: 트랜잭션 범위 (" + POISON_POSITION + "번째 문서에 DB 오류 주입)", legacy, current);

        assertSameEveryRun(legacy);
        assertSameEveryRun(current);
        RunResult before = legacy.get(0);
        assertThat(before.succeeded()).isZero();
        assertThat(before.failedInLoop()).isEqualTo(BATCH_SIZE - POISON_POSITION + 1);
        assertThat(before.rolledBack()).isEqualTo(POISON_POSITION - 1);
        // 실패 뒤 문서들은 PostgreSQL 25P02로 실패하고, 커밋은 Spring rollback-only로 거부된다
        assertThat(countContaining(before.loopExceptions(), "25P02")).isEqualTo(BATCH_SIZE - POISON_POSITION);
        assertThat(before.commitException()).startsWith("UnexpectedRollbackException");
        RunResult after = current.get(0);
        assertThat(after.succeeded()).isEqualTo(BATCH_SIZE - 1);
        assertThat(after.failedInLoop()).isEqualTo(1);
    }

    // =====================================================================
    // 시나리오 3: 7월 상황 (기존 청크가 있는 20건 재청킹), 두 원인을 2x2로 분리
    // =====================================================================
    @Test
    void scenario3_julyRechunk(CapturedOutput output) {
        Map<String, List<RunResult>> byMode = new LinkedHashMap<>();
        for (int run = 1; run <= RUNS; run++) {
            resetDatabase();
            seedDisclosures(BATCH_SIZE, true, -1);
            byMode.computeIfAbsent("A", k -> new ArrayList<>())
                    .add(runLegacyBatch("S3", "A 배치 트랜잭션 + flush 없음(7월 당시)", run, false));

            resetDatabase();
            seedDisclosures(BATCH_SIZE, true, -1);
            byMode.computeIfAbsent("B", k -> new ArrayList<>())
                    .add(runLegacyBatch("S3", "B 배치 트랜잭션 + flush 있음", run, true));

            resetDatabase();
            seedDisclosures(BATCH_SIZE, true, -1);
            byMode.computeIfAbsent("C", k -> new ArrayList<>())
                    .add(runLegacyPerDocument("S3", "C 문서별 트랜잭션 + flush 없음", run, false));

            resetDatabase();
            seedDisclosures(BATCH_SIZE, true, -1);
            int logStart = output.getOut().length();
            RunResult result = runCurrent("S3", "D 문서별 트랜잭션 + flush 있음(운영 코드)", run);
            byMode.computeIfAbsent("D", k -> new ArrayList<>())
                    .add(result.withLoopExceptions(failuresFromLog(output.getOut().substring(logStart))));
        }

        System.out.println();
        System.out.println("===== 시나리오 3: 기존 청크가 있는 " + BATCH_SIZE + "건 재청킹 =====");
        byMode.values().forEach(results -> results.forEach(r -> System.out.println(r.toLine())));

        byMode.values().forEach(RechunkTransactionReproductionTest::assertSameEveryRun);
        assertThat(byMode.get("A").get(0).succeeded()).isZero();
        assertThat(countContaining(byMode.get("A").get(0).loopExceptions(), "25P02")).isEqualTo(BATCH_SIZE - 1);
        assertThat(byMode.get("A").get(0).commitException()).startsWith("UnexpectedRollbackException");
        assertThat(countContaining(byMode.get("C").get(0).loopExceptions(), "25P02")).isZero();
        assertThat(byMode.get("B").get(0).succeeded()).isEqualTo(BATCH_SIZE);
        assertThat(byMode.get("C").get(0).succeeded()).isZero();
        assertThat(byMode.get("C").get(0).failedInLoop()).isEqualTo(BATCH_SIZE);
        assertThat(byMode.get("D").get(0).succeeded()).isEqualTo(BATCH_SIZE);
        // 수정 후 재청킹된 문서에는 기존 청크가 하나도 남지 않고 새 청크만 있다
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM chunks WHERE content LIKE '기존 청크%'", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM chunks", Integer.class)).isEqualTo(BATCH_SIZE);
    }

    // =====================================================================
    // 실행 방식
    // =====================================================================

    // f24dfbf 직전 chunkPending(): 배치 전체가 @Transactional 하나, 문서별 try/catch.
    // @Transactional 메서드 대신 TransactionTemplate으로 같은 경계를 만든다(커밋 시점과
    // rollback-only 처리 규칙은 같다).
    private RunResult runLegacyBatch(String scenario, String mode, int run, boolean flushFirst) {
        Map<String, Integer> loopExceptions = new LinkedHashMap<>();
        int[] attempted = {0};
        int[] failed = {0};
        String commitException = "-";
        long start = System.nanoTime();
        try {
            transactionTemplate.executeWithoutResult(status -> {
                List<Disclosure> targets = disclosureRepository.findByDocumentStatus(
                        DocumentStatus.PARSED, PageRequest.of(0, BATCH_SIZE, Sort.by("id")));
                for (Disclosure disclosure : targets) {
                    attempted[0]++;
                    try {
                        legacyChunkDisclosure(disclosure, flushFirst);
                    } catch (Exception e) {
                        failed[0]++;
                        loopExceptions.merge(describe(e), 1, Integer::sum);
                    }
                }
            });
        } catch (Exception e) {
            commitException = describe(e);
        }
        return result(scenario, mode, run, attempted[0], failed[0], loopExceptions, commitException, start);
    }

    // 문서마다 트랜잭션을 따로 열지만 flush 순서는 고치지 않은 조합(원인 분리용).
    private RunResult runLegacyPerDocument(String scenario, String mode, int run, boolean flushFirst) {
        Map<String, Integer> loopExceptions = new LinkedHashMap<>();
        List<Long> ids = jdbc.queryForList(
                "SELECT id FROM disclosures WHERE document_status = 'PARSED' ORDER BY id LIMIT ?",
                Long.class, BATCH_SIZE);
        int failed = 0;
        long start = System.nanoTime();
        for (Long id : ids) {
            try {
                transactionTemplate.executeWithoutResult(status ->
                        legacyChunkDisclosure(disclosureRepository.findById(id).orElseThrow(), flushFirst));
            } catch (Exception e) {
                failed++;
                loopExceptions.merge(describe(e), 1, Integer::sum);
            }
        }
        return result(scenario, mode, run, ids.size(), failed, loopExceptions, "-", start);
    }

    // 수정 후: 운영 ChunkingService를 그대로 호출한다. 문서별 예외는 운영 코드가 로그로만
    // 남기므로 실패 건수와 예외 종류는 DB 상태와 로그(failuresFromLog)로 확인한다.
    private RunResult runCurrent(String scenario, String mode, int run) {
        int attempted = jdbc.queryForObject(
                "SELECT count(*) FROM disclosures WHERE document_status = 'PARSED'", Integer.class);
        long start = System.nanoTime();
        chunkingService.chunkPending(BATCH_SIZE);
        int succeeded = countChunked();
        return result(scenario, mode, run, attempted, attempted - succeeded, Map.of(), "-", start);
    }

    // f24dfbf 직전 chunkDisclosure() 본문(try/catch 제외 - 호출하는 쪽이 잡는다).
    // flushFirst=true면 clear() 직후 saveAndFlush()만 추가한다(수정 후 코드와 같은 위치).
    @SuppressWarnings("unchecked")
    private void legacyChunkDisclosure(Disclosure disclosure, boolean flushFirst) {
        List<Chunk> chunks = (List<Chunk>) ReflectionTestUtils.invokeMethod(
                chunkingService, "buildChunks", disclosure.getRawContent());

        disclosure.getChunks().clear();
        if (flushFirst) {
            disclosureRepository.saveAndFlush(disclosure);
        }
        int index = 0;
        for (Chunk chunk : chunks) {
            chunk.setChunkIndex(index++);
            chunk.setDisclosure(disclosure);
            disclosure.getChunks().add(chunk);
        }
        disclosure.setDocumentStatus(DocumentStatus.CHUNKED);
        disclosureRepository.save(disclosure);
    }

    // =====================================================================
    // 데이터 준비와 집계
    // =====================================================================

    private void resetDatabase() {
        jdbc.execute("TRUNCATE chunks, disclosures, companies RESTART IDENTITY CASCADE");
    }

    // PARSED 공시 count건을 만든다. withExistingChunks면 각 공시에 chunk_index 0..2인 기존 청크를
    // 넣어 "이미 청킹됐다가 재정제된 문서"(7월 상황)를 만든다. 원문은 2,000자 미만이라 재청킹하면
    // 청크 1개(chunk_index 0)가 새로 생긴다.
    private void seedDisclosures(int count, boolean withExistingChunks, int poisonPosition) {
        Long companyId = jdbc.queryForObject(
                "INSERT INTO companies (corp_code, corp_name, corp_cls) VALUES ('00000001', '테스트회사', 'Y') RETURNING id",
                Long.class);
        for (int i = 1; i <= count; i++) {
            String raw = "테스트회사 주요사항보고서 본문입니다. 재청킹 재현용 문서 번호 " + i
                    + (i == poisonPosition ? " " + POISON_MARKER : "");
            Long disclosureId = jdbc.queryForObject("""
                    INSERT INTO disclosures (company_id, rcept_no, report_nm, rcept_dt, has_document,
                                             document_status, char_length, raw_content)
                    VALUES (?, ?, '주요사항보고서', '20260722', true, 'PARSED', ?, ?) RETURNING id
                    """, Long.class, companyId, String.format("2026072200%04d", i), raw.length(), raw);
            if (withExistingChunks) {
                for (int index = 0; index < EXISTING_CHUNKS_PER_DOC; index++) {
                    jdbc.update("""
                            INSERT INTO chunks (disclosure_id, chunk_index, chunk_type, chunk_source, content)
                            VALUES (?, ?, 'TEXT', 'WHOLE_DOCUMENT', ?)
                            """, disclosureId, index, "기존 청크 " + index);
                }
            }
        }
    }

    private int countChunked() {
        return jdbc.queryForObject(
                "SELECT count(*) FROM disclosures WHERE document_status = 'CHUNKED'", Integer.class);
    }

    private RunResult result(String scenario, String mode, int run, int attempted, int failedInLoop,
                             Map<String, Integer> loopExceptions, String commitException, long startNanos) {
        long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000;
        int succeeded = countChunked();
        // 루프 안에서는 예외 없이 지나갔는데 최종적으로 커밋되지 않은 문서 수
        int rolledBack = (attempted - failedInLoop) - succeeded;
        return new RunResult(scenario, mode, run, attempted, succeeded, failedInLoop, rolledBack,
                loopExceptions, commitException, elapsedMs);
    }

    // 예외 체인 전체를 "바깥 예외 <- 원인 <- ... " 순서로 요약한다. SQLException에는 SQLState를
    // 붙이고, 체인의 각 SQLException 메시지 첫 줄을 함께 적는다. pgjdbc는 25P02(current
    // transaction is aborted) 예외의 원인으로 트랜잭션을 망가뜨린 첫 오류를 붙이므로, 맨 끝
    // 원인만 보면 25P02가 가려진다.
    private static String describe(Throwable e) {
        StringBuilder sb = new StringBuilder();
        Throwable current = e;
        while (current != null) {
            if (sb.length() > 0) {
                sb.append(" <- ");
            }
            sb.append(current.getClass().getSimpleName());
            if (current instanceof java.sql.SQLException sql) {
                String firstLine = String.valueOf(sql.getMessage()).lines().findFirst().orElse("");
                sb.append("[").append(sql.getSQLState()).append(" ").append(firstLine).append("]");
            }
            if (current.getCause() == current) {
                break;
            }
            current = current.getCause();
        }
        if (!(rootOf(e) instanceof java.sql.SQLException)) {
            sb.append(": ").append(String.valueOf(rootOf(e).getMessage()).lines().findFirst().orElse(""));
        }
        return sb.toString();
    }

    private static Throwable rootOf(Throwable e) {
        Throwable root = e;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return root;
    }

    // 운영 ChunkingService가 남긴 "공시 청킹 실패" 로그 뒤의 스택 트레이스에서 바깥 예외 이름과
    // "Caused by:" 체인을 읽어 예외 종류별 건수로 센다(Gradle 출력은 들여쓰기와 빈 줄이 섞여 있다).
    private static Map<String, Integer> failuresFromLog(String log) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        List<String> lines = log.lines().map(String::trim).toList();
        for (int i = 0; i < lines.size(); i++) {
            if (!lines.get(i).contains("공시 청킹 실패")) {
                continue;
            }
            int j = i + 1;
            while (j < lines.size() && lines.get(j).isEmpty()) {
                j++;
            }
            StringBuilder chain = new StringBuilder(j < lines.size() ? simpleName(lines.get(j)) : "?");
            for (j = j + 1; j < lines.size() && !lines.get(j).contains("공시 청킹"); j++) {
                if (lines.get(j).startsWith("Caused by: ")) {
                    String caused = lines.get(j).substring("Caused by: ".length());
                    chain.append(" <- ").append(simpleName(caused));
                    if (caused.startsWith("org.postgresql.util.PSQLException")) {
                        chain.append("[").append(caused.substring(caused.indexOf(':') + 1).trim()).append("]");
                    }
                }
            }
            counts.merge(chain.toString(), 1, Integer::sum);
        }
        return counts;
    }

    // "org.foo.BarException: 메시지" 에서 BarException만 꺼낸다.
    private static String simpleName(String exceptionLine) {
        String className = exceptionLine.split(":")[0].trim();
        return className.substring(className.lastIndexOf('.') + 1);
    }

    private static void print(String title, List<RunResult> before, List<RunResult> after) {
        System.out.println();
        System.out.println("===== " + title + " =====");
        before.forEach(r -> System.out.println(r.toLine()));
        after.forEach(r -> System.out.println(r.toLine()));
    }

    private static int countContaining(Map<String, Integer> exceptions, String keyword) {
        return exceptions.entrySet().stream()
                .filter(entry -> entry.getKey().contains(keyword))
                .mapToInt(Map.Entry::getValue)
                .sum();
    }

    // 3회 실행 결과가 시간 외에는 모두 같은지 확인한다.
    private static void assertSameEveryRun(List<RunResult> results) {
        RunResult first = results.get(0);
        for (RunResult r : results) {
            assertThat(r.withoutTiming()).isEqualTo(first.withoutTiming());
        }
    }

    record RunResult(String scenario, String mode, int run, int attempted, int succeeded, int failedInLoop,
                     int rolledBack, Map<String, Integer> loopExceptions, String commitException, long elapsedMs) {

        RunResult withLoopExceptions(Map<String, Integer> exceptions) {
            return new RunResult(scenario, mode, run, attempted, succeeded, failedInLoop, rolledBack,
                    exceptions, commitException, elapsedMs);
        }

        List<Object> withoutTiming() {
            return List.of(scenario, mode, attempted, succeeded, failedInLoop, rolledBack,
                    loopExceptions, commitException);
        }

        String toLine() {
            return String.format("[%s] %s | %d회차 | 대상 %d, 성공 %d, 루프 내 실패 %d, 롤백 %d | 문서별 예외 %s | 커밋 예외 %s | %dms",
                    scenario, mode, run, attempted, succeeded, failedInLoop, rolledBack,
                    loopExceptions, commitException, elapsedMs);
        }
    }

    // 실제로 JDBC로 나가는 SQL을 순서대로 기록하는 Hibernate StatementInspector.
    // chunks 테이블에 대한 INSERT/DELETE만 골라 순서를 본다.
    public static class SqlRecorder implements StatementInspector {
        private static final List<String> STATEMENTS = Collections.synchronizedList(new ArrayList<>());
        private static volatile boolean recording = false;

        static void start() {
            STATEMENTS.clear();
            recording = true;
        }

        static List<String> stopAndGetChunkStatements() {
            recording = false;
            List<String> result = new ArrayList<>();
            synchronized (STATEMENTS) {
                for (String sql : STATEMENTS) {
                    String normalized = sql.trim().toLowerCase();
                    if (normalized.startsWith("insert into chunks")) {
                        result.add("INSERT");
                    } else if (normalized.startsWith("delete from chunks")) {
                        result.add("DELETE");
                    }
                }
            }
            return result;
        }

        @Override
        public String inspect(String sql) {
            if (recording) {
                STATEMENTS.add(sql);
            }
            return sql;
        }
    }
}
