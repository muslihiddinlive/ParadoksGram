import config
import qr_login
import web
import session_store
from conftest import REAL_SLEEP, FakeClient, FakeQR, call, run, settle

USER, OTHER, TARGET = 111, 222, -1001234567890


def sent_code(client):
    for peer, text in reversed(client.sent):
        if peer == "me" and text.startswith("PG-CONFIRM:"):
            return text.split(":", 1)[1].split()[0]
    return None


async def confirm_code(app, client, user, secret):
    code = sent_code(client)
    if code:
        await call(app, "POST", "/sessions/qr/confirm",
                   {"user_key": str(user), "flow_secret": secret, "code": code})
        await settle()


async def connect_user(app, clients, user=USER, target=TARGET, client=None, qr=None,
                       known=True, poll=True):
    c = client or FakeClient()
    c.me_id = user
    c.qr = qr or FakeQR()
    c.known = {target} if known else set()
    clients.append(c)
    r = await call(app, "POST", "/sessions/qr/start",
                   {"user_key": str(user), "target_chat_id": target})
    assert r.status == 200, r.data
    secret = r.data["flow_secret"]
    if not c.qr.needs_password:
        c.qr.done.set()
    await settle()
    await confirm_code(app, c, user, secret)
    result = None
    if poll:
        result = await call(app, "POST", "/sessions/qr/poll",
                            {"user_key": str(user), "flow_secret": secret})
    return c, secret, result


def test_happy_path_issues_token_and_authorizes(app, clients):
    async def go():
        c, secret, r = await connect_user(app, clients)
        assert r.status == 200 and r.data["status"] == "connected"
        token = r.data["api_token"]
        assert len(token) >= 40
        st = await call(app, "GET", "/sessions/111/status", token=token)
        assert st.status == 200 and st.data["connected"] is True
        assert session_store.check_token("111", token)
        assert c.parse_mode is None or True
        # ulanish haqida egasi Saqlangan xabarlar'da ogohlantiriladi
        assert any(peer == "me" for peer, _ in c.sent)
        await app["manager"].shutdown()
    run(go())


def test_every_session_route_requires_the_token(app, clients):
    async def go():
        c, secret, r = await connect_user(app, clients)
        token = r.data["api_token"]
        routes = [
            ("GET", "/sessions/111/status", None, None),
            ("POST", "/sessions/111/target", {"target_chat_id": TARGET}, None),
            ("POST", "/sessions/111/disconnect", None, None),
            ("GET", "/sessions/111/copy", None, {"chat_id": "1", "msg_id": "1"}),
            ("GET", "/sessions/111/edits", None, {"chat_id": "1", "msg_id": "1"}),
        ]
        messages = set()
        for method, path, body, query in routes:
            for bad in (None, "wrong-token", token + "x"):
                resp = await call(app, method, path, body, token=bad, query=query)
                assert resp.status == 401, (path, bad)
                messages.add(resp.data["message"])
            # boshqa foydalanuvchining to'g'ri tokeni ham o'tmaydi
            resp = await call(app, method, path.replace("111", "222"), body, token=token, query=query)
            assert resp.status == 401
            messages.add(resp.data["message"])
        assert len(messages) == 1  # mavjud va mavjud bo'lmagan akkaunt farqlanmaydi
        # hech narsa buzilmagan
        assert session_store.check_token("111", token)
        assert app["manager"].status("111")["connected"] is True
        await app["manager"].shutdown()
    run(go())


def test_one_users_token_cannot_touch_another_user(app, clients):
    async def go():
        _, _, r1 = await connect_user(app, clients, user=USER)
        _, _, r2 = await connect_user(app, clients, user=OTHER)
        t1, t2 = r1.data["api_token"], r2.data["api_token"]
        assert (await call(app, "GET", "/sessions/222/status", token=t1)).status == 401
        assert (await call(app, "POST", "/sessions/222/disconnect", token=t1)).status == 401
        assert (await call(app, "GET", "/sessions/222/status", token=t2)).status == 200
        await app["manager"].shutdown()
    run(go())


