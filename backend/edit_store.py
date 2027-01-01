"""Har bir foydalanuvchi uchun "xabar tahrirlari tarixi"ni serverda saqlaydi.

Nega kerak: forwarder.py har bir tahrirlashni backup chatga xabarnoma
sifatida yuborgandan tashqari, shu yerda ham (chat_id, msg_id) bo'yicha
eski/yangi matn versiyalarini saqlaydi. Shunga ko'ra klient (Android yoki
Windows) biror xabarni ochganda - hatto bu tahrirlash o'sha qurilma
o'chiq paytida sodir bo'lgan bo'lsa ham - "GET /sessions/{user_key}/edits"
orqali so'rab, "bu xabar tahrirlangan ekan, eski matni mana bu" deb
ko'rsata oladi. Bu akkauntga bog'liq (serverdagi doimiy sessiya orqali),
qurilmaga emas - shuning uchun Windows'da ulangan akkaunt Android'da ham
(agar Android ham shu API'ni so'rasa) bir xil tarixni ko'radi.

Format (edits.json): {
  "<user_key>": {
      "<chat_id>:<msg_id>": [
          {"ts": <unix_time>, "before": <str>, "after": <str>},
          ...
      ],
      ...
  },
  ...
}

Render'ning bepul tarifida disk doimiy emas (sessions.json va copies.json
uchun ham xuddi shunday) - bu fayl ham redeploy paytida o'chib ketishi
mumkin. Hozircha shu cheklov bilan qabul qilingan.
"""

import asyncio
import json
import logging
import os
import threading
import time
from typing import List, Optional

import config
import session_store

_lock = threading.Lock()
log = logging.getLogger("edit_store")


def _load_raw() -> dict:
    if not os.path.exists(config.EDITS_FILE):
        return {}
    try:
        with open(config.EDITS_FILE, "r", encoding="utf-8") as f:
            return json.load(f)
    except (json.JSONDecodeError, OSError):
        return {}


def _save_raw(data: dict) -> None:
    os.makedirs(os.path.dirname(os.path.abspath(config.EDITS_FILE)), exist_ok=True)
    tmp_path = config.EDITS_FILE + ".tmp"
    with open(tmp_path, "w", encoding="utf-8") as f:
        json.dump(data, f)
    os.replace(tmp_path, config.EDITS_FILE)


def _key(chat_id: int, msg_id: int) -> str:
    return f"{chat_id}:{msg_id}"


def record_edit(
    user_key: str,
    chat_id: int,
    msg_id: int,
    before: str,
    after: str,
    entities: Optional[List[dict]] = None,
) -> None:
    with _lock:
        data = _load_raw()
        user_map = data.get(user_key, {})
        key = _key(chat_id, msg_id)
        versions = user_map.get(key, [])
        # Matnlar diskda ochiq turmasin - sessiyalar bilan bir kalitda shifrlanadi.
        payload = {"before": before, "after": after}
        # "after" matnining formatlashi ham saqlanadi (bold, link va h.k.).
        if entities:
            payload["entities"] = entities
        entry = {
            "ts": int(time.time()),
            "data": session_store.encrypt_text(json.dumps(payload)),
        }
        versions.append(entry)
        # Bitta xabar uchun tarix cheksiz o'sib ketmasin.
        if len(versions) > config.MAX_EDITS_PER_MESSAGE:
            versions = versions[-config.MAX_EDITS_PER_MESSAGE:]
        user_map[key] = versions

        # Foydalanuvchi bo'yicha umumiy yozuvlar soni ham cheklangan -
        # eng kam ishlatilgan (eng eski oxirgi tahrir) xabarlarni tashlaymiz.
        if len(user_map) > config.MAX_EDITED_MESSAGES_PER_USER:
            oldest_first = sorted(
                user_map.items(),
                key=lambda kv: kv[1][-1].get("ts", 0) if kv[1] else 0,
            )
            overflow = len(user_map) - config.MAX_EDITED_MESSAGES_PER_USER
            for k, _ in oldest_first[:overflow]:
                user_map.pop(k, None)

        data[user_key] = user_map
        _save_raw(data)


async def record_edit_async(
    user_key: str,
    chat_id: int,
    msg_id: int,
    before: str,
    after: str,
    entities: Optional[List[dict]] = None,
) -> None:
    # BUG FIX (#9): record_edit() disk I/O'ni (ochish/o'qish/yozish,
    # os.replace) threading.Lock ostida, lekin SINXRON bajaradi. Bu
    # to'g'ridan-to'g'ri async handler ichidan (forwarder.py) chaqirilsa,
    # bitta process'dagi BARCHA foydalanuvchilar uchun umumiy asyncio
    # event loop shu disk I/O davomida bloklanadi - ko'p foydalanuvchi bir
    # vaqtda tahrirlashsa, HAMMA uchun kechikish yuzaga keladi. Executor'da
    # ishga tushirib, event loop'ni bo'shatib qo'yamiz.
    loop = asyncio.get_running_loop()
    await loop.run_in_executor(
        None, record_edit, user_key, chat_id, msg_id, before, after, entities
    )


def _open(entry: dict) -> Optional[dict]:
    if "data" not in entry:
        return entry  # shifrlashdan oldingi yozuv
    try:
        payload = json.loads(session_store.decrypt_text(entry["data"]))
    except Exception:
        log.error("tahrir yozuvini ochib bo'lmadi (SESSION_ENCRYPT_KEY o'zgarganmi?)")
        return None
    return {"ts": entry["ts"], **payload}


def get_edits(user_key: str, chat_id: int, msg_id: int) -> Optional[List[dict]]:
    with _lock:
        data = _load_raw()
        versions = data.get(user_key, {}).get(_key(chat_id, msg_id), [])
    opened = [v for v in map(_open, versions) if v is not None]
    return opened or None


def delete_user(user_key: str) -> None:
    with _lock:
        data = _load_raw()
        data.pop(user_key, None)
        _save_raw(data)
