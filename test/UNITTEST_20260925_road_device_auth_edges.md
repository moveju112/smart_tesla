# 도로 매칭 기기 인증 이상 사용 단위 테스트

## 요약
로컬 단위 케이스 10개 통과, 실패 0개.
<!-- UNIT_COUNTS PASS=10 FAIL=0 SKIP=0 -->

## 대상
- `app/src/main/java/com/wemade/teslamacro/data/safety/RoadMatcher.kt:45` `match`, `:81` `sessionToken`, `:122` `post`, `:172` `parseRoadAccess`, `:184` `parseRoadMatch`.
- `app/src/main/java/com/wemade/teslamacro/data/safety/RoadDeviceIdentity.kt` `readCertificate`, `sign`, `saveCertificate`.
- 테스트: `app/src/test/java/com/wemade/teslamacro/data/safety/RoadDeviceIdentityTest.kt:28`, `:53`, `:86`, `:111`; `RoadMatcherTest.kt:9`, `:15`, `:25`.

## 케이스 표
| type | # | angle | input | expected | actual | verdict |
|---|---:|---|---|---|---|---|
| UNIT | 1 | happy path·side effects | 가입→세션→첫 매칭 401→자동 재갱신 | 가입 1회, 세션 2회, 도로 좌표 반환 | 호출 순서 일치, `(37.5001, 127.0001)` | PASS |
| UNIT | 2 | side effects | 동일 설치의 다음 매칭 | 캐시 토큰만 사용, 재가입·재갱신 없음 | `/v1/match`만 1회 추가 | PASS |
| UNIT | 3 | error path | 첫 매칭 429 | 도로 좌표 없음, 응답 코드 보존 | `road=null`, `code=429` | PASS |
| UNIT | 4 | error path | 다음 매칭 503→복구 200 | 인증서를 지우지 않고 나중에 복구 | `road=null`, `code=503` 뒤 도로 좌표 반환 | PASS |
| UNIT | 5 | boundary·side effects | 저장된 인증서가 401 | 인증서 제거·등록 1회·매칭 복구 | `/v1/session, /v1/devices, /v1/session, /v1/match` | PASS |
| UNIT | 6 | error path | Android Keystore 접근 실패 | 요청·GPS 전송 없음 | `RoadMatchResponse()` 및 요청 0회 | PASS |
| UNIT | 7 | happy path·ordering | 키·인증서 복원 후 서명 | 인증서 보존, 원본 키로 서명 검증 | 인증서 일치, ECDSA 검증 통과 | PASS |
| UNIT | 8 | boundary·empty | access 토큰 접두어·최대 1800초·문자열 만료 오류 | 유효한 1800만 허용 | 유효 `rm1.abc.def` 수락, 나머지 null | PASS |
| UNIT | 9 | ordering | matched 경로 경도·위도 마지막 좌표 | `(37.500306, 127.010015)` | `(37.500306, 127.010015)` | PASS |
| UNIT | 10 | error path | uncertain/failed/신뢰도 0.79/경로 999도/손상 JSON | 전부 오프라인 경로 | 모두 null | PASS |

## 실패 상세
없음.

## 미커버 위험
기기별 식별은 사람 신원 검증과 다르며 APK의 최초 등록 토큰 복제를 막지 못함.
구버전 앱의 직접 매칭 경로는 기기별 제한을 우회할 수 있음.
실차 GPS·운영 로그인·공개 인터넷 구간·성능 부하는 로컬 단위 테스트 범위 밖임.
서버 단위 테스트 22개는 별도의 원격 서버 코드 검증으로, 위 단위 케이스 집계에는 포함하지 않음.

## 환경
2026-09-25, OpenJDK 17.0.20, Gradle 오프라인 빌드.
집중 검사: `./gradlew :app:testDebugUnitTest --tests '*RoadDeviceIdentityTest' --tests '*RoadMatcherTest' --offline` 통과.
전체 검사 소유자: `./gradlew test --offline` 통과(비이미지, 디버그·릴리스 포함).
보조 STATIC: 관련 `git diff --check` 통과.
보조 BUILD: `./gradlew :app:assembleRelease --offline` 통과(R8 포함, APK는 배포하지 않음).
