#!/usr/bin/env python3
"""별도 개발 워커로 도로 축 누락 카메라의 24방향 구간 근거를 수집한다.

실행 전 oracle_tokyo의 project/osrm 개발 워커 실행 승인이 필요하다.
운영 API·Fleet API를 호출하지 않으며 결과는 Git 제외 local-replay 안에만 저장한다.
"""
import argparse
import collections
import json
import subprocess
import time
from pathlib import Path

from camera_road_context import segment, synthetic_trace

WORKER = ("ssh", "-T", "-o", "BatchMode=yes", "oracle_tokyo",
          "cd /home/ubuntu/project/osrm && sha256sum .data/south-korea.osrm.geometry && "
          "exec nice -n 15 .build/safety/match_worker .data/south-korea.osrm")


# 가까운 검증 레코드는 조사 대상을 좁히는 데만 쓰며 그 축을 누락 레코드에 복사하지 않는다.
def nearby_axis_gaps(cameras):
    known = collections.defaultdict(list)
    for camera in cameras:
        if camera.get("roadAxisDegrees") is not None and camera.get("direction") is None:
            known[camera.get("roadName")].append(camera)
    selected = []
    for camera in cameras:
        if camera.get("roadAxisDegrees") is not None or camera.get("direction") is not None or not camera.get("roadName"):
            continue
        if any(other["speedLimitKph"] == camera["speedLimitKph"] and other.get("section") == camera.get("section") and
               segment((camera["longitude"], camera["latitude"]), (other["longitude"], other["latitude"]))[0] <= 30
               for other in known[camera["roadName"]]):
            selected.append(camera)
    return selected


# 지도는 한 번만 적재하고 원본 응답·입력 레코드를 보관해 후처리에서 근거를 다시 검증한다.
def collect(cameras):
    output = {"sourceCameras": {camera["id"]: camera for camera in cameras}, "cameras": {}}
    with subprocess.Popen(WORKER, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                          stderr=subprocess.DEVNULL, text=True, bufsize=1) as process:
        try:
            fingerprint = process.stdout.readline().split()
            if not fingerprint or len(fingerprint[0]) != 64 or any(char not in "0123456789abcdef" for char in fingerprint[0]):
                raise RuntimeError("지도 지문 읽기 실패")
            output["mapGeometrySha256"] = fingerprint[0]
            if process.stdout.readline().strip() != "READY":
                raise RuntimeError("개발 워커 준비 실패")
            now = int(time.time())
            for index, camera in enumerate(cameras):
                observations = []
                for degree in range(0, 360, 15):
                    process.stdin.write(synthetic_trace(camera, degree, now))
                    process.stdin.flush()
                    response = process.stdout.readline()
                    if not response:
                        raise RuntimeError("개발 워커 조기 종료")
                    observations.append({"bearing": degree, "response": json.loads(response)})
                output["cameras"][camera["id"]] = observations
                if (index + 1) % 25 == 0 or index + 1 == len(cameras):
                    print(f"조사 {index + 1}/{len(cameras)}", flush=True)
        finally:
            process.stdin.close()
            process.stdout.close()
            status = process.wait(timeout=30)
        if status != 0:
            raise RuntimeError("개발 워커 비정상 종료")
    return output


# 원본과 공개 저장소에 관측 좌표를 덮어쓰지 않도록 출력 위치를 제한한다.
def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    private_directory = Path(__file__).resolve().parents[1] / "local-replay"
    if not args.output.resolve().is_relative_to(private_directory) or args.source.resolve() == args.output.resolve():
        parser.error("출력은 원본과 다른 local-replay 내부 경로여야 합니다")
    bundle = json.loads(args.source.read_text(encoding="utf-8"))
    output = collect(nearby_axis_gaps(bundle["cameras"]))
    args.output.write_text(json.dumps(output, ensure_ascii=False, separators=(",", ":")) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