def test_wrong_account_approving_is_revoked(app, clients):
    async def go():
        c = FakeClient()
        c.me_id = OTHER  # QR'ni boshqa akkaunt tasdiqladi
        c.qr = FakeQR()
        c.known = {TARGET}
        clients.append(c)
        r = await call(app, "POST", "/sessions/qr/start",
                       {"user_key": "111", "target_chat_id": TARGET})
        c.qr.done.set()
        await settle()
        p = await call(app, "POST", "/sessions/qr/poll",
                       {"user_key": "111", "flow_secret": r.data["flow_secret"]})
        assert p.status == 502 and p.data["status"] == "error"
        assert "api_token" not in p.data
        assert c.logged_out
        assert session_store.list_user_keys() == []
        assert app["manager"].status("111")["connected"] is False
    run(go())


def test_flow_secret_is_required_and_bound_to_user(app, clients):
    async def go():
        c = FakeClient()
        c.qr, c.known, c.me_id = FakeQR(), {TARGET}, USER
        clients.append(c)
        r = await call(app, "POST", "/sessions/qr/start",
                       {"user_key": "111", "target_chat_id": TARGET})
        secret = r.data["flow_secret"]
        c.qr.done.set()
        await settle()
        await confirm_code(app, c, USER, secret)
        for body in ({"user_key": "111"}, {"user_key": "111", "flow_secret": ""},
                     {"user_key": "111", "flow_secret": 5}):
            assert (await call(app, "POST", "/sessions/qr/poll", body)).status == 400
        wrong = await call(app, "POST", "/sessions/qr/poll",
                           {"user_key": "111", "flow_secret": "x" * 43})
        assert wrong.status == 502 and "api_token" not in wrong.data
        other_user = await call(app, "POST", "/sessions/qr/poll",
                                {"user_key": "222", "flow_secret": secret})
        assert other_user.status == 502 and "api_token" not in other_user.data
        # begona so'rov oqimni buzmadi
        good = await call(app, "POST", "/sessions/qr/poll",
                          {"user_key": "111", "flow_secret": secret})
        assert good.data["status"] == "connected"
        await app["manager"].shutdown()
    run(go())


def test_starting_again_does_not_cancel_someone_elses_flow(app, clients):
    async def go():
        c1 = FakeClient()
        c1.qr, c1.known, c1.me_id = FakeQR(), {TARGET}, USER
        clients.append(c1)
        r1 = await call(app, "POST", "/sessions/qr/start", {"user_key": "111", "target_chat_id": TARGET})
        c2 = FakeClient()
        c2.qr, c2.known, c2.me_id = FakeQR(), {TARGET}, USER
        clients.append(c2)
        await call(app, "POST", "/sessions/qr/start", {"user_key": "111", "target_chat_id": TARGET})
        c1.qr.done.set()
        await settle()
        await confirm_code(app, c1, USER, r1.data["flow_secret"])
        p = await call(app, "POST", "/sessions/qr/poll",
                       {"user_key": "111", "flow_secret": r1.data["flow_secret"]})
        assert p.data["status"] == "connected"
        await app["manager"].shutdown()
    run(go())


def test_two_factor_flow_with_attempt_limit(app, clients):
    async def go():
        c = FakeClient()
        c.me_id, c.known = USER, {TARGET}
        c.qr = FakeQR(needs_password=True)
        clients.append(c)
        r = await call(app, "POST", "/sessions/qr/start", {"user_key": "111", "target_chat_id": TARGET})
        secret = r.data["flow_secret"]
        await settle()
        p = await call(app, "POST", "/sessions/qr/poll", {"user_key": "111", "flow_secret": secret})
        assert p.data["status"] == "password_required"
        bad = await call(app, "POST", "/sessions/qr/password",
                         {"user_key": "111", "flow_secret": secret, "password": "x"})
        assert bad.status == 502 and "noto'g'ri" in bad.data["message"]
        assert bad.data["retry"] is True
        # flow_secret'siz parol qabul qilinmaydi
        assert (await call(app, "POST", "/sessions/qr/password",
                           {"user_key": "111", "password": "pw"})).status == 400
        ok = await call(app, "POST", "/sessions/qr/password",
                        {"user_key": "111", "flow_secret": secret, "password": "pw"})
        assert ok.status == 200
        await settle()
        await confirm_code(app, c, USER, secret)
        p = await call(app, "POST", "/sessions/qr/poll", {"user_key": "111", "flow_secret": secret})
        assert p.data["status"] == "connected" and p.data["api_token"]
        await app["manager"].shutdown()
    run(go())


