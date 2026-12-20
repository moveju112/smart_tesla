# Smart Tesla

Phone-first Android app, also for in-car tablets. BLE controls climate/seats/locks/charging/macros; internet may supplement driving guidance. Modules: `:app` (UI/domain), `:tesla-ble` (transport).

## Core Rules

- In this repository, an approved feature/fix remains authorized through related user-reported failures, follow-up diagnosis, necessary reversible fixes, verification and the existing automatic release procedure. Logs, screenshots and test results continue that work; do not require fresh approval merely because a diagnostic patch was released. Ask only for a materially different objective/target, destructive or irreversible impact, or an operation outside existing permissions. Preserve all existing remote, data, device and Git safety boundaries.
- In this repository, a concrete user-reported malfunction (observed symptom, e.g. works on one device but fails on another) authorizes diagnosis, the smallest fix, verification and the automatic release procedure without separate approval. Ask first when the fix changes intended behavior/UX/product flow or requires choosing among materially different approaches. A pure question or discussion is not a malfunction report.

- NEVER put a user's real VIN in code, tests, docs, or logs. Dummy: `5YJS0000000000000`.
- App server source: local `/data/project/tesla/osrm` (GitHub `moveju112/osrm`); develop and commit there. Deployment: Oracle Tokyo, SSH alias `oracle_tokyo` (host `oracle-tokyo`, user `ubuntu`), deploy checkout `/home/ubuntu/project/osrm` (map data and libosrm build exist only there). Public API remains `https://gps-map.choondoggy.com`; do not infer the SSH host from this domain. `choondoggy` is the former server, not the deployment target. Standing authorization: read-only SSH inspection of this server/project needs no additional permission. For non-destructive file edits within the Tokyo `project/osrm` checkout, obtain explicit approval once per conversation session; after that, proceed with in-scope edits in that session without asking again. A new session needs new approval. This does not authorize changes outside `project/osrm`, Git operations, deployment, DB/data or service changes, or destructive actions; request separate permission for those.
- BLE: saved MAC + `autoConnect=true`; serialize with `requestLock`. NEVER alter reference vectors. VIN stored (isPaired) ≠ card-key enrolled (isEnrolled); [BLE rules](docs/ai-rules/BLE_RULES.md).
- New commands/conditions/triggers MUST use only 3 extension points; UI enumerates `Signal.entries`/`CommandCatalog.all`. [Steps](docs/tasks/ADD_COMMAND.md).
- ADB-backed features MUST branch on actual ADB availability and use an existing or suitable non-ADB fallback when unavailable. ADB-only capabilities may require ADB; show an actionable unavailable state instead of claiming success. Preserve authentication and other safeguards on both paths. After dispatch, an uncertain result must not trigger fallback that could duplicate the action. Verify available, unavailable, and relevant failure paths.
- UI: phone-first cool-neutral blue/gray rounded cards. One scrollable column; wide: `LocalPane`. Reuse `T/Space/Radius/Stroke/Motion`, `DraftMark/DraftToggle/DraftField`. Targets ≥48dp; size text via `WideFontScaleTest` + `InscribedSizeTest`. [Design](DESIGN.md), [coding](docs/ai-rules/CODING_RULES.md).
- UI copy: Keep routine caveats, calculation limits, sample counts, observation durations, and generic incomplete-record explanations out of the body. Use existing title help; no explanation-only settings tabs/cards. Show concise actionable errors. Align labels/values, hide unavailable secondary metrics, use readable durations, and normalize rounded negative zero. [Details](DESIGN.md).
- Action feedback MUST NOT add persistent text/rows/cards or shift the page layout. Use a brief Toast for simple results, a Snackbar when a follow-up action is useful, and an AlertDialog only for required confirmation/selection. Keep field validation beside its input and ongoing state in existing controls/status fields; never present request acceptance as verified execution. [Details](DESIGN.md).
- **CLI snapshot policy:** Global screenshot/image-delivery rules apply. Project specifics: `./gradlew test` stays non-rendering; use `-PallowSnapshots=true` only for necessary selected cases. Do not block release solely for omitted optional snapshots; resolve observed failures before release. New rendering tests: `*ScreenshotTest` or build exclusions.
- Approved code changes MUST auto-complete [release steps](docs/ai-rules/tasks/RELEASE_BUILD.md) after verification; stop for release exclusion, failed checks, real VIN/secrets, or unrelated changes. Standing authority: current tracked branch + matching tag + GitHub Release of `moveju112/smart_tesla` ONLY. Excludes force-push, merge/rebase, branch deletion, dependency upgrades, device installs/store distribution, DB/data/service changes, 이슈/PR edits.
- Keep build and delivery APKs only in this repository's `app/build/outputs/apk/` directories. NEVER create or copy APKs into the home directory or repository root; upload release assets from the build output path.
- Standing authorization: approved development and verification tasks may install/download required dependencies and local development/test tools, create/run disposable local Android emulators, install/run test APKs there, and temporarily change emulator debugging/network settings (including ADB ports), without repeat approval. Clean up task-created disposable state after verification. This does not authorize physical-device installs, store distribution, production/remote mutations, or unrelated dependency upgrades.
- User accepts APK-extractable road-matching token. NEVER block release or repeat that warning; user handles rate limits/rotation if needed. NEVER commit/log actual token.
- Physical-device logs: **설정 → 기기 → 진단 로그 → 공유**, NOT `adb`; [release steps](docs/ai-rules/tasks/RELEASE_BUILD.md).
- Until official launch, the app auto-uploads diagnostic logs (new lines every 30s, 7-day server retention). When the user reports a device problem without attached logs, read server logs first via read-only SSH: `oracle_tokyo` `cd ~/project/osrm && sudo -u mapmatch python3 -B bin/diag_logs.py [--device <prefix> --since <min> --grep <text>]` (no args = device list). Ask for **설정 → 기기 → 진단 로그 → 공유** only if server logs are missing or the upload toggle is off.
- Comments explain non-obvious decisions, constraints and side effects in Korean; self-explanatory functions need no summary. NEVER preemptively adopt Hilt/Room; [coding rules](docs/ai-rules/CODING_RULES.md).

