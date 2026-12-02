# 도로 구간 연결 개발 검증 — 2026-10-04

결과: **근거 추출 성공, 앱 적용 후보 검증 실패**.
Fleet API와 운영 HTTP API를 호출하지 않았다. 기존 운영 워커·서비스·배포는 변경하지 않았다.
앱은 이미 배포한 0.9.153 상태를 유지한다. 이번 조사로 실차 오탐률 개선을 주장하지 않는다.

## 확인한 근거

- `oracle_tokyo:/home/ubuntu/project/osrm/native/match_worker_safety.cpp`: 기존 워커의 별도 복사본에 OSRM `annotations_type=Nodes`를 추가했다. 빌드 결과는 `.build/safety/match_worker`다.
- `native/road_shape_safety.cpp`: 지정한 도로명의 way·node를 원본 PBF에서 읽는 별도 개발 워커다. 빌드 결과는 `.build/safety/road_shape_worker`다. 지도·운영 데이터에는 쓰지 않는다.
- 두 개발 워커는 일시 실행 후 종료했다. 남아 있는 `match_worker`는 기존 서비스의 `.build/install/bin/match_worker`다.
- 기존 축이 있는 동일 도로·속도·단속 종류의 레코드에서 30m 이내인 축 누락·방향 미상 레코드 168건을 조사했다. 주변 레코드의 축을 복사하지 않았다.
- 각 카메라에서 15도 간격 24개 가상 접근을 검사했다. 최소 3개 유효 접근의 도로 축이 합의하고, 모든 유효 접근의 마지막 OSM 노드 쌍이 같으며, 마지막 선분이 5m 이상인 66건을 찾았다.
- 66건 모두 지도 원본에서 인접 노드 쌍을 확인했고, 카메라와 해당 선분 사이 거리는 최대 17.7m였다. 노드 순서가 반대여도 같은 양방향 구간으로 보며 단속 방향은 추정하지 않았다.
- 조사한 실제 도로 기반 가상 주행의 11개 창에서 18개 서로 다른 구간을 관측했다. 차량의 현재 구간 ID와 앞 카메라 구간 ID가 같아야 한다는 조건은 사용하지 않는다. 한 도로에서도 구간 ID는 계속 바뀐다.

## 앱 재현에서 실패한 후보

66건의 축만 추가한 후보 번들을 실제 `SafeDriveGuide`에 넣었다.
12,012개 원자료의 순서·기존 필드는 유지했고 누락 축만 추가했다.

| 수원 `kwanggyo-outbound` | 0.9.153 기준 | 축 66건 보강 후보 |
|---|---:|---:|
| 오프라인 옆길 30km/h 음성 | 1회 | 1회 |
| 오프라인 옆길 경고음 | 13초 | 4초 |
| 매칭 사용 옆길 음성 | 0회 | 0회 |
| 본래 50km/h 음성 | 두 모드 각 1회 | 두 모드 각 1회 |

`3740000:J0505` 제외 기대값은 오프라인 모드에서 **FAIL**이다.
음성 오탐이 남아 앱 번들·기본 축 캐시는 보강 전으로 되돌렸다.
후보 번들·실패 보고서·오프라인 제외 기대값은 Git 제외 `local-replay`에 남겼다.
후보 전용 임시 Kotlin 검증은 제거했다. 앱 소스·테스트에는 이번 조사 변경이 남지 않는다.
검증 실패로 새 APK 빌드·버전 증가·Git 푸시·릴리스는 하지 않았다.

## 연결 선형을 이용할 때의 가능성과 누락 위험

동일 도로명 중 OSM 노드를 공유하는 선분만 카메라 구간부터 연결해 비교했다.
위 오탐 발생 시점의 차량은 그 선형에서 200.4~254.1m 떨어져 있었다.
축 각도의 60도 경계에서는 통과하던 후보를 공간적으로 구분할 근거가 있다.