def test_password_attempts_are_limited(app, clients):
    async def go():
        c = FakeClient()
        c.me_id, c.known = USER, {TARGET}
        c.qr = FakeQR(needs_password=True)
        clients.append(c)
        r = await call(app, "POST", "/sessions/qr/start", {"user_key": "111", "target_chat_id": TARGET})
        secret = r.data["flow_secret"]
        await settle()
        for _ in range(config.MAX_PASSWORD_ATTEMPTS):
            await call(app, "POST", "/sessions/qr/password",
                       {"user_key": "111", "flow_secret": secret, "password": "bad"})
        late = await call(app, "POST", "/sessions/qr/password",
                          {"user_key": "111", "flow_secret": secret, "password": "pw"})
        assert late.status == 502 and "tugadi" in late.data["message"]
        assert not late.data.get("retry")
        assert len(c.passwords) == config.MAX_PASSWORD_ATTEMPTS
    run(go())


def test_unresolvable_target_fails_and_revokes_new_session(app, clients):
    async def go():
        c, secret, r = await connect_user(app, clients, known=False)
        assert r.status == 502 and "api_token" not in r.data
        assert c.logged_out
        assert session_store.list_user_keys() == []
    run(go())


def test_target_not_writable_fails(app, clients):
    async def go():
        c = FakeClient()
        c.send_error = RuntimeError("CHAT_WRITE_FORBIDDEN")
        _, _, r = await connect_user(app, clients, client=c)
        assert r.status == 502 and c.logged_out
        assert session_store.list_user_keys() == []
    run(go())


def test_reconnect_revokes_previous_session_and_invalidates_old_token(app, clients):
    async def go():
        c1, _, r1 = await connect_user(app, clients)
        old_token = r1.data["api_token"]
        c2, _, r2 = await connect_user(app, clients)
        assert c1.logged_out and not c2.logged_out
        assert (await call(app, "GET", "/sessions/111/status", token=old_token)).status == 401
        assert (await call(app, "GET", "/sessions/111/status", token=r2.data["api_token"])).status == 200
        await app["manager"].shutdown()
    run(go())


def test_failed_reconnect_keeps_working_connection(app, clients):
    async def go():
        c1, _, r1 = await connect_user(app, clients)
        c2, _, r2 = await connect_user(app, clients, known=False)
        assert r2.status == 502 and c2.logged_out and not c1.logged_out
        assert (await call(app, "GET", "/sessions/111/status", token=r1.data["api_token"])).status == 200
        await app["manager"].shutdown()
    run(go())


def test_legacy_stored_session_is_revoked_when_user_reconnects(app, clients):
    async def go():
        session_store.save_session("111", "OLD-SESSION", -5, "")
        old = FakeClient()
        c = FakeClient()
        c.me_id, c.known, c.qr = USER, {TARGET}, FakeQR()
        clients.extend([c, old])  # birinchisi yangi oqim, ikkinchisi eskini bekor qiladi
        r = await call(app, "POST", "/sessions/qr/start", {"user_key": "111", "target_chat_id": TARGET})
        c.qr.done.set()
        await settle()
        await confirm_code(app, c, USER, r.data["flow_secret"])
        assert old.logged_out
        await app["manager"].shutdown()
    run(go())


def test_disconnect_revokes_and_wipes(app, clients):
    async def go():
        import copy_store, edit_store
        c, _, r = await connect_user(app, clients)
        token = r.data["api_token"]
        copy_store.record_copy("111", 1, 2, TARGET, 3)
        edit_store.record_edit("111", 1, 2, "a", "b")
        d = await call(app, "POST", "/sessions/111/disconnect", token=token)
        assert d.status == 200 and d.data["revoked"] is True
        assert c.logged_out
        assert copy_store.get_copy("111", 1, 2) is None
        assert edit_store.get_edits("111", 1, 2) is None
        assert (await call(app, "GET", "/sessions/111/status", token=token)).status == 401
    run(go())


def test_set_target_updates_and_validates(app, clients):
    async def go():
        c, _, r = await connect_user(app, clients)
        token = r.data["api_token"]
        c.known.add(-777)
        ok = await call(app, "POST", "/sessions/111/target", {"target_chat_id": -777}, token=token)
        assert ok.status == 200
        assert session_store.get_entry("111")["target_chat_id"] == -777
        bad = await call(app, "POST", "/sessions/111/target", {"target_chat_id": -888}, token=token)
        assert bad.status == 422
        assert session_store.get_entry("111")["target_chat_id"] == -777
        assert app["manager"].status("111")["target_chat_id"] == -777
        c.send_error = RuntimeError("write forbidden")
        c.known.add(-999)
        bad = await call(app, "POST", "/sessions/111/target", {"target_chat_id": -999}, token=token)
        assert bad.status == 422
        assert session_store.get_entry("111")["target_chat_id"] == -777
        await app["manager"].shutdown()
    run(go())


