# 재청킹 배치 연쇄 실패 재현 (2026-11-23)

2026-07-22 커밋 `f24dfbf`(재청킹 시 유니크 제약 위반과 배치 연쇄 실패 수정)을 실제
PostgreSQL에서 다시 재현한 기록이다. 7월 기록과 달라진 점은 "7월 기록과 달라진 점" 절에 모았다.

## 왜 다시 재현했나

7월 기록만으로는 확인할 수 없는 것이 세 가지 있었다.

- 원본 실행 로그가 저장소에 없다. 숫자는 커밋 메시지와 `docs/archive/progress-log.md`에 적힌 값뿐이다.
- 수정 후 결과가 기록마다 다르다. 커밋 메시지는 "20건 전부 성공", 30초 뒤 문서 커밋(`0fef842`)은
  "18건 중 8건 성공(나머지 10건은 배치 크기 제한)"이다.
- 회귀 테스트가 없다. `f24dfbf`는 `ChunkingService.java`와 `application.yml`만 바꿨다.

또 7월 기록은 "문서별 try/catch가 소용없던 이유"를 PostgreSQL의 aborted 상태로만 설명했고,
Spring의 rollback-only가 함께 걸렸는지는 확인하지 않았다.

## 방법

- 테스트: `backend/src/test/java/com/insightstock/insightstock/chunking/RechunkTransactionReproductionTest.java` (커밋 `1536b0f`)
- DB: Testcontainers로 docker-compose와 같은 `pgvector/pgvector:pg16`을 테스트마다 새로 띄우고
  Flyway(V1~V7)로 실제 스키마를 만든다. `uk_chunks_disclosure_chunk_index UNIQUE (disclosure_id, chunk_index)` 포함.
  로컬 DB(`insight-stock-postgres`)는 쓰지 않는다.
- 수정 전 동작: `f24dfbf` 직전 `chunkPending()`/`chunkDisclosure()` 본문을 테스트 안에 옮겼다
  (배치 전체를 트랜잭션 하나로 감싸고 문서별 try/catch, `clear()` 뒤 flush 없음).
  `@Transactional` 메서드 대신 `TransactionTemplate`으로 같은 경계를 만들었다. 커밋 시점과
  rollback-only 처리 규칙은 같다. 청크 생성은 운영 코드의 `buildChunks()`를 그대로 호출한다.
- 수정 후 동작: 운영 `ChunkingService.chunkPending()`을 그대로 호출한다. 운영 코드는 바꾸지 않았다.
- 오류 주입(시나리오 2): 테스트 컨테이너 DB에만 트리거를 만들어 `POISON`이 들어간 청크 INSERT를
  거부한다. 수정 전과 수정 후 모두 똑같이 DB 오류가 나게 하려는 것으로, 운영 스키마에는 없다.
- SQL 순서: Hibernate `StatementInspector`로 실제로 나가는 SQL을 순서대로 기록해 chunks 테이블의
  INSERT와 DELETE만 골라 본다.
- 각 시나리오 3회 실행, 실행마다 테이블을 비우고 데이터를 다시 만든다. 유료 API 호출 없음.

## 결과 (2026-11-23 실행, 3회 모두 같음)

"롤백"은 루프 안에서는 예외 없이 지나갔는데 최종적으로 저장되지 않은 문서 수다.

| 시나리오 | 방식 | 대상 | 저장 | 루프 안 실패 | 롤백 | 예외 |
|---|---|---|---|---|---|---|
| 1. flush 순서 (기존 청크 3개인 문서 1건) | 수정 전 (flush 없음) | 1 | 0 | 1 | 0 | 23505 유니크 위반. chunks SQL `[INSERT]` |
| | 수정 후 (운영 코드) | 1 | 1 | 0 | 0 | 없음. chunks SQL `[DELETE, DELETE, DELETE, INSERT]` |
| 2. 트랜잭션 범위 (20건 중 10번째에 DB 오류) | 수정 전 (배치 트랜잭션 1개) | 20 | 0 | 11 | 9 | 10번째 P0001(주입 오류), 11~20번째 25P02, 커밋 시 `UnexpectedRollbackException` |
| | 수정 후 (문서별 트랜잭션) | 20 | 19 | 1 | 0 | 10번째만 P0001 |
| 3. 7월 상황 (기존 청크가 있는 20건 재청킹) | A 배치 트랜잭션 + flush 없음 (7월 당시) | 20 | 0 | 20 | 0 | 1번째 23505, 나머지 19건 25P02, 커밋 시 `UnexpectedRollbackException` |
| | B 배치 트랜잭션 + flush 있음 | 20 | 20 | 0 | 0 | 없음 |
| | C 문서별 트랜잭션 + flush 없음 | 20 | 0 | 20 | 0 | 20건 모두 각자 23505 (25P02 없음) |
| | D 문서별 트랜잭션 + flush 있음 (운영 코드) | 20 | 20 | 0 | 0 | 없음, 기존 청크 잔존 0건 |