하지만 유효 가상 접근의 매칭 점 858개 중 5개는 연결 선형과 50m 넘게 떨어져 있었다.
5개 모두 다른 도로에서 진입하기 전 첫 점이었고, 간격은 50.3~55.2m였다.
따라서 **단순 50m 즉시 제외를 앱에 적용하지 않았다**.
이 측정은 매칭 후 좌표를 사용한 근거 검사이며 GPS 원자료 기반 앱 필터의 회귀 검증이 아니다.

앱 판정으로 확장하려면 아래 검증이 필요하다.

- 카메라가 속한 연결 선형과 차량의 최근 이동을 함께 비교하고, 다른 도로에서 회전해 진입하는 양성 경로를 보존한다.
- 선형 누락·지도 버전 불일치·도로명 변경·불완전한 연결은 확정 제외 근거로 쓰지 않는다.
- 가까운 평행도로·고가/지하·분기점은 현재 GPS 오차와 노드 연결만으로 항상 구분할 수 없다.
- 66건의 부착 성공을 전국 카메라의 정답이나 전체 오탐률로 확대하지 않는다.
- 적용 후보가 생기면 기존 수원·전국 캐시 재현과 진입·곡선·매칭 공백의 양성/음성 쌍을 검사한다. 이번 축 후보 실패 후 전국 재현·전체 앱 테스트를 새로 실행하지 않았다.

## 재사용한 코드와 실행 확인

- `tools/camera_road_context.py:segment`, `synthetic_trace`, `matched_axis`, `consensus`: 거리·가상 입력·기존 유효 접근·축 합의 기준을 재사용했다.
- `tools/update_safety_cameras.py:comparable_road_name`: 도로명 비교를 재사용했다.
- `tools/probe_camera_road_links.py`: 별도 개발 워커의 24방향 원본 관측과 지도 지문을 저장한다. 원격 실행 승인은 별도로 필요하며 운영/Fleet API를 사용하지 않는다.
- `tools/refine_camera_road_axes.py`: 원자료가 관측 당시와 같을 때만 누락 축 후보를 만든다. 현재 결과는 **미채택 후보**이며 앱 번들에 바로 적용하면 안 된다.
- `tools/test_refine_camera_road_axes.py`: 9개 테스트 통과. 양방향 노드 순서, 평행 구간 상충, 잘못된 노드, 불완전·중복 접근, 신뢰도·도로명, 짧은 마지막 선분, 오래된 근거, 기존 필드 보존, 조사 대상 제한을 확인했다.
- 후보 앱 검사: `CameraIndexTest` 28개와 `RoadNameGuideTest` 10개는 통과했으나 `SafeDriveReplayTest`는 위 오프라인 제외 기대값에서 실패했다.

```bash
python3 -B -m unittest discover -s tools -p test_refine_camera_road_axes.py -v

# 기존 자료만 읽어 다시 생성하는 미채택 후보. 네트워크 호출 없음.
python3 -B tools/refine_camera_road_axes.py \
  --source local-replay/artifacts/safety_cameras.before_link_refinement.json \
  --evidence local-replay/artifacts/road_links_refinement.json \
  --output local-replay/artifacts/safety_cameras.link_refined.json \
  --axes local-replay/artifacts/road_link_axis_additions.json

# 연결 선형 근거 재검사. 개인 주행 자료를 읽으므로 스크립트도 비공개 캐시에 둔다.
python3 -B local-replay/artifacts/check_road_link_shapes.py

# 이미 실패를 확인한 오프라인 제외 기대값이 포함된다. 후보를 앱 파일에 덮어쓰지 않는다.
SAFETY_REPLAY_DIR="$PWD/local-replay" SAFETY_REPLAY_REQUIRE_MATCH=true \
SAFETY_REPLAY_DATASET="$PWD/local-replay/artifacts/safety_cameras.link_refined.json" \
./gradlew :app:testDebugUnitTest --tests '*SafeDriveReplayTest' --rerun --offline --no-build-cache
```

비공개 근거는 `local-replay/artifacts/road_links_refinement.json`, `road_link_shapes.jsonl`,
`road_link_shape_check.json`, `road_links_candidate_*`에 보관했다.
공개 저장소에는 주행 좌표·원본 관측·토큰을 넣지 않는다.
