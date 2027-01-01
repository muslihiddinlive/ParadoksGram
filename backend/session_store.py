"""Foydalanuvchi sessiyalarini (shifrlangan holda) diskda saqlash.

Har bir yozuv: {"<user_id>": {"session": "<fernet-encrypted-string>",
                               "target_chat_id": <int>,
                               "token_hash": "<sha256 hex>"}}

api_token'ning o'zi hech qachon saqlanmaydi - faqat xeshi. Token egasi
(shu akkauntning QR-loginini tasdiqlagan ilova) so'rovlarda uni
"Authorization: Bearer <token>" sifatida yuboradi.
"""

import copy
import hashlib
import hmac
import json
import logging
import os
import threading
import time
from typing import Optional

from cryptography.fernet import Fernet

import config

log = logging.getLogger("session_store")

_lock = threading.Lock()
_fernet = Fernet(config.ENCRYPT_KEY.encode())


def hash_token(token: str) -> str:
    return hashlib.sha256(token.encode()).hexdigest()


def encrypt_text(text: str) -> str:
    return _fernet.encrypt(text.encode()).decode()


def decrypt_text(token: str) -> str:
    return _fernet.decrypt(token.encode()).decode()


# Baza rejimida: bir marta o'qiladi, keyin har bir o'zgarish bazaga yoziladi.
_db_cache: Optional[dict] = None


def _db_connect():
    import psycopg

    conn = psycopg.connect(config.DATABASE_URL, connect_timeout=10)
    conn.execute(
        "CREATE TABLE IF NOT EXISTS paradoks_state (key text PRIMARY KEY, value text NOT NULL)")
    return conn


def _db_load() -> dict:
    global _db_cache
    if _db_cache is None:
        # Xato bo'lsa ko'tariladi: bo'sh holat deb ustidan yozib yubormaymiz.
        with _db_connect() as conn:
            row = conn.execute(
                "SELECT value FROM paradoks_state WHERE key = 'sessions'").fetchone()
        _db_cache = json.loads(row[0]) if row else {}
    return copy.deepcopy(_db_cache)


def _db_save(data: dict) -> None:
    global _db_cache
    with _db_connect() as conn:
        conn.execute(
            "INSERT INTO paradoks_state (key, value) VALUES ('sessions', %s) "
            "ON CONFLICT (key) DO UPDATE SET value = EXCLUDED.value",
            (json.dumps(data),))
    _db_cache = copy.deepcopy(data)


def _load_raw() -> dict:
    if config.DATABASE_URL:
        return _db_load()
    if not os.path.exists(config.SESSIONS_FILE):
        return {}
    try:
        with open(config.SESSIONS_FILE, "r", encoding="utf-8") as f:
            data = json.load(f)
        if not isinstance(data, dict):
            raise ValueError("kutilgan format emas")
        return data
    except (ValueError, UnicodeDecodeError):
        # Buzilgan fayl server ko'tarilishiga to'sqinlik qilmasin, lekin
        # ustidan yozib yuborilmasin ham - chetga olib qo'yamiz.
        aside = "%s.corrupt-%d" % (config.SESSIONS_FILE, int(time.time()))
        os.replace(config.SESSIONS_FILE, aside)
        log.error("sessiyalar fayli buzilgan, %s ga olib qo'yildi", aside)
        return {}


def _save_raw(data: dict) -> None:
    if config.DATABASE_URL:
        _db_save(data)
        return
    os.makedirs(os.path.dirname(os.path.abspath(config.SESSIONS_FILE)), exist_ok=True)
    tmp_path = config.SESSIONS_FILE + ".tmp"
    fd = os.open(tmp_path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w", encoding="utf-8") as f:
        json.dump(data, f)
    os.replace(tmp_path, config.SESSIONS_FILE)


def list_user_keys() -> list:
    with _lock:
        return list(_load_raw().keys())


def save_session(user_key: str, session_string: str, target_chat_id: int, token_hash: str) -> None:
    with _lock:
        data = _load_raw()
        data[user_key] = {
            "session": _fernet.encrypt(session_string.encode()).decode(),
            "target_chat_id": target_chat_id,
            "token_hash": token_hash,
        }
        _save_raw(data)


def set_target(user_key: str, target_chat_id: int) -> None:
    with _lock:
        data = _load_raw()
        if user_key not in data:
            raise KeyError(user_key)
        data[user_key]["target_chat_id"] = target_chat_id
        _save_raw(data)


def get_entry(user_key: str) -> Optional[dict]:
    """{"session": <ochilgan satr>, "target_chat_id": int|None,
    "token_hash": str|None} yoki None."""
    with _lock:
        entry = _load_raw().get(user_key)
    if not entry:
        return None
    try:
        session_string = _fernet.decrypt(entry["session"].encode()).decode()
    except Exception:
        log.error("%s sessiyasini ochib bo'lmadi (SESSION_ENCRYPT_KEY o'zgarganmi?)", user_key)
        return None
    return {
        "session": session_string,
        "target_chat_id": entry.get("target_chat_id"),
        "token_hash": entry.get("token_hash"),
    }


def check_token(user_key: str, token: str) -> bool:
    with _lock:
        entry = _load_raw().get(user_key)
    stored = entry.get("token_hash") if entry else None
    if not stored or not token:
        return False
    return hmac.compare_digest(stored, hash_token(token))


def delete_session(user_key: str) -> None:
    with _lock:
        data = _load_raw()
        if data.pop(user_key, None) is not None:
            _save_raw(data)