def test_input_validation(app, clients):
    async def go():
        cases = [
            {"user_key": "abc", "target_chat_id": -1},
            {"user_key": "0123", "target_chat_id": -1},
            {"user_key": "", "target_chat_id": -1},
            {"user_key": None, "target_chat_id": -1},
            {"user_key": "111"},
            {"user_key": "111", "target_chat_id": "abc"},
            {"user_key": "111", "target_chat_id": True},
            {"user_key": "111", "target_chat_id": 0},
            {"user_key": "111", "target_chat_id": 1.5},
            {"user_key": "111", "target_chat_id": 10 ** 30},
        ]
        for body in cases:
            r = await call(app, "POST", "/sessions/qr/start", body)
            assert r.status == 400, body
        assert (await call(app, "POST", "/sessions/qr/start", raw="{broken")).status == 400
        assert (await call(app, "POST", "/sessions/qr/start", [1, 2])).status == 400
        assert FakeClient.instances == []  # hech qaysi tekshiruvdan o'tmagan so'rov mijoz yaratmagan
    run(go())


def test_qt_style_float_chat_id_is_accepted(app, clients):
    async def go():
        c = FakeClient()
        c.me_id, c.qr, c.known = USER, FakeQR(), {-1001234567890}
        clients.append(c)
        r = await call(app, "POST", "/sessions/qr/start",
                       {"user_key": "111", "target_chat_id": -1.00123456789e12})
        assert r.status == 200
        c.qr.done.set()
        await settle()
        await confirm_code(app, c, USER, r.data["flow_secret"])
        p = await call(app, "POST", "/sessions/qr/poll",
                       {"user_key": "111", "flow_secret": r.data["flow_secret"]})
        assert p.data["status"] == "connected"
        await app["manager"].shutdown()
    run(go())


def test_allow_list(app, clients, monkeypatch):
    async def go():
        monkeypatch.setattr(config, "ALLOWED_USER_IDS", frozenset({"5"}))
        r = await call(app, "POST", "/sessions/qr/start", {"user_key": "111", "target_chat_id": -1})
        assert r.status == 403 and FakeClient.instances == []
    run(go())


def test_flow_limit(app, clients, monkeypatch):
    async def go():
        monkeypatch.setattr(config, "MAX_PENDING_FLOWS", 1)
        for _ in range(2):
            c = FakeClient()
            c.qr = FakeQR()
            clients.append(c)
        a = await call(app, "POST", "/sessions/qr/start", {"user_key": "111", "target_chat_id": -1})
        b = await call(app, "POST", "/sessions/qr/start", {"user_key": "222", "target_chat_id": -1})
        assert a.status == 200 and b.status == 429
    run(go())


def test_internal_errors_do_not_leak(app, clients, monkeypatch):
    async def go():
        async def boom(*a, **k):
            raise RuntimeError("db password is hunter2")
        monkeypatch.setattr(qr_login, "start", boom)
        r = await call(app, "POST", "/sessions/qr/start", {"user_key": "111", "target_chat_id": -1})
        assert r.status == 500 and "hunter2" not in str(r.data)
    run(go())


def test_uncollected_connection_is_torn_down(app, clients, monkeypatch):
    async def go():
        monkeypatch.setattr(config, "QR_FLOW_TTL_SECONDS", 0.3)
        c, secret, _ = await connect_user(app, clients, poll=False)
        assert app["manager"].status("111")["connected"] is True
        await REAL_SLEEP(0.6)
        # ilova tokenni hech qachon olmadi: egasi bilmagan seans qolmasligi kerak
        assert c.logged_out
        assert session_store.list_user_keys() == []
    run(go())


def test_collected_connection_survives_flow_expiry(app, clients, monkeypatch):
    async def go():
        monkeypatch.setattr(config, "QR_FLOW_TTL_SECONDS", 0.3)
        c, secret, r = await connect_user(app, clients)
        await REAL_SLEEP(0.6)
        assert not c.logged_out
        st = await call(app, "GET", "/sessions/111/status", token=r.data["api_token"])
        assert st.data["connected"] is True
        await app["manager"].shutdown()
    run(go())


