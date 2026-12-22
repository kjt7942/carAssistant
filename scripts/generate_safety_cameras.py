"""공공데이터포털 15028200 한글 키 JSON에서 단속카메라 asset을 생성한다."""

import argparse
import gzip
import json
from pathlib import Path


def camera_rows(rows):
    cameras = {}
    for row in rows:
        try:
            lat, lon = float(row["위도"]), float(row["경도"])
        except (KeyError, TypeError, ValueError):
            continue
        if not (32 <= lat <= 39 and 124 <= lon <= 133):
            continue
        coordinates = round(lat * 100_000), round(lon * 100_000)
        try:
            limit = int(row["제한속도"])
        except (KeyError, TypeError, ValueError):
            limit = 0
        limits = cameras.setdefault(coordinates, set())
        if 0 < limit <= 130:
            limits.add(limit)
    # 같은 좌표에 서로 다른 제한속도가 있으면 제한속도 안내를 생략한다.
    for (lat, lon), limits in sorted(cameras.items()):
        yield lat, lon, next(iter(limits)) if len(limits) == 1 else 0


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path)
    # Android 자산 병합은 .gz 확장자를 자동으로 풀어 이름도 바꾼다.
    parser.add_argument("--output", type=Path, default=Path(__file__).resolve().parents[1]
                        / "app/src/main/assets/safety-cameras.csv.gzip")
    args = parser.parse_args()
    rows = json.loads(args.source.read_text(encoding="utf-8-sig"))
    cameras = list(camera_rows(rows))
    if not cameras:
        parser.error("유효한 단속카메라 좌표가 없습니다.")
    # gzip 헤더에 파일명과 생성 시간을 넣지 않아 동일 원본을 재현할 수 있다.
    payload = "".join(f"{lat},{lon},{limit}\n" for lat, lon, limit in cameras)
    args.output.write_bytes(gzip.compress(payload.encode("ascii"), mtime=0))
    print(f"원본 {len(rows)}건 → 카메라 지점 {len(cameras)}곳")


if __name__ == "__main__":
    main()
