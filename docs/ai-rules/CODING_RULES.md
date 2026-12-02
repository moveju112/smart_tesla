# CODING RULES

## 주석

- **[MUST]** 주석은 한국어, "무엇"이 아니라 "왜" — 안 한 선택과 전환 조건까지 적는다
  - why: 코드가 못 담는 결정 근거를 남기는 게 이 프로젝트 주석의 존재 이유
  - ✅ `app/src/main/java/com/wemade/teslamacro/di/AppContainer.kt:20` "객체가 스무 개도 안 되는 규모라 DI 프레임워크를 쓰지 않는다. …그때 Hilt로 옮긴다"
  - ✅ `app/src/main/java/com/wemade/teslamacro/di/AppContainer.kt:72` "이걸 안 하면 시뮬레이터가 가짜로 '연결 성공'을 돌려줘 등록이 그냥 통과해버린다"
- **[PREFER]** 비자명한 의도·제약·부작용에 한국어 주석(또는 KDoc)을 단다. 자명한 함수 설명은 생략하고 단계 순서가 중요할 때만 흐름 주석을 쓴다
  - why: 코드가 이미 설명하는 동작을 반복하지 않고 필요한 결정 근거를 남긴다
  - ✅ `app/src/main/java/com/wemade/teslamacro/data/settings/SettingsStore.kt`의 메서드 설명 주석

## UI / 디자인

