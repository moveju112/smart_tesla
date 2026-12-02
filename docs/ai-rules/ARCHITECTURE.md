# Architecture · 기존 수동 문서 안내

모듈맵·서비스·스토어·테스트 배치는 기존 수동 작성 [아키텍처 문서](../ARCHITECTURE.md)가 정본이다.
설계 원칙·계층·프로토콜 정답 벡터·폴링 전략은 루트 [ARCHITECTURE.md](../../ARCHITECTURE.md)를 함께 읽어라.
이 진입점은 수동 문서 내용을 복제하거나 덮어쓰지 않는다.

- `:tesla-ble`는 BLE 전송, `:app`은 domain/data/UI를 맡는다. `evidence: docs/ARCHITECTURE.md:6`.
- `app/src/main/java/com/wemade/teslamacro/di/AppContainer.kt`가 조립 지점이고 `StatePoller`가 연결 수명과 판정 흐름을 맡는다. `evidence: docs/ARCHITECTURE.md:13`; `evidence: docs/ARCHITECTURE.md:31`.
- `SettingsStore`·`SeatStore`는 DataStore, `RuleStore`는 JSON 파일이므로 스키마·동기화 가정을 섞지 마라. `evidence: docs/ARCHITECTURE.md:50`.
