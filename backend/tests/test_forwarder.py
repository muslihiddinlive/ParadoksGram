from types import SimpleNamespace

import pytest
from telethon import errors

import config
import copy_store
import edit_store
import forwarder
import session_store
from conftest import FakeClient, REAL_SLEEP, event, message, run, settle
from forwarder import SessionRevoked, TargetUnavailable, UserForwarder

TARGET = -1001234567890


def make(target=TARGET, user=111, **kw):
    c = FakeClient()
    c.me_id = user
    c.known = {target}
    for k, v in kw.items():
        setattr(c, k, v)
    return c, UserForwarder(str(user), "S", target, client=c)


def ent(offset, length=3):
    return SimpleNamespace(offset=offset, length=length, url=None, language=None)


def test_forwards_and_records_copy():
    async def go():
        c, fw = make()
        await fw.start()
        await fw._on_message(event(message(7, "salom")))
        await settle()
        assert len(c.forwarded) == 1 and c.forwarded[0][0] == ("peer", TARGET)
        assert copy_store.get_copy("111", 500, 7) == (TARGET, 9001)
        await fw.stop()
    run(go())


def test_text_messages_are_forwarded_too():
    async def go():
        c, fw = make()
        await fw.start()
        await fw._on_message(event(message(1, "faqat matn", media=None)))
        await settle()
        assert len(c.forwarded) == 1
        await fw.stop()
    run(go())


@pytest.mark.parametrize("msg,chat", [
    (message(noforwards=True), None),
    (message(media=SimpleNamespace(ttl_seconds=10)), None),
    (message(action=object()), None),
    (message(), SimpleNamespace(title="Yopiq", noforwards=True)),
])
def test_protected_and_service_messages_are_never_copied(msg, chat):
    async def go():
        c, fw = make()
        await fw.start()
        await fw._on_message(event(msg, chat=chat))
        await settle()
        assert c.forwarded == [] and c.sent == []
        assert copy_store.get_copy("111", 500, msg.id) is None
        await fw.stop()
    run(go())


def test_unknown_chat_info_means_no_copy():
    async def go():
        c, fw = make()
        await fw.start()

        async def broken():
            raise RuntimeError("no chat")
        ev = event(message())
        ev.get_chat = broken
        await fw._on_message(ev)
        await settle()
        assert c.forwarded == []
        await fw.stop()
    run(go())


def test_backup_chat_messages_and_own_copies_do_not_loop():
    async def go():
        c, fw = make()
        await fw.start()
        await fw._on_message(event(message(1), chat_id=TARGET))
        echo = message(2, fwd_from=SimpleNamespace(
            from_id=SimpleNamespace(peer_id=TARGET), saved_from_peer=None))
        await fw._on_message(event(echo, chat_id=-1009999999999))
        await settle()
        assert c.forwarded == []
        await fw.stop()
    run(go())


def test_edit_notice_variants_and_history():
    async def go():
        c, fw = make()
        await fw.start()
        await fw._on_message(event(message(1, "eski")))
        await fw._on_edit(event(message(1, "yangi")))           # matn
        await fw._on_edit(event(message(1, "yangi", [ent(0)])))  # faqat format
        await fw._on_edit(event(message(1, "yangi", [ent(0)])))  # o'zgarmadi
        await settle()
        texts = [t for _, t in c.sent]
        assert len(texts) == 2
        assert texts[0].startswith("✏️ Tahrirlangan xabar") and "eski" in texts[0] and "yangi" in texts[0]
        assert texts[1].startswith("✏️ Formatlash")
        assert [v["after"] for v in edit_store.get_edits("111", 500, 1)] == ["yangi", "yangi"]
        await fw.stop()
    run(go())


