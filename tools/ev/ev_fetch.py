#!/usr/bin/env python3
"""전기차 충전기 데이터 만들기 (집 태블릿 Termux에서 실행).

한국환경공단 EvCharger API(getChargerInfo / getChargerStatus)를 받아서
0.2도 격자 파일(out/{ix}_{iy}.json)로 쪼개 만든다. 앱은 내 위치 주변 격자만 읽는다.

  python ev_fetch.py full   <state_dir> <out_dir>   # 전국 정보 전부 받기(하루 1~2번)
  python ev_fetch.py status <state_dir> <out_dir>   # 최근 10분 안에 바뀐 상태만 덧붙이기(10분마다)

키: 환경변수 EV_API_KEY (data.go.kr 일반 인증키 Encoding 값 그대로).
하루 호출 한도 1000건: full 약 54번 + status 약 2번 x 144회 = 약 350~400번.
"""
import gzip, json, math, os, sys, time, urllib.parse, urllib.request

BASE = "https://apis.data.go.kr/B552584/EvCharger/"
ROWS = 9999
TILE = 0.2  # 도


def key():
    k = os.environ["EV_API_KEY"].strip()
    return k if "%" in k else urllib.parse.quote(k, safe="")


def call(ep, retries=6, **p):
    q = "&".join(f"{a}={b}" for a, b in p.items())
    url = f"{BASE}{ep}?serviceKey={key()}&dataType=JSON&{q}"
    last = None
    for i in range(retries):
        try:
            return json.loads(urllib.request.urlopen(url, timeout=90).read().decode("utf-8"))
        except Exception as e:  # 504 시간 초과가 가끔 남 -> 다시 시도
            last = e
            time.sleep(3 + i * 2)
    raise RuntimeError(f"{ep} 실패: {last}")


def items(j):
    return (j.get("items") or {}).get("item", []) or []


def kw_of(s):
    try:
        return float(s)
    except Exception:
        return None


def state_path(d):
    return os.path.join(d, "stations.json.gz")


def full(state_dir):
    stations = {}
    page, total = 1, None
    while True:
        j = call("getChargerInfo", numOfRows=ROWS, pageNo=page)
        if total is None:
            total = j.get("totalCount", 0)
        its = items(j)
        for x in its:
            if x.get("delYn") == "Y":
                continue
            try:
                la, lo = float(x["lat"]), float(x["lng"])
            except Exception:
                continue
            if not (33 <= la <= 39 and 124 <= lo <= 132):
                continue
            sid = x["statId"]
            s = stations.get(sid)
            if s is None:
                s = stations[sid] = {"i": sid, "n": x.get("statNm", ""), "la": la, "lo": lo,
                                     "b": x.get("busiNm", ""), "u": x.get("useTime", ""), "c": {}}
            s["c"][x["chgerId"]] = [x.get("chgerType", ""), kw_of(x.get("output")), x.get("stat", "")]
        print(f"info page {page}: {len(its)} (total {total})", flush=True)
        if len(its) < ROWS or page * ROWS >= (total or 0):
            break
        page += 1
    os.makedirs(state_dir, exist_ok=True)
    with gzip.open(state_path(state_dir), "wt", encoding="utf-8") as f:
        json.dump({"updated": time.strftime("%Y-%m-%dT%H:%M:%S"), "stations": stations}, f, ensure_ascii=False)
    return stations


def status(state_dir):
    with gzip.open(state_path(state_dir), "rt", encoding="utf-8") as f:
        stations = json.load(f)["stations"]
    page, n, hit = 1, 0, 0
    while True:
        j = call("getChargerStatus", numOfRows=ROWS, pageNo=page, period=10)
        its = items(j)
        for x in its:
            n += 1
            s = stations.get(x.get("statId"))
            if s and x.get("chgerId") in s["c"]:
                s["c"][x["chgerId"]][2] = x.get("stat", "")
                hit += 1
        if len(its) < ROWS:
            break
        page += 1
    print(f"status: 받음 {n}건, 반영 {hit}건", flush=True)
    with gzip.open(state_path(state_dir), "wt", encoding="utf-8") as f:
        json.dump({"updated": time.strftime("%Y-%m-%dT%H:%M:%S"), "stations": stations}, f, ensure_ascii=False)
    return stations


def write_tiles(stations, out_dir):
    tiles = {}
    for s in stations.values():
        key_ = (math.floor(s["lo"] / TILE), math.floor(s["la"] / TILE))
        # 앱이 쓰기 쉬운 짧은 배열: [id, 이름, 위도, 경도, 운영기관, 이용시간, [[충전기id, 타입, kW, 상태], ...]]
        tiles.setdefault(key_, []).append(
            [s["i"], s["n"], s["la"], s["lo"], s["b"], s["u"],
             [[cid, v[0], v[1], v[2]] for cid, v in sorted(s["c"].items())]])
    os.makedirs(out_dir, exist_ok=True)
    for f in os.listdir(out_dir):
        if f.endswith(".json"):
            os.remove(os.path.join(out_dir, f))
    stamp = time.strftime("%Y-%m-%dT%H:%M:%S%z")
    for (ix, iy), arr in tiles.items():
        with open(os.path.join(out_dir, f"{ix}_{iy}.json"), "w", encoding="utf-8") as f:
            json.dump({"t": stamp, "s": arr}, f, ensure_ascii=False, separators=(",", ":"))
    with open(os.path.join(out_dir, "index.json"), "w", encoding="utf-8") as f:
        json.dump({"t": stamp, "tile": TILE, "tiles": [f"{a}_{b}" for a, b in sorted(tiles)]}, f, separators=(",", ":"))
    print(f"격자 {len(tiles)}개, 충전소 {len(stations)}곳", flush=True)


if __name__ == "__main__":
    mode, state_dir, out_dir = sys.argv[1:4]
    st = full(state_dir) if mode == "full" else status(state_dir)
    write_tiles(st, out_dir)
