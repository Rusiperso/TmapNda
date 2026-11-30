# 신규 설치자의 첫 사용 알림 -> 재억 비밀 디코방. 파이어베이스 firstUse/<id>를 읽어 아직 안 올린 것만 웹훅으로 1회 게시.
# 웹훅 주소는 같은 폴더 webhook.txt(저장소에 올리지 않음). 이미 올린 id는 posted.txt에 기록. 5분마다 돌리는 용도.
import json, os, sys, time, urllib.request
D = os.path.dirname(os.path.abspath(__file__))
KEY = "AIzaSyCimpio84X7DjtgSf3V5AiQDfLEzO4sMSM"; DB = "https://tmapnda-a46ae-default-rtdb.firebaseio.com"
hook = open(os.path.join(D, "webhook.txt"), encoding="utf-8").read().strip()
pf = os.path.join(D, "posted.txt"); posted = set(open(pf, encoding="utf-8").read().split()) if os.path.exists(pf) else set()
def call(url, data=None, method=None):
    r = urllib.request.Request(url, data=json.dumps(data).encode() if data is not None else None, method=method or ("POST" if data is not None else "GET"), headers={"Content-Type": "application/json", "User-Agent": "tnda-notify"})
    with urllib.request.urlopen(r, timeout=30) as x: b = x.read(); return json.loads(b) if b else None
tok = call(f"https://identitytoolkit.googleapis.com/v1/accounts:signUp?key={KEY}", {"returnSecureToken": True})["idToken"]
fu = call(f"{DB}/firstUse.json?auth={tok}") or {}
for i, v in sorted(fu.items(), key=lambda kv: kv[1].get("ts", 0)):
    if i in posted: continue
    t = time.strftime("%m/%d %H:%M", time.localtime(v.get("ts", 0) / 1000))
    msg = f"🆕 신규 사용 시작\n닉네임: {v.get('nickname','(미입력)')}\n기종: {v.get('model','?')}\n앱 버전: {v.get('appVersion','?')}\n처음 쓴 것: {v.get('how','?')}\n시각: {t}\n기기ID: {i}"
    try: call(hook, {"content": msg}, "POST")
    except Exception as e: print("게시 실패", i, e); continue
    posted.add(i); open(pf, "a", encoding="utf-8").write(i + "\n")
    print("게시", i)