def test_media_replacement_is_noticed_and_copied():
    async def go():
        c, fw = make()
        await fw.start()
        photo = lambda i: SimpleNamespace(photo=SimpleNamespace(id=i), document=None)
        await fw._on_message(event(message(1, "sarlavha", media=photo(1))))
        await fw._on_edit(event(message(1, "sarlavha", media=photo(2))))
        await settle()
        assert c.sent and c.sent[0][1].startswith("🖼 Media")
        assert len(c.forwarded) == 2  # asl xabar + almashgan media
        await fw.stop()
    run(go())


def test_unknown_previous_state_or_no_change_is_silent():
    async def go():
        c, fw = make()
        await fw.start()
        await fw._on_edit(event(message(5, "birinchi marta ko'rildi")))
        await fw._on_message(event(message(6, "bir xil")))
        await fw._on_edit(event(message(6, "bir xil")))  # masalan faqat reaksiya
        await settle()
        assert c.sent == [] and edit_store.get_edits("111", 500, 5) is None
        await fw.stop()
    run(go())


def test_protected_edits_are_not_recorded():
    async def go():
        c, fw = make()
        await fw.start()
        await fw._on_message(event(message(1, "a")))
        await fw._on_edit(event(message(1, "b", noforwards=True)))
        await settle()
        assert c.sent == [] and edit_store.get_edits("111", 500, 1) is None
        await fw.stop()
    run(go())


def test_long_notice_is_clipped():
    async def go():
        c, fw = make()
        await fw.start()
        await fw._on_message(event(message(1, "a" * 4000)))
        await fw._on_edit(event(message(1, "b" * 4000)))
        await settle()
        assert len(c.sent[0][1]) < 4096
        await fw.stop()
    run(go())


def test_flood_wait_is_retried_without_loss():
    async def go():
        c, fw = make(forward_errors=[errors.FloodWaitError(1)])
        await fw.start()
        await fw._on_message(event(message(1)))
        await settle(80)
        assert len(c.forwarded) == 1 and fw.dropped == 0
        await fw.stop()
    run(go())


def test_forward_restricted_is_not_retried():
    async def go():
        c, fw = make(forward_errors=[errors.ChatForwardsRestrictedError()] * 5)
        await fw.start()
        await fw._on_message(event(message(1)))
        await settle()
        assert c.forwarded == [] and len(c.forward_errors) == 4  # bir marta urinildi
        await fw.stop()
    run(go())


def test_failed_sends_stop_after_limit_and_count_drop():
    async def go():
        c, fw = make(forward_errors=[RuntimeError("tarmoq")] * 10)
        await fw.start()
        await fw._on_message(event(message(1)))
        await REAL_SLEEP(0.3)
        assert fw.dropped == 1 and len(c.forward_errors) == 10 - config.MAX_SEND_ATTEMPTS
        c.forward_errors.clear()
        # navbat to'xtab qolmaydi: keyingi xabar yuboriladi
        await fw._on_message(event(message(2)))
        await REAL_SLEEP(0.1)
        assert len(c.forwarded) == 1
        await fw.stop()
    run(go())


def test_revoked_session_is_detected_from_send():
    async def go():
        c, fw = make(forward_errors=[errors.UnauthorizedError()])
        await fw.start()
        await fw._on_message(event(message(1)))
        await settle(60)
        assert fw.state == "revoked" and "bekor" in fw.last_error
        await fw.stop()
    run(go())


def test_revoked_session_is_detected_by_heartbeat():
    async def go():
        c, fw = make()
        await fw.start()
        c.status_error = errors.AuthKeyError()
        await settle(60)
        assert fw.state == "revoked"
        await fw.stop()
    run(go())


def test_heartbeat_reconnects_dropped_connection():
    async def go():
        c, fw = make()
        await fw.start()
        c.connected = False
        await settle(60)
        assert c.connected and fw.state == "connected"
        await fw.stop()
    run(go())


def test_start_rejects_foreign_or_dead_sessions():
    async def go():
        c, fw = make(user=999)
        c.me_id = 999
        fw.user_key = "111"
        with pytest.raises(SessionRevoked):
            await fw.start()
        c2, fw2 = make(authorized=False)
        with pytest.raises(SessionRevoked):
            await fw2.start()
    run(go())