- **[NEVER]** 그라데이션·글로우를 쓰지 않는다. 휴대폰 우선 블루/그레이·쿨 뉴트럴·둥근 카드가 현행 방향(DESIGN.md)
  - why: 사용자가 "AI가 짠 것 같다"며 다크+그라데이션 시안을 두 번 리젝함 (0.4.x에서 전면 교체)
  - ✅ `app/src/main/java/com/wemade/teslamacro/ui/theme/Color.kt`의 쿨 뉴트럴 색상
  - ❌ 루트 `ARCHITECTURE.md`의 디자인 절(#3E6AE1 등) — 구버전 서술, 코드가 정본
- **화면 모드는 저장된 `ThemeMode`를 따른다**. `AUTO`는 시계 기준 낮/밤 자동 전환, `LIGHT`·`DARK`는 수동 고정이다
  - why: 사용자가 밝기를 선택할 수 있게 하되 기본 `AUTO`는 기존 07~19시 전환을 유지한다. 앱 화면은 저장된 모드를 `TeslaMacroTheme(mode = …)`에 전달하고 시스템 다크를 별도로 읽지 않는다 (`Theme.kt` `DAY_START_HOUR`/`DAY_END_HOUR`)
  - 순검정 금지 — 차콜 배경(`#15171B`). 야간 눈부심·잔상 때문
  - 색은 `T.Ink`처럼 꺼내되 **@Composable 안에서만** 된다. 상태 클래스·enum 등 밖에서는 `ColorRole`을 쓴다
- **제어 화면의 색 규칙**: 정상은 `T.Ok`, 선택·주요 동작은 `T.Electric`. `TileTone.Cool/Warm` = 차가 실제로 일하는 중, `TileTone.Alert` = 사람이 봐야 함(면 전체가 물듦)
  - why: 색이 곧 "이걸 봐라"라는 신호다. 정상·선택 상태는 절제된 강조를 쓰고 경보와 구별한다
  - 반복 애니메이션은 `BreathingBar` 하나뿐 — 움직임 자체가 "작동 중"의 뜻이라 다른 데 쓰면 의미가 흐려진다
- 스냅샷 테스트는 `TeslaMacroTheme(dark = …)`로 낮/밤을 **못 박는다**. 자동 판정에 맡기면 실행 시각에 따라 결과가 바뀐다
  - ✅ `app/src/main/java/com/wemade/teslamacro/ui/theme/Color.kt:20` `Void = 0xFFF5F6F8` (쿨 뉴트럴) + 흰 카드
- **[MUST]** 색·간격·반경·모션은 토큰(`T.*`, `Space`, `Radius`, `Motion`)만 경유한다. raw dp/hex 금지
  - why: 화면마다 값이 갈라지면 리디자인이 전수 수정이 됨
  - ✅ `app/src/main/java/com/wemade/teslamacro/ui/theme/Theme.kt:12` "화면에서 raw dp를 쓰지 말고 여기서 꺼내 쓴다"
- **[MUST]** 화면 폭 분기는 루트에서 1회 잰 `LocalPane`으로만. 화면에서 재측정 금지
  - why: 화면마다 임계 폭이 달라지지 않도록 동일한 분기 기준을 공유한다.
  - ✅ `MainActivity.kt:84` `CompositionLocalProvider(LocalPane provides Pane.of(maxWidth))`
- **[PREFER]** 화면 전용 컴포저블은 같은 파일의 `private fun`, 공용은 `app/src/main/java/com/wemade/teslamacro/ui/component/`로. T- 접두사는 Material 대체 프리미티브(TButton, TCard)에만
  - why: 화면 전용 구현을 공용 컴포넌트와 분리해 영향 범위를 제한한다.
  - ✅ `app/src/main/java/com/wemade/teslamacro/ui/component/Primitives.kt:70`
- **[MUST]** `animate*AsState`에는 label을 붙인다
  - why: 애니메이션 진단에서 각 전환의 의미를 식별할 수 있어야 한다.
  - ✅ `app/src/main/java/com/wemade/teslamacro/ui/component/ClimateControls.kt:104` `label = "levelBackground"`

## ViewModel / 상태

- **[MUST]** 파생 상태는 `combine(...).stateIn(viewModelScope, WhileSubscribed(5_000), initialState())`, 소유 상태는 `MutableStateFlow` + `_uiState.update { it.copy(...) }`
  - why: 공유 상태와 직접 갱신하는 상태의 수명·갱신 경로를 구분한다.
  - ✅ 파생: `app/src/main/java/com/wemade/teslamacro/feature/dashboard/DashboardViewModel.kt:83` / 소유: `app/src/main/java/com/wemade/teslamacro/feature/pairing/PairingViewModel.kt:16`
- **[MUST]** combine 인자가 5개를 넘으면 부수 상태를 private data class로 묶어 중첩 combine한다
  - why: Kotlin combine은 5-arg까지만 타입 안전 오버로드 제공
  - ✅ `app/src/main/java/com/wemade/teslamacro/feature/dashboard/DashboardViewModel.kt:62` `private data class Aux(pending, error, voice, seats)`
- **[PREFER]** UiState data class는 ViewModel이 아니라 Screen 파일 하단에 선언
  - why: 화면별 상태 계약을 해당 화면에서 바로 확인할 수 있다.
  - ✅ `app/src/main/java/com/wemade/teslamacro/feature/dashboard/DashboardScreen.kt:499`
- **[MUST]** VM 생성자는 `(private val container: AppContainer)` 하나. 새 VM은 `app/src/main/java/com/wemade/teslamacro/ui/ViewModelFactory.kt`의 when에 등록
  - why: 수동 DI라 등록을 빼먹으면 런타임 error()
  - ✅ `app/src/main/java/com/wemade/teslamacro/ui/ViewModelFactory.kt`의 등록 분기

## 데이터 / 에러

- **[MUST]** 새 DataStore는 파일 최상단 `private val Context.xxxDataStore by preferencesDataStore("고유이름")`, 키는 companion에 `Key*`(PascalCase)/snake_case 문자열, 노출은 `Flow` + map 안 elvis 기본값
  - why: 키 충돌과 미설정값의 동작 변화를 막는다.
  - ✅ `app/src/main/java/com/wemade/teslamacro/data/settings/SeatStore.kt:17`
- **[MUST]** 필수 상태·인증·저장·차량 제어 실패를 정상적인 값 없음이나 성공으로 숨기지 않는다. 선택적 조회의 best-effort 경계에서만 진단 기록과 명시적 fallback을 사용하고, 코루틴 취소는 다시 전파한다
  - why: 흐름 격리와 오류 은폐는 다르다. 불확실한 차량 동작은 성공 처리하거나 자동 재시도하지 않는다
  - ✅ `app/src/main/java/com/wemade/teslamacro/data/macro/RuleStore.kt`의 읽기 경계를 변경할 때 정상·누락·손상·취소를 구분하는 검증을 둔다
- **[MUST]** 실차 관련 진단은 `android.util.Log`가 아니라 `DiagLog.add("한국어 서사")` — 사용자가 화면에서 복사해 전달하는 채널이다
  - why: 실차 문제는 개발자가 현장에 없을 때 터진다 (`tesla-ble/src/main/java/com/wemade/teslable/DiagLog.kt:11`)
  - ✅ `app/src/main/java/com/wemade/teslamacro/service/MacroService.kt`의 `DiagLog.add` 호출
- **[NEVER]** 프레임워크를 선제 도입하지 않는다 (Hilt/Room/WindowSizeClass 전부 의도적 미채택, 전환 조건은 주석에)
  - why: 현재 화면·저장소 규모에 불필요한 의존성·초기화 비용을 늘리지 않는다.
  - ✅ `app/src/main/java/com/wemade/teslamacro/ui/layout/WindowSize.kt:9` "기준이 두 개뿐이라 의존성을 늘릴 이유가 없다"