## CI / GitHub Actions

- GitHub Actions CI를 사용하지 않는다.
- `.github/workflows/` 파일을 새로 만들거나 수정하지 않는다.
- `workflow_dispatch` 등 GitHub Actions를 직접 실행하지 않는다.
- 테스트·빌드를 위해 CI를 임시로 추가하지 않는다.
- 로컬에서 검증할 수 없으면 CI를 추가하지 않고 실행하지 못한 항목을 사용자에게 명시한다.
- 사용자가 GitHub Actions 사용을 명시적으로 요청한 경우에만 예외로 한다.

## Commands

```bash
./gradlew test                      # 비이미지 테스트 (렌더링 테스트 기본 제외)
./gradlew recordPaparazziDebug -PallowSnapshots=true # 필요한 UI 재현·진단·검증의 대표 사례만
./gradlew verifyPaparazziDebug -PallowSnapshots=true # 관측된 실패 수정·관련 변경 후 필요한 재검증만
./gradlew :app:assembleRelease      # 배포 APK → app/build/outputs/apk/release/app-arm64-v8a-release.apk
./gradlew :app:assembleDebug        # 개발용 APK → app/build/outputs/apk/debug/app-arm64-v8a-debug.apk
```

## Routing

| Trigger (situation/task) | File |
|---|---|
| Editing BLE connection/scan/enrollment/real-car behavior | [BLE rules](docs/ai-rules/BLE_RULES.md) |
| Debugging connection errors, `--`, or broken UI after tests pass | [Pitfalls entry](docs/ai-rules/PITFALLS.md) |
| Editing comments, UI tokens, ViewModel, DataStore | [Coding rules](docs/ai-rules/CODING_RULES.md) |
| Editing colors, type, spacing, components | [DESIGN.md](DESIGN.md) (design source) |
| Changing user flows or product intent | [PRODUCT.md](PRODUCT.md) |
| Mapping modules, tests, stores, builds | [Architecture entry](docs/ai-rules/ARCHITECTURE.md) |
| Revisiting architecture, extensions, polling, protocol vectors | [ARCHITECTURE.md](ARCHITECTURE.md) (root) |
| Adding a vehicle command | [docs/tasks/ADD_COMMAND.md](docs/tasks/ADD_COMMAND.md) |
| Building/publishing an arm64 APK | [Release steps](docs/ai-rules/tasks/RELEASE_BUILD.md) |
| Editing Fleet API commands/tokens | [docs/tasks/FLEET_CLIENT.md](docs/tasks/FLEET_CLIENT.md) |
| Editing Fleet queue/command contract | [docs/tasks/FLEET_QUEUE_PREP.md](docs/tasks/FLEET_QUEUE_PREP.md) |
| Editing offline camera alerts/road matching | [Offline safety](docs/ai-rules/tasks/OFFLINE_SAFETY.md) |
| Reproducing camera false/missed alerts without a real drive | [Drive replay](docs/ai-rules/tasks/DRIVE_REPLAY.md) |
| Diagnosing navigator → Tesla destination share (screen read, not-found) | [docs/tasks/TESLA_NAVIGATION_SHARE.md](docs/tasks/TESLA_NAVIGATION_SHARE.md) |

## File Layout

- `docs/ai-rules/` = generated rule entry points and playbooks. `docs/ARCHITECTURE.md`, `docs/PITFALLS.md`, and `docs/tasks/ADD_COMMAND.md`/Fleet tasks remain manual sources linked from those entries or this routing table. Root `ARCHITECTURE.md` = architecture source (design section obsolete); `DESIGN.md` = built-UI design source; `PRODUCT.md` = product source.
- Tests: `app/src/test/`, `tesla-ble/src/test/`; snapshot PNGs: `app/src/test/snapshots/images/`.

<!-- generated by rule-architect -->