def test_target_is_found_via_dialogs_after_restart():
    async def go():
        c, fw = make()
        c.known, c.dialog_known = set(), {TARGET}
        await fw.start()
        assert c.dialogs_loaded == 1
        await fw.stop()
        c2, fw2 = make()
        c2.known = set()
        with pytest.raises(TargetUnavailable):
            await fw2.start()
    run(go())


def test_saved_messages_target_is_supported():
    async def go():
        c, fw = make(target=111)
        c.known = set()
        await fw.start()
        await fw._on_message(event(message(1)))
        await settle()
        assert c.forwarded[0][0] == "me"
        await fw.stop()
    run(go())


def test_queue_overflow_is_counted(monkeypatch):
    async def go():
        monkeypatch.setattr(config, "MAX_QUEUE", 2)
        c, fw = make()
        for _ in range(3):
            fw._enqueue(lambda: None)
        assert fw.dropped == 1
    run(go())


def test_logout_failure_is_reported_not_hidden():
    async def go():
        c, fw = make()
        await fw.start()

        async def broken():
            raise RuntimeError("network")
        c.log_out = broken
        assert await fw.stop(revoke=True) is False
    run(go())


def test_client_shows_recognisable_name_and_no_markdown():
    c = forwarder.make_client("S")
    assert c.parse_mode is None
    assert "ParadoksGram" in c.kwargs["device_model"]


# ---- server qayta ishga tushganda ----

def test_restore_resumes_valid_sessions_and_skips_unowned(manager, clients):
    async def go():
        session_store.save_session("111", "S1", TARGET, session_store.hash_token("t"))
        session_store.save_session("222", "S2", TARGET, "")  # egasi tasdiqlanmagan eski yozuv
        c = FakeClient()
        c.me_id, c.known = 111, {TARGET}
        clients.append(c)
        await manager.restore_all()
        await settle(60)
        assert manager.status("111")["connected"] is True
        assert manager.status("222")["state"] == "disconnected"
        assert len(FakeClient.instances) == 1
        # eski yozuv o'chirilmagan (qaytarib bo'lmaydi), lekin ishlamaydi
        assert "222" in session_store.list_user_keys()
        await manager.shutdown()
    run(go())


def test_restore_with_missing_target_keeps_buffering(manager, clients):
    async def go():
        session_store.save_session("111", "S1", TARGET, session_store.hash_token("t"))
        c = FakeClient()
        c.me_id, c.known = 111, set()
        clients.append(c)
        await manager.restore_all()
        await settle(60)
        st = manager.status("111")
        assert st["connected"] is False and st["state"] == "target_unavailable"
        assert c.handlers  # handler'lar baribir ulangan
        c.known.add(TARGET)  # chat keyin paydo bo'ldi
        await REAL_SLEEP(0.3)
        assert manager.status("111")["connected"] is True
        await manager.shutdown()
    run(go())


def test_restore_marks_revoked_session(manager, clients):
    async def go():
        session_store.save_session("111", "S1", TARGET, session_store.hash_token("t"))
        c = FakeClient()
        c.me_id, c.known, c.authorized = 111, {TARGET}, False
        clients.append(c)
        await manager.restore_all()
        await settle(60)
        st = manager.status("111")
        assert st["state"] == "revoked" and st["connected"] is False
    run(go())


def test_restore_returns_immediately_even_if_telegram_is_down(manager, clients):
    async def go():
        session_store.save_session("111", "S1", TARGET, session_store.hash_token("t"))

        class Down(FakeClient):
            async def connect(self):
                raise ConnectionError("Telegram yetib bo'lmaydi")
        clients.append(Down())
        await manager.restore_all()   # bloklanmaydi, yiqilmaydi
        await settle(30)
        assert manager.status("111")["state"] == "reconnecting"
        await manager.shutdown()
    run(go())
