#!/usr/bin/env python3
"""개발 워커의 24방향 관측에서 도로 구간과 축이 함께 일치할 때 누락된 축만 보강한다.

원본·관측·출력은 명시적으로 지정한다. 이 도구 자체는 서버나 Fleet API를 호출하지 않는다.
"""
import argparse
import json
from pathlib import Path

from camera_road_context import consensus, matched_axis, segment
from update_safety_cameras import comparable_road_name


# 가까운 평행도로의 축을 빌려 쓰지 않도록 모든 유효 관측이 같은 실제 구간에 붙어야 한다.
def refined_axis(camera, observations):
    if not comparable_road_name(camera.get("roadName")):
        return None
    bearings = [item.get("bearing") for item in observations]
    if len(bearings) != 24 or any(type(value) is not int for value in bearings) or set(bearings) != set(range(0, 360, 15)):
        return None
    axes, segments = [], set()
    for item in observations:
        result = item["response"]
        axis = matched_axis(camera, result)
        if axis is None:
            continue
        match = result["matchings"][0]
        coordinates = match["geometry"]["coordinates"]
        # 아주 짧은 마지막 선분은 앞선 긴 선분의 축과 다른 교차로 구간일 수 있다.
        if segment(coordinates[-2], coordinates[-1])[0] < 5:
            return None
        legs = match.get("legs")
        nodes = legs[-1].get("annotation", {}).get("nodes") if legs else None
        if not isinstance(nodes, list) or len(nodes) < 2:
            return None
        pair = nodes[-2:]
        if any(type(node) is not int or not 0 < node < 2 ** 53 for node in pair) or pair[0] == pair[1]:
            return None
        # 양방향 노드 순서는 같은 구간이다. 이 결과로 단속 방향을 새로 추정하지 않는다.
        segments.add(tuple(sorted(pair)))
        axes.append(axis)
    return consensus(axes) if len(segments) == 1 else None


# 관측 당시 원자료와 정확히 같은 레코드만 사용하고 기존 축·단속 방향은 보존한다.
def refinements(cameras, evidence):
    updates = {}
    for camera in cameras:
        if camera.get("roadAxisDegrees") is not None or camera.get("direction") is not None:
            continue
        observations = evidence["cameras"].get(camera["id"])
        if observations is None:
            continue
        if evidence["sourceCameras"].get(camera["id"]) != camera:
            raise ValueError("관측 이후 카메라 원자료 변경: 출력하지 않음")
        axis = refined_axis(camera, observations)
        if axis is not None:
            updates[camera["id"]] = {"latitude": camera["latitude"], "longitude": camera["longitude"],
                "roadName": camera["roadName"], "roadAxisDegrees": axis}
    return updates


# 재현용 입력을 덮어쓰지 않고 검증을 마친 결과만 번들과 재사용 가능한 축 자료로 저장한다.
def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source", type=Path, required=True)
    parser.add_argument("--evidence", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--axes", type=Path, required=True)
    args = parser.parse_args()
    paths = [args.source, args.evidence, args.output, args.axes]
    if len({path.resolve() for path in paths}) != len(paths):
        parser.error("입력·출력 경로는 모두 달라야 합니다")
    bundle = json.loads(args.source.read_text(encoding="utf-8"))
    evidence = json.loads(args.evidence.read_text(encoding="utf-8"))
    updates = refinements(bundle["cameras"], evidence)
    for camera in bundle["cameras"]:
        if camera["id"] in updates:
            camera["roadAxisDegrees"] = updates[camera["id"]]["roadAxisDegrees"]
    args.axes.write_text(json.dumps(updates, ensure_ascii=False, separators=(",", ":")) + "\n", encoding="utf-8")
    temporary = args.output.with_suffix(".json.tmp")
    temporary.write_text(json.dumps(bundle, ensure_ascii=False, separators=(",", ":")) + "\n", encoding="utf-8")
    temporary.replace(args.output)
    print(f"동일 도로 구간 검증 후 축 보강: {len(updates)}건")


if __name__ == "__main__":
    main()