25P02 예외의 체인은 다음과 같다. pgjdbc가 트랜잭션을 망가뜨린 첫 오류를 원인으로 붙이기 때문에,
예외 체인의 맨 끝만 보면 25P02가 가려지고 첫 오류(23505 등)만 보인다.

```
GenericJDBCException
  <- PSQLException[25P02 ERROR: current transaction is aborted, commands ignored until end of transaction block]
  <- PSQLException[23505 ERROR: duplicate key value violates unique constraint "uk_chunks_disclosure_chunk_index"]
```

## 7월 기록과 달라진 점

1. **rollback-only도 실제로 걸린다.** 7월 기록은 연쇄 실패의 원인을 PostgreSQL이 오류 뒤 명령을
   거부하는 상태(25P02)로만 적었다. 재현해 보니 첫 오류가 리포지토리 `save()` 안에서 나면서 Spring이
   바깥 트랜잭션을 rollback-only로 표시하고, 커밋 때 `UnexpectedRollbackException`이 난다. 그래서
   오류 전에 예외 없이 처리된 문서까지 함께 롤백된다(시나리오 2의 롤백 9건). try/catch는 예외만
   삼킬 뿐, PostgreSQL 쪽 상태도 Spring 쪽 상태도 되돌리지 못한다.
2. **7월 실패를 직접 고친 것은 flush다.** 7월 상황(시나리오 3)에서 트랜잭션 범위는 그대로 두고
   flush만 추가해도(B) 20건이 모두 성공한다. 반대로 트랜잭션만 문서별로 나누고 flush가 없으면(C)
   20건이 각자 유니크 위반으로 실패한다. 7월 재청킹 대상 문서는 모두 기존 chunk_index를 다시 쓰는
   문서라, flush 순서가 고쳐지지 않으면 트랜잭션을 어떻게 나눠도 성공할 수 없다.
3. **트랜잭션 분리는 오류 전파를 막는 수정이다.** 문서별 트랜잭션은 7월의 유니크 위반 자체를 고친 것이
   아니라, 한 문서의 DB 오류가 같은 배치의 다른 문서로 번지지 않게 막는다. 시나리오 2에서 같은 오류
   1건이 수정 전에는 저장 0건, 수정 후에는 19건 저장으로 끝난다. 이후 만든 `IndexingService`와
   `EmbeddingService`가 처음부터 문서 또는 sub-batch 단위 트랜잭션을 쓴 것도 이 이유다.
4. **7월 커밋 메시지의 서술은 재현과 맞다.** "1건 유니크 위반 뒤 나머지 19건이 current transaction is
   aborted로 연쇄 실패"는 시나리오 3-A와 같다.
5. **재현으로 풀리지 않은 것.** 수정 후 성공 건수(20건과 8건)의 차이는 당시 대상 문서 구성이 남아 있지
   않아 판별할 수 없다. 또 7월 검증 지표였던 "chunk_index 중복 0건"은 유니크 제약 때문에 수정 여부와
   상관없이 항상 성립하므로 수정 효과를 보여 주는 지표가 아니다. 재현에서는 기존 청크 잔존 0건과
   문서별 저장 건수로 확인했다.

## 회귀 테스트 운영

- 기본 `./gradlew test`에 포함한다. 테스트 3개 합계 약 1.7초(컨테이너 기동 약 1초 별도)이고 유료 API를
  부르지 않는다.
- Docker가 필요하다. `@Testcontainers(disabledWithoutDocker = true)`라서 Docker를 쓸 수 없으면 실패하지
  않고 건너뛴다. Docker를 쓸 수 없게 만든 실행에서 skipped 3건, failures 0건을 확인했다. Docker 데몬을
  완전히 끈 상태는 따로 확인하지 않았다.
- CI는 이미 `docker compose`를 쓰는 러너라 그대로 실행된다(`docs/ci.md`).
- Testcontainers는 첫 실행 때 홈 폴더에 `~/.testcontainers.properties`(Docker 연결 방식 캐시)를 만든다.
- 이 테스트만 돌리려면: `cd backend && ./gradlew test --tests 'com.insightstock.insightstock.chunking.RechunkTransactionReproductionTest'`

## 남은 한계

- 수치는 모두 2026-11 재현값이다. 2026-07 당시 실제 실행 결과가 아니다.
- 시나리오 2의 오류는 테스트용 트리거로 만든 것이다. 실제 운영에서 어떤 오류가 날지는 다를 수 있다.
- 운영 코드에서 청킹에 실패한 문서는 상태를 바꾸지 않고 로그만 남겨 PARSED로 남는다. 그래서 다음 실행
  때마다 다시 시도되고, 재시도 횟수 제한이나 `FAILED` 전환은 없다(`ChunkingService.java`의
  `chunkOneInOwnTransaction`).
