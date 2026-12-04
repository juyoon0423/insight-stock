# Claude Code와 일한 방식

이 프로젝트의 코드는 대부분 Claude Code가 구현했다. 커밋에도 `Co-Authored-By: Claude`가 붙어 있다.
이 문서는 그 과정에서 내가 맡은 일과 AI에 맡긴 일을 나눠 적고, 각 내용을 작업 당시 기록으로 연결한다.
원본 기록인 [progress-log.md](./archive/progress-log.md)는 작업하면서 쓴 그대로 두었다.

| 내가 한 일 | Claude Code에 맡긴 일 |
|---|---|
| 설계안 검토와 승인, 아키텍처 결정, 작업 규칙 작성 | 설계안 초안, 구현, 테스트와 측정 실행, 기록 작성 |

## 1. 설계를 먼저 정하고 구현을 맡긴다

구현 전에 설계안을 받아 검토하고, 승인한 뒤에 코드를 짜게 했다.

### RAG 답변 생성 ([기록](https://github.com/juyoon0423/insight-stock/blob/main/docs/archive/progress-log.md?plain=1#L243))
- 검토한 항목: 전체 흐름, 프롬프트, 모델과 비용, 출처 표시 방식, top-k
- 정한 것: 모델에게 URL을 쓰게 하지 않고 `[1]`, `[2]` 번호로만 인용하게 했다. 번호를 실제 공시로 바꾸는 일은 서버가 한다. 모델이 URL을 직접 쓰면 그 자체가 환각이 생기는 지점이 되기 때문이다. 모델은 `gpt-4o-mini`로 시작하고 설정값으로 빼 두었다.
- 확인한 결과: 답이 있는 질문에서는 답변 속 인용 `[3][4]`와 화면에 나온 출처 2건이 일치했다. 공시와 무관한 테슬라 질문에는 지어내지 않고 "찾지 못했습니다"라고 답했다. 두 건 합쳐 $0.0017이 들었다.

### API 계층 ([기록](https://github.com/juyoon0423/insight-stock/blob/main/docs/archive/progress-log.md?plain=1#L282))
- 검토한 항목: 경로, 메서드, DTO, 예외 처리, CORS, 응답 시간
- 정한 것: 비용이 드는 `/answers`는 `POST`, 조회만 하는 `/search`는 `GET`으로 나눴다. 에러는 Spring 표준 `ProblemDetail`로 통일하고 외부 API의 원본 에러 메시지는 클라이언트에 보내지 않게 했다.
- 확인한 결과: 잘못된 요청 4종이 모두 같은 형식의 400으로 응답했다. 처리 시간은 `/answers` 1,917ms, `/search` 288ms로 재서 스트리밍 없이 동기 응답으로 가기로 했다.

## 2. 지켜야 할 규칙은 CLAUDE.md에 적는다

세션이 바뀌어도 같은 기준으로 일하도록 규칙을 [CLAUDE.md](../CLAUDE.md)에 적어 두었다.

- 아키텍처 핵심 결정(ES와 pgvector 이중 저장, Flyway 스키마 관리, HNSW 등)은 "바꾸려면 반드시 사용자와 상의"로 묶었다.
- 실제 LLM을 호출하는 테스트가 기본 `test`에 섞여 있어서, 전체 테스트를 돌리다 의도치 않게 $0.00188이 과금된 적이 있다. 금액은 작아도 CI가 붙으면 커밋마다 과금된다. 그래서 `@Tag("manual")`로 분리하고 "기본 test는 항상 비용 0"을 규칙으로 추가했다 ([기록](https://github.com/juyoon0423/insight-stock/blob/main/docs/archive/progress-log.md?plain=1#L453), 커밋 `5ddcec7`).
- `docker compose down -v`처럼 데이터가 지워지는 명령은 쓰지 못하게 했고, `brew`나 `sudo` 같은 전역 변경은 실행 전에 확인받게 했다.

## 3. 결과는 재현과 측정으로 확인한다

검색 화면을 보다가 2위와 3위 카드 내용이 거의 같다는 걸 내가 발견했다 ([기록](https://github.com/juyoon0423/insight-stock/blob/main/docs/archive/progress-log.md?plain=1#L416)).
바로 고치지 않고 DB부터 조회했다. 전체 청크의 19.3%가 다른 청크와 내용이 완전히 같았고, 모두 일괄신고처럼 같은 내용을 여러 번 내는 공시 관행에서 나온 것이었다. 청킹 버그가 아니었다.
RRF 뒤에 중복을 걸러 내자 같은 질문의 답변 출처가 1건에서 3건으로 늘었고, 입력 토큰은 4,837개에서 3,558개로 줄었다.

측정 조건과 한계는 [검색 품질 평가](./search-quality-eval.md), [답변 품질 평가](./answer-quality-eval.md), [부하 테스트](./loadtest.md)에 따로 적어 두었다.
