import copy
import unittest

from refine_camera_road_axes import refined_axis, refinements
from probe_camera_road_links import nearby_axis_gaps


class RoadAxisRefinementTest(unittest.TestCase):
    # 실제 좌표 대신 가상 동서 도로에서 서로 다른 세 접근이 합의하는 관측을 만든다.
    def setUp(self):
        self.camera = {"id": "fixture", "latitude": 37.0, "longitude": 127.0,
                       "roadName": "가상로", "speedLimitKph": 30}
        self.observations = [{"bearing": bearing, "response": {"code": "NoMatch"}}
                             for bearing in range(0, 360, 15)]
        self.valid = {"code": "Ok", "tracepoints": [
            {"name": "가상로", "location": [127.0, 37.0]} for _ in range(3)],
            "matchings": [{"confidence": 0.95,
                "geometry": {"coordinates": [[126.9995, 37.0], [127.0, 37.0]]},
                "legs": [{"annotation": {"nodes": [101, 102]}}]}]}
        for index in (0, 1, 2):
            self.observations[index]["response"] = copy.deepcopy(self.valid)

    # 노드 순서가 반대여도 같은 양방향 구간의 도로 축은 보존한다.
    def test_matching_segment_accepts_both_node_orders(self):
        self.observations[1]["response"]["matchings"][0]["legs"][0]["annotation"]["nodes"] = [102, 101]
        self.assertEqual(90, refined_axis(self.camera, self.observations))

    # 같은 이름·축을 가진 평행도로라도 구간이 다르면 보강하지 않는다.
    def test_parallel_segment_conflict_is_rejected(self):
        self.observations[2]["response"]["matchings"][0]["legs"][0]["annotation"]["nodes"] = [201, 202]
        self.assertIsNone(refined_axis(self.camera, self.observations))

    # 구간을 확인하지 못한 유효 관측을 버려서 나머지만 합의시키면 안 된다.
    def test_missing_or_invalid_segment_is_rejected(self):
        for nodes in (None, [], [101], [101, 101], [True, 102], [101.0, 102], [101, 2 ** 53]):
            with self.subTest(nodes=nodes):
                observations = copy.deepcopy(self.observations)
                observations[2]["response"]["matchings"][0]["legs"][0]["annotation"]["nodes"] = nodes
                self.assertIsNone(refined_axis(self.camera, observations))

    # 근거가 두 개뿐이거나 같은 접근을 중복시킨 자료는 세 접근의 합의가 아니다.
    def test_incomplete_or_duplicate_observations_are_rejected(self):
        self.assertIsNone(refined_axis(self.camera, self.observations[:-1]))
        observations = copy.deepcopy(self.observations)
        observations[-1]["bearing"] = 0
        self.assertIsNone(refined_axis(self.camera, observations))
        self.observations[2]["response"] = {"code": "NoMatch"}
        self.assertIsNone(refined_axis(self.camera, self.observations))

    # 잘못된 신뢰도나 다른 도로명은 구간 ID가 같아도 근거로 세지 않는다.
    def test_confidence_and_road_name_are_required(self):
        observations = copy.deepcopy(self.observations)
        observations[2]["response"]["matchings"][0]["confidence"] = 1.01
        self.assertIsNone(refined_axis(self.camera, observations))
        self.camera["roadName"] = "다른길"
        self.assertIsNone(refined_axis(self.camera, self.observations))
        self.camera["roadName"] = ""
        self.assertIsNone(refined_axis(self.camera, self.observations))

    # 끝의 짧은 구간을 앞선 긴 구간의 축으로 잘못 설명하지 않는다.
    def test_short_terminal_segment_is_rejected(self):
        self.observations[2]["response"]["matchings"][0]["geometry"]["coordinates"] = [
            [126.9995, 37.0], [126.99999, 37.0], [127.0, 37.0]]
        self.assertIsNone(refined_axis(self.camera, self.observations))

    # 좌표나 도로명이 바뀐 원자료에는 과거 관측을 적용하지 않는다.
    def test_stale_evidence_is_rejected(self):
        evidence = {"sourceCameras": {"fixture": copy.deepcopy(self.camera)},
                    "cameras": {"fixture": self.observations}}
        self.camera["latitude"] += 0.00001
        with self.assertRaises(ValueError):
            refinements([self.camera], evidence)

    # 알려진 축·단속 방향을 덮어쓰지 않고 원본 레코드도 수정하지 않는다.
    def test_only_missing_context_is_returned(self):
        original = copy.deepcopy(self.camera)
        evidence = {"sourceCameras": {"fixture": original}, "cameras": {"fixture": self.observations}}
        self.assertEqual(90, refinements([self.camera], evidence)["fixture"]["roadAxisDegrees"])
        self.assertEqual(original, self.camera)
        for field in ("direction", "roadAxisDegrees"):
            camera = dict(self.camera, **{field: 0})
            self.assertEqual({}, refinements([camera], evidence))

    # 조사 대상은 인접한 같은 도로·종류·속도이며 방향 0도 역시 이미 알려진 방향이다.
    def test_probe_scope_keeps_known_direction_and_other_roads(self):
        anchor = dict(self.camera, id="anchor", roadAxisDegrees=90)
        north = dict(self.camera, id="north", direction=0)
        other = dict(self.camera, id="other", roadName="다른길")
        farther = dict(self.camera, id="far", latitude=37.001)
        faster = dict(self.camera, id="fast", speedLimitKph=50)
        self.assertEqual([self.camera], nearby_axis_gaps([anchor, self.camera, north, other, farther, faster]))


if __name__ == "__main__":
    unittest.main()