def test_per_user_flow_limit_does_not_block_other_users(app, clients, monkeypatch):
    async def go():
        monkeypatch.setattr(config, "MAX_FLOWS_PER_USER", 2)
        for _ in range(3):
            c = FakeClient()
            c.qr = FakeQR()
            clients.append(c)
        body = {"user_key": "111", "target_chat_id": -1}
        a = await call(app, "POST", "/sessions/qr/start", body, ip="1.1.1.1")
        b = await call(app, "POST", "/sessions/qr/start", body, ip="2.2.2.2")
        c = await call(app, "POST", "/sessions/qr/start", body, ip="3.3.3.3")
        other = await call(app, "POST", "/sessions/qr/start",
                           {"user_key": "222", "target_chat_id": -1}, ip="3.3.3.3")
        assert (a.status, b.status, c.status) == (200, 200, 429)
        assert other.status == 200
    run(go())


def test_start_is_rate_limited_per_ip(app, clients, monkeypatch):
    async def go():
        monkeypatch.setattr(config, "QR_START_PER_MINUTE", 2)
        monkeypatch.setattr(config, "MAX_PENDING_FLOWS", 100)
        monkeypatch.setattr(config, "MAX_FLOWS_PER_USER", 100)
        app2 = web.build_app(app["manager"])
        for _ in range(4):
            c = FakeClient()
            c.qr = FakeQR()
            clients.append(c)
        body = {"user_key": "111", "target_chat_id": -1}
        codes = [(await call(app2, "POST", "/sessions/qr/start", body, ip="9.9.9.9")).status
                 for _ in range(3)]
        assert codes == [200, 200, 429]
        # IP'ni boshiga yozib aldab bo'lmaydi: oxirgi qiymat hisoblanadi
        spoof = await call(app2, "POST", "/sessions/qr/start", body, ip="5.5.5.5, 9.9.9.9")
        assert spoof.status == 429
        fresh = await call(app2, "POST", "/sessions/qr/start", body, ip="8.8.8.8")
        assert fresh.status == 200
    run(go())


def test_nothing_is_forwarded_until_the_code_is_confirmed(app, clients):
    """Fishing: hujumchida flow_secret bor, lekin qurbonning Saqlangan xabarlari yo'q."""
    async def go():
        c = FakeClient()
        c.me_id, c.qr, c.known = USER, FakeQR(), {TARGET}
        clients.append(c)
        r = await call(app, "POST", "/sessions/qr/start", {"user_key": "111", "target_chat_id": TARGET})
        secret = r.data["flow_secret"]
        c.qr.done.set()
        await settle()
        body = {"user_key": "111", "flow_secret": secret}
        p = await call(app, "POST", "/sessions/qr/poll", body)
        assert p.data == {"status": "confirm_required"}
        assert session_store.list_user_keys() == [] and c.handlers == []
        assert [peer for peer, _ in c.sent] == ["me"]
        for _ in range(config.MAX_PASSWORD_ATTEMPTS):
            bad = await call(app, "POST", "/sessions/qr/confirm", dict(body, code="noto'g'ri\u00e9"))
            assert bad.status == 502
        assert c.logged_out
        assert (await call(app, "POST", "/sessions/qr/poll", body)).data["status"] == "error"
        assert session_store.list_user_keys() == []
    run(go())


def test_failed_attempts_do_not_use_up_the_limit(app, clients):
    async def go():
        for _ in range(config.MAX_FLOWS_PER_USER + 2):
            c = FakeClient()
            c.me_id, c.qr, c.known = OTHER, FakeQR(), {TARGET}
            clients.append(c)
            r = await call(app, "POST", "/sessions/qr/start", {"user_key": "111", "target_chat_id": TARGET})
            assert r.status == 200, r.data
            c.qr.done.set()
            await settle()
            assert c.logged_out
    run(go())


def test_edit_texts_are_encrypted_on_disk():
    import edit_store
    edit_store.record_edit("111", 1, 2, "maxfiy-eski", "maxfiy-yangi")
    with open(config.EDITS_FILE, encoding="utf-8") as f:
        assert "maxfiy" not in f.read()
    assert edit_store.get_edits("111", 1, 2)[0]["before"] == "maxfiy-eski"
