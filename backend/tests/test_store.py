import json
import os

import config
import session_store


def test_token_check_and_delete():
    token = "tok-abc"
    session_store.save_session("111", "S", -100, session_store.hash_token(token))
    assert session_store.check_token("111", token)
    assert not session_store.check_token("111", "tok-abd")
    assert not session_store.check_token("111", "")
    assert not session_store.check_token("222", token)
    session_store.delete_session("111")
    assert not session_store.check_token("111", token)


def test_token_and_session_not_stored_in_plaintext():
    session_store.save_session("111", "SECRET-SESSION", -100, session_store.hash_token("TOKEN-X"))
    raw = open(config.SESSIONS_FILE, encoding="utf-8").read()
    assert "SECRET-SESSION" not in raw and "TOKEN-X" not in raw
    entry = session_store.get_entry("111")
    assert entry["session"] == "SECRET-SESSION" and entry["target_chat_id"] == -100


def test_empty_hash_never_matches():
    session_store.save_session("111", "S", -100, "")
    assert not session_store.check_token("111", "")
    assert not session_store.check_token("111", "anything")


def test_corrupt_file_is_moved_aside_not_overwritten():
    os.makedirs(os.path.dirname(config.SESSIONS_FILE), exist_ok=True)
    with open(config.SESSIONS_FILE, "w") as f:
        f.write("{buzilgan")
    assert session_store.list_user_keys() == []
    leftovers = os.listdir(os.path.dirname(config.SESSIONS_FILE))
    assert any(".corrupt-" in name for name in leftovers)
    session_store.save_session("111", "S", -1, "h")
    assert json.load(open(config.SESSIONS_FILE))["111"]["target_chat_id"] == -1


def test_unreadable_session_returns_none(monkeypatch):
    session_store.save_session("111", "S", -1, "h")
    data = json.load(open(config.SESSIONS_FILE))
    data["111"]["session"] = "not-fernet"
    json.dump(data, open(config.SESSIONS_FILE, "w"))
    assert session_store.get_entry("111") is None
