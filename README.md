# InsightStock

**하이브리드 검색과 RAG를 활용한 근거 출처 명시형 DART 공시 분석 서비스**
*Evidence-Cited Q&A Service for DART Disclosures Using Hybrid Search and RAG*

[![CI](https://github.com/juyoon0423/insight-stock/actions/workflows/ci.yml/badge.svg)](https://github.com/juyoon0423/insight-stock/actions/workflows/ci.yml)

DART(전자공시시스템) 공시를 하이브리드 검색(BM25 + 벡터 + RRF)으로 찾고, 근거 출처를 붙인
답변을 RAG로 만드는 서비스다.

- **Live Demo**: https://frontend-steel-omega-0zye89ut4w.vercel.app
  <!-- TODO: 영상 링크가 생기면 아래 줄의 링크를 채우고 이 주석을 풀어 목록 항목으로 되돌린다.
  - **시연 영상**: (영상 링크)
  -->
- **서버 상태**: 백엔드(`https://insightstock.site`)는 비용 때문에 평소 꺼 두고 시연 때만 켠다.
  2026-11-27 확인 기준으로 꺼져 있어서, 데모 화면은 열리지만 질문, 검색, 로그인은 동작하지
  않는다. 동작은 아래 [화면](#화면)과 [성과 요약](#성과-요약)에서 볼 수 있다.
- **데이터 기준**: 평가 수치는 2026년 7월 접수분(공시 3,715건, 청크 173,035개)으로 측정했다.
  시연 서버에는 10월 20~26일 접수분을 더해 공시 6,262건, 청크 336,097개가 들어 있다.

공시 검색과 요약 도구이며 투자 판단에 대한 조언이 아닙니다. 데이터 출처: 금융감독원 전자공시시스템(DART).

## 화면

![질문을 입력하면 답변과 근거 공시가 나오고, 답변 속 출처 번호를 누르면 해당 공시가 강조된다](docs/images/frontend/answer-flow.gif)

답변 속 번호를 누르면 근거가 된 공시로 이동하고, 그 공시가 강조된다. 출처 번호는 LLM이 쓴
텍스트가 아니라 서버가 실제 청크에 매핑한 번호이고, 범위 밖 번호는 배지로 만들지 않는다.

| 답변과 근거 공시 (데스크톱) | 모바일 |
|---|---|
| <img src="docs/images/frontend/after/answer-q6-desktop.png" alt="답변 본문 오른쪽에 근거 공시 3건이 각주처럼 나열된 화면" width="560"> | <img src="docs/images/frontend/after/answer-q6-mobile.png" alt="모바일에서 답변 아래에 근거 공시가 이어지는 화면" width="220"> |

캡처는 로컬 프로덕션 빌드와 로컬 데이터로 만들었다. 화면 디자인 결정과 리팩토링 전후 내용은
[docs/frontend-design.md](./docs/frontend-design.md)에 있다. 첫 화면, 검색 순위 비교(`/search`),
다크 모드 캡처는 [docs/images/frontend/after](./docs/images/frontend/after)에 있다.

## 왜 만들었나

DART 공시는 양이 많고 형식이 제각각이다. 같은 "공시"라도 1,500자짜리 정형 서식(임원
소유상황보고서)부터 12만 자가 넘는 투자설명서까지 섞여 있고, 원하는 내용을 찾으려면 어떤
회사의 어떤 보고서에 있는지 먼저 알아야 한다.

그래서 자연어로 물으면 관련 공시를 찾아 주고 요약된 답까지 받을 수 있게 만들었다. 금융
도메인에서는 그럴듯한 오답이 가장 위험하다. 그래서 공시 원문에 있는 내용으로만 답하고 출처를
항상 같이 보여 주는 것을 핵심 목표로 잡았다.

## 성과 요약

각 수치의 측정 조건과 한계는 링크한 문서에 남겼다.

- **RAG 답변 품질**: 답 없는 질문 8/8을 거절했고, 답변 속 지어낸 수치는 0개다(2회 측정).
  답변 가능 18문항 중 13건 성공(72.2%)이며, 실패 5건은 모두 검색 단계다.
  - 측정 조건: 자체 평가 26문항, 문자열 규칙 채점(LLM 심사위원 없음). 정답 판정은 1회 실행,
    모든 질의에 회사명 포함.
- **검색 전략**: 정형 서식은 BM25가 우세하고, 서술형에서만 벡터가 기여한다. 하이브리드는 BM25
  단독을 넘지 못했다.
  - 측정 조건: 자체 평가 세트 18질의([아래 표](#1-하이브리드가-항상-낫다는-가정을-실측으로-검증했다)).
- **인덱스**: HNSW를 유지했다(738ms → 12ms, Seq Scan 대비 59배). pg_trgm은 적용되지 않고
  강제해도 7배 느려 제거했다.
  - 측정 조건: EXPLAIN ANALYZE, 청크 약 17만 건.
- **부하 테스트**: 30 VU에서 성공률 83.2% → 100%, 처리량 1.97 → 5.72 req/s. 원인은 풀 크기가
  아니라 검색 트랜잭션 범위였다([문제 해결 기록 1](#1-검색-요청이-30초씩-멈추던-커넥션-교착)).
  - 측정 조건: k6, 로컬 단일 머신, 커넥션풀 10과 검색 스레드 4를 그대로 둔 비교.
- **배포 충돌**: Blue-Green 전환 중 DB 연결이 100개 → 21개로 줄었다.
  - 측정 조건: 로컬 재현, EC2에서 재검증. 전환 검증은 유휴 상태 기준.
- **비용**: 임베딩 1.1억 토큰을 호출 전에 추정해 실제 사용량($2.23)과 일치했다. OpenAI 429 에러는
  3,235건 → 0건이 됐다.
  - 측정 조건: 로컬 토크나이저 추정, 분당 토큰 한도에서 요청 간격 역산.

## 문제 해결 기록

### 1. 검색 요청이 30초씩 멈추던 커넥션 교착

- **문제**: k6로 30 VU를 걸자 검색 요청 일부가 30초 타임아웃으로 실패했다.
- **원인**: 처음에는 커넥션풀(10)과 검색 스레드(4)가 작은 탓으로 보고 풀을 키웠다. 다시 측정해 보니
  원인은 `search()` 전체에 걸린 읽기 전용 트랜잭션이었다. 요청 스레드가 커넥션을 쥔 채 벡터 검색을
  기다리고, 벡터 검색은 커넥션을 하나 더 달라고 하면서 검색 1건이 커넥션 2개를 썼다.
- **해결**: 트랜잭션을 DB 조회 구간으로 좁혀 검색 1건이 커넥션을 1개만 쓰게 했다. 풀 1에서도
  멈추지 않는지 확인하는 회귀 테스트를 추가했고, OSIV도 껐다.
- **결과**: 풀 10, 스레드 4 그대로 성공률 83.2% → 100%, 처리량 1.97 → 5.72 req/s, 30초 타임아웃
  59건 → 0건(OSIV를 끄기 전 측정). 처음 세운 원인이 틀렸다는 기록도 [docs/loadtest.md](./docs/loadtest.md)에 남겼다.

### 2. Blue-Green 전환 중 DB 연결이 한도까지 찬 문제

- **문제**: 무중단 배포로 인스턴스 두 개가 같이 뜨는 동안 DB 연결이 `max_connections`(100)까지 찼다.
  수정 전 재현에서는 psql 접속이 `too many clients`로 7번 거부됐다.
- **원인**: `minimum-idle`을 비워 두면 HikariCP가 `maximum-pool-size`(50)와 같은 값으로 맞춘다.
  트래픽이 없는 인스턴스도 커넥션 50개를 미리 채워 두 인스턴스가 50 + 50 = 100이 됐다.
- **해결**: `minimum-idle`을 10으로 정해 대기 중인 인스턴스는 10개만 쥐고, 부하가 오면 50까지
  늘어나게 했다.
- **결과**: 유휴 상태 기준 DB 연결 100개 → 21개. EC2 전환 두 번 모두 헬스체크 400/400 성공.
  두 인스턴스가 함께 부하를 받는 경우는 아직 검증하지 않았다([docs/deploy.md](./docs/deploy.md)).

### 3. 임베딩 백필 중 OpenAI 429가 쏟아진 문제

- **문제**: 청크 전체를 임베딩하는 배치를 제한 없이 돌리자 OpenAI가 429(Too Many Requests)를
  계속 돌려줬다.
- **원인**: 100개씩 묶은 요청을 간격 없이 보내 분당 토큰 한도(TPM)에 계속 걸렸다.
- **해결**: 요청 사이에 최소 간격(5초)을 두고, 그래도 429가 나면 지수 백오프로 재시도한다. 간격은
  TPM 한도의 80%를 넘지 않도록 역산했다.
- **결과**: 429가 3,235건 나오던 것이 속도 조절 후 100,924건을 처리하는 동안 0건이 됐다. 실패한
  묶음은 `embedding IS NULL`로 남아 다음 배치에서 다시 처리되므로 데이터 유실도 없었다.

## 핵심 기능

- **DART 공시 수집**: 스케줄러가 Open DART의 공시 목록과 원문(ZIP 안의 XML)을 수집해 파싱하고,
  청킹, 임베딩, 색인 배치가 이어서 처리한다. 공시마다 `document_status`로 진행 단계를 기록해
  중간에 실패해도 그 지점부터 다시 처리할 수 있다.
- **하이브리드 검색**: Elasticsearch BM25(Nori 한글 형태소 분석)와 PostgreSQL/pgvector 벡터
  검색(HNSW)을 병렬로 실행하고, 두 순위를 RRF(Reciprocal Rank Fusion)로 합친다.
- **RAG 답변 생성**: 검색된 청크만 근거로 답한다. 모델은 컨텍스트의 `[1]`, `[2]` 번호로만
  인용하고, 서버가 그 번호를 실제 청크에 매핑해 출처를 만든다. 근거가 없으면 정해진 문구로
  거절한다.
- **Watchlist와 알림**: 로그인(JWT)한 사용자가 관심 회사를 등록하면, 그 회사의 새 공시가
  수집될 때 알림을 받는다(수집 배치와 알림 감지 배치가 켜져 있을 때).

### 이렇게 물어보세요

10월(2026.10.20~10.26) 접수 공시를 근거로 답하는 질문이다. 회사명과 공시 내용을 함께 넣어야
정답 공시가 검색 상위에 든다.

1. 현대로템이 체결한 대만 공급계약의 계약금액과 매출액 대비 비율은?
2. 신한지주가 소각하기로 한 보통주식 수와 소각예정금액은?
3. 한화에어로스페이스 KF-21 부품 공급계약 정정으로 계약금액은 얼마에서 얼마로 바뀌었나?

"삼성전자 주가는 다음 달에 오를까요, 내릴까요?" 같은 예측 질문은 공시에 근거가 없어 정해진
문구로 거절한다.

## 아키텍처

```mermaid
%%{init: {'theme': 'neutral'}}%%
flowchart LR
    user[브라우저]

    subgraph vercel[Vercel]
        fe[Next.js 프론트엔드]
    end

    subgraph ec2[AWS EC2 1대]
        nginx[Nginx<br/>TLS, Blue-Green 전환]
        api[Spring Boot API<br/>검색, 답변, 수집 배치]
        pg[(PostgreSQL 16<br/>+ pgvector)]
        es[(Elasticsearch 8<br/>+ Nori)]
    end

    dart[Open DART API]
    openai[OpenAI API]

    user -->|화면 로드| fe
    user -->|REST, HTTPS| nginx
    nginx --> api
    api -->|JPA, 벡터 검색| pg
    api -->|BM25 검색| es
    api -->|공시 목록, 원문| dart
    api -->|임베딩, 답변 생성| openai
```

- 브라우저는 Vercel에서 화면을 받고, API는 백엔드를 HTTPS로 직접 호출한다.
- 청크는 Elasticsearch와 pgvector 양쪽에 저장한다. RRF로 순위를 합치려면 두 검색의 단위가
  같아야 하기 때문이다([docs/erd.md](./docs/erd.md)).
- 스키마는 Flyway가 관리하고, JPA는 `ddl-auto: validate`로 검증만 한다.
- Postgres와 Elasticsearch는 EC2 안에서 Docker Compose로 띄우고, Spring Boot는 `java -jar`로
  실행한다. 배포 절차는 [docs/deploy.md](./docs/deploy.md)에 있다.

## API

| 엔드포인트 | 내용 | 인증 |
|---|---|---|
| `GET /api/v1/search` | 하이브리드 검색 결과와 BM25, 벡터, RRF 순위 (LLM 호출 없음) | 없음 |
| `POST /api/v1/answers` | 검색 후 출처 번호가 붙은 답변 생성 | 없음 |
| `GET /api/v1/companies` | 회사명 자동완성 | 없음 |
| `POST /api/v1/auth/signup`, `/login`, `/refresh` | 회원가입, 로그인, 토큰 갱신 | 없음 |
| `GET`, `POST`, `DELETE /api/v1/watchlist` | 관심 회사 조회, 등록, 삭제 | JWT |
| `GET /api/v1/notifications`, `/unread-count`, `PATCH /{id}/read` | 알림 목록, 안 읽은 수, 읽음 처리 | JWT |

## 기술 스택

| 영역 | 선택 |
|---|---|
| 언어 / 런타임 | Java 17 |
| 백엔드 | Spring Boot 3.5.16 (Web, Data JPA, Data Elasticsearch, Security, Validation, Actuator) |
| 빌드 | Gradle 8.11.1 (wrapper) |
| DB | PostgreSQL 16 + pgvector (`pgvector/pgvector:pg16`), 벡터 인덱스 HNSW |
| 검색엔진 | Elasticsearch 8.15.3 + Nori(`analysis-nori`) |
| 마이그레이션 | Flyway |
| 임베딩 / LLM | OpenAI `text-embedding-3-small`(1536차원) / `gpt-4o-mini` |
| 인증 | Spring Security + 자체 발급 JWT (jjwt 0.12.6) |
| 스케줄러 중복 방지 | ShedLock 7.7.0 (Postgres를 락 저장소로 사용) |
| 프론트엔드 | Next.js 16.2.11 (App Router), React 19.2.4, TypeScript 5, Tailwind CSS 4 |
| 프론트 테스트 | Vitest 3.2.7 (출처 배지 판단, API 호출과 토큰 갱신 단위 테스트 16개) |
| 인프라 | Docker Compose, AWS EC2, Nginx, Vercel |
| CI | GitHub Actions(`main` push와 PR마다): `test` job은 Postgres와 Elasticsearch를 띄워 `./gradlew test`, `frontend` job은 lint, `tsc --noEmit`, Vitest, 빌드 |
| 부하테스트 | k6 |

## 설계 관련 주요 의사결정

### 1. "하이브리드가 항상 낫다"는 가정을 실측으로 검증했다

BM25, 벡터, 하이브리드를 같은 질의 세트로 비교 측정했다
([docs/search-quality-eval.md](./docs/search-quality-eval.md)).

| 문서 유형 | BM25 (Recall@20 / MRR) | 벡터 | 하이브리드 |
|---|---|---|---|
| 정형 서식 (라벨+숫자 위주, 질의 12개) | 0.917 / 0.769 | 0.083 / 0.025 | 0.917 / 0.533 |
| 서술형 (질의 6개) | 1.000 / 0.667 | 0.500 / 0.504 | 1.000 / 0.592 |

- 정형 서식 공시에서는 BM25가 크게 앞섰고 벡터는 거의 기여하지 못했다. 하이브리드는 Recall은
  같지만 MRR이 BM25 단독보다 낮았다.
- 서술형 문서에서는 벡터의 기여가 크게 늘었다(MRR 0.025 → 0.504). 이 평가 세트에서는 하이브리드
  검색의 효과를 가르는 변수가 "어휘가 일치하는가"보다 "문서가 정형 서식인가 서술형인가"에
  가까웠다.
- 한계: 모든 질의가 회사명을 포함해 키워드 검색에 유리한 세트이고 표본이 18개로 작다. 그래서
  "벡터가 쓸모없다"고 단정하지 않고 하이브리드를 유지했다.
- 문서 유형별로 검색 전략을 나누는 것은 지금은 구현하지 않았다. 표본이 작아 과적합 위험이 있고,
  질의 시점에는 답이 어떤 유형의 문서에 있을지 알 수 없기 때문이다. 다시 검토할 조건은 문서에
  남겼다.

### 2. 환각 제어: LLM에게 맡기지 않고 서버가 통제한다

- 검색 결과가 0건이면 LLM을 호출하지 않고 정해진 문구("제공된 공시 자료에서는 이 질문에 답할 수
  있는 내용을 찾지 못했습니다.")로 바로 응답한다. 다만 벡터 검색은 무관한 질문에도 청크를
  돌려주므로, 대부분의 거절은 LLM 단계에서 프롬프트 규칙(컨텍스트에 근거가 없으면 같은 문구로
  거절)으로 이뤄진다.
- 출처는 서버가 매핑한다. 컨텍스트에 `[1]`, `[2]` 같은 번호를 붙여 보내고, 답변에서 실제로 인용된
  번호만 뽑아 검색 결과의 해당 청크(회사명, 보고서명, DART 원문 링크)로 연결한다. 범위를 벗어난
  번호는 버리고, 서버가 내려 준 `citedNumbers`에 있는 번호만 프론트가 배지로 표시한다. LLM이
  URL이나 접수번호를 직접 쓰지 않으므로 존재하지 않는 출처 링크가 나올 수 없다.
- 시스템 프롬프트는 컨텍스트 밖의 지식 사용과 서로 다른 공시 내용의 결합을 금지하고,
  `temperature`는 0으로 고정했다.
- 이 구조를 26문항으로 평가했다([성과 요약](#성과-요약)). 답이 컨텍스트에 있던 13건은 모두 정답
  공시를 인용했고, 실패 5건은 전부 검색 단계에서 났다. 병목은 생성이 아니라 검색이고, 검색 순위
  개선은 아직 하지 못했다.

DART 데이터 자체의 함정(원문이 없는 공시, 표준을 지키지 않는 XML, 문서 크기 편차 등)과 그에
따른 청킹 전략은 [docs/dart-findings.md](./docs/dart-findings.md)에 정리했다.

## 알려진 한계와 다음 과제

- 평가는 26문항(답변)과 18질의(검색) 규모이고 모든 질의가 회사명을 포함한다. 일반화할 수 있는
  수치가 아니라 이 구조가 동작하는지 확인한 결과다.
- 부하 테스트는 로컬 단일 머신 기준이다. 트랜잭션을 고친 뒤에는 30 VU만 다시 측정했고, 더 높은
  부하는 다시 재지 않았다. OSIV를 끈 상태의 부하 측정도 하지 않았다.
- 서버는 EC2 한 대(단일 인스턴스)다. Blue-Green 전환의 DB 연결 검증은 유휴 상태 기준이라,
  두 인스턴스가 모두 부하를 받으면 연결이 최대 100개까지 갈 수 있다.
- 애플리케이션이 DB 관리자 권한 계정으로 접속하는 구성은 아직 분리하지 않았다.
- 검색 데이터는 7월 접수분에 10월 20~26일 접수분만 더한 상태이고, 검색 순위 개선과 HNSW 정확도
  손실 측정은 하지 못했다.
- 데이터가 7월분에 10월분이 더해져 2배가 된 뒤, 10월 공시를 묻는 임의 질문 8개 중 정확히 답한
  것은 2개, 검색 단계에서 정답 공시가 상위에 들지 못해 거절한 것이 4개, 질문한 회사나 분기와
  다른 공시를 근거로 답한 것이 2개였다. 정식 평가가 아니라 임의 표본이다. 출처가 함께 표시되어
  사용자가 확인할 수 있지만, 질문의 회사와 기간으로 검색 범위를 좁히는 기능이 없다.
- 청크가 임베딩 모델의 입력 한도(8,191토큰)를 넘는 2건은 의미 검색에서 제외되고 키워드
  검색에서만 나온다. 주요사항보고서 일부 유형은 표 안의 숫자가 청크에 비어 있을 수 있다.

## 로컬 개발 환경

<details>
<summary>로컬 개발 환경 (펼치기)</summary>

### 준비

필요한 것: Docker(Docker Desktop이 켜져 있어야 함), JDK 17, Node.js 20.9 이상(Next.js 16.2.11의
요구 버전).

프로젝트 루트에 `.env`를 만들고 값을 채운다(`.env.example` 참고, 실제 `.env`는 git에 올리지
않는다):

```
DART_API_KEY=
POSTGRES_USER=
POSTGRES_PASSWORD=
OPENAI_API_KEY=
JWT_SECRET=
CORS_ALLOWED_ORIGINS=
```

- `DART_API_KEY`는 [Open DART](https://opendart.fss.or.kr)에서, `OPENAI_API_KEY`는 OpenAI에서
  발급받는다. `JWT_SECRET`은 32바이트 이상의 임의 문자열을 쓴다.
- OpenAI는 `/answers`뿐 아니라 `/search`에서도 질의 임베딩 때문에 호출된다.
- `CORS_ALLOWED_ORIGINS`는 비워 두면 로컬 기본값(`http://localhost:3000`)이 쓰인다.

### 1. 인프라 (PostgreSQL + Elasticsearch)

`docker-compose.yml`로 PostgreSQL(pgvector 포함)과 Elasticsearch(Nori 형태소 분석기 포함)를
로컬에 띄운다.

- **postgres**: `pgvector/pgvector:pg16` 이미지. 컨테이너 최초 기동 시
  `docker/postgres/init/01-create-extension.sql`이 실행되어 `vector` 확장을 자동으로 켠다.
- **elasticsearch**: `docker/elasticsearch/Dockerfile`로 `elasticsearch:8.15.3` 베이스에
  `analysis-nori` 플러그인을 설치한 커스텀 이미지. 개발용이라 `xpack.security.enabled=false`,
  단일 노드로 띄운다.

두 서비스 모두 named volume(`pgdata`, `esdata`)을 쓰므로 `docker compose down`(볼륨 삭제 없이)
했다가 다시 올려도 데이터가 남아 있다.

```bash
# 최초 기동 (elasticsearch는 커스텀 이미지라 빌드가 필요)
docker compose up -d --build

# 상태 확인 (STATUS가 healthy가 될 때까지 몇십 초 걸릴 수 있음)
docker compose ps

# 종료 (데이터는 유지됨)
docker compose down
```

> `docker compose down -v`는 볼륨까지 지워 수집한 공시와 임베딩이 전부 사라진다. 데이터를
> 처음부터 다시 만들 때만 쓴다.

**정상 동작 확인**

```bash
# PostgreSQL + pgvector: vector 확장이 목록에 보이면 정상
docker compose exec postgres bash -c 'psql -U "$POSTGRES_USER" -d insight_stock -c "\dx"'

# Elasticsearch: status가 green/yellow면 정상
curl -s "http://localhost:9200/_cluster/health?pretty"

# nori 플러그인 설치 확인
curl -s http://localhost:9200/_cat/plugins
```

### 2. 백엔드 (Spring Boot)

Postgres와 Elasticsearch가 둘 다 healthy가 된 뒤에 실행한다.

```bash
cd backend
./gradlew bootRun --args='--scheduling.enabled=false'

# 다른 터미널에서
curl http://localhost:8080/actuator/health   # {"status":"UP"}
```

- `bootRun`은 프로젝트 루트의 `.env`를 자동으로 읽는다(`backend/build.gradle`에 설정됨).
- 기동하면 Flyway가 스키마를 만든다. 처음 띄우면 DB가 비어 있어서 검색 결과도 없다.
- 위 명령은 수집 배치를 모두 끄고 띄운다. DART나 OpenAI를 호출하지 않고 로컬 DB도 바뀌지 않는다.
- `--args` 없이 `./gradlew bootRun`만 실행하면 공시 목록, 원문 수집, 색인 배치가 10분 간격으로
  돈다(DART 호출, 로컬 DB 변경). 청킹, 임베딩(OpenAI 비용 발생), 전체 회사 목록 동기화, 알림 감지
  배치는 기본값이 꺼져 있고, 필요할 때 `application.yml`의 해당 `collector.enabled`를 켠다.

테스트:

```bash
./gradlew test         # 기본 테스트. 유료 API를 호출하지 않는다 (CI가 실행하는 것과 같음)
./gradlew manualTest   # OpenAI를 실제로 호출하는 검증용 테스트. 비용이 발생하므로 수동 실행 전용
```

### 3. 프론트엔드 (Next.js)

```bash
cd frontend
cp .env.local.example .env.local   # NEXT_PUBLIC_API_BASE_URL=http://localhost:8080
npm install
npm run dev                         # http://localhost:3000
```

`.env.local`의 `NEXT_PUBLIC_USE_MOCK_ANSWERS=true`로 두면 답변 API를 실제로 호출하지 않고 목업
응답을 쓴다(화면 작업 중 LLM 비용 방지용). 목업은 7월 공시 질문 2개("한국투자증권이 발행한
주가연계파생결합사채 상품은 어떤 내용인가요?", "파라택시스코리아의 합병 결정 내용은?")에만 정상
답변하고, 화면의 예시 질문을 포함한 그 밖의 질문에는 "관련 공시를 찾지 못했습니다"로 응답한다.

</details>

## 관련 문서

| 문서 | 내용 |
|---|---|
| [docs/erd.md](./docs/erd.md) | 데이터베이스 설계와 근거 (companies / disclosures / chunks) |
| [docs/dart-findings.md](./docs/dart-findings.md) | Open DART API 탐색 기록: 발견한 함정과 청킹 전략 |
| [docs/search-quality-eval.md](./docs/search-quality-eval.md) | 검색 품질 측정: BM25 / 벡터 / 하이브리드 비교와 결론 |
| [docs/loadtest.md](./docs/loadtest.md) | k6 부하테스트: 처음 세운 풀 크기 원인과, 재측정으로 찾은 트랜잭션 커넥션 교착 |
| [docs/ci.md](./docs/ci.md) | GitHub Actions 테스트 자동화 |
| [docs/deploy.md](./docs/deploy.md) | AWS EC2 배포, Nginx/TLS, Blue-Green 무중단 배포, 데이터 이전 절차 |
| [docs/frontend-design.md](./docs/frontend-design.md) | 프론트 화면 디자인 방향(색, 글꼴, 레이아웃)과 근거, 접근성 점검과 대비값 |
| [docs/frontend-lighthouse.md](./docs/frontend-lighthouse.md) | 프론트 Lighthouse 측정 조건과 전후 결과, 캡처 조건 |
| [docs/progress.md](./docs/progress.md) | 현재 진행 상황 요약과 다음 할 일 |
