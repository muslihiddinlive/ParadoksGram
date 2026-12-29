"""Test muhiti. telethon/aiohttp o'rnatilmagan bo'lsa, ularning kerakli
qismi soxta modullar bilan almashtiriladi (haqiqiy Telegram bilan
sinalmaydi - bu faqat mantiqiy oqimlarni tekshiradi)."""

import asyncio
import importlib
import json
import os
import sys
import types
from types import SimpleNamespace

os.environ.setdefault("TG_API_ID", "12345")
os.environ.setdefault("TG_API_HASH", "hash")
os.environ.setdefault("SESSION_ENCRYPT_KEY", "Wm9vV2VlQ3JhY2tlcnNBcmVGdW5LZXlLZXlLZXlLZXk=")
sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

import pytest  # noqa: E402


def _have(name):
    try:
        importlib.import_module(name)
        return True
    except ImportError:
        return False


def _module(name, **attrs):
    mod = types.ModuleType(name)
    mod.__dict__.update(attrs)
    sys.modules[name] = mod
    return mod


class FakeClient:
    """Telethon mijozining sinov uchun boshqariladigan nusxasi."""

    instances = []

    def __init__(self, session=None, *args, **kwargs):
        self.session = session or SimpleNamespace(save=lambda: "SESSION-NEW")
        self.kwargs = kwargs
        self.parse_mode = "md"
        self.connected = False
        self.authorized = True
        self.me_id = 111
        self.known = set()          # kesh ichidagi chat ID'lar
        self.dialog_known = set()   # get_dialogs() keyin ochadigan chatlar
        self.sent, self.forwarded, self.handlers = [], [], []
        self.status_calls = 0
        self.logged_out = False
        self.dialogs_loaded = 0
        self.send_error = None
        self.send_errors = []       # navbat bilan ko'tariladi
        self.forward_errors = []
        self.status_error = None
        self.qr = None
        self.passwords = []
        self.correct_password = "pw"
        FakeClient.instances.append(self)

    async def connect(self):
        self.connected = True

    async def disconnect(self):
        self.connected = False

    def is_connected(self):
        return self.connected

    async def is_user_authorized(self):
        return self.authorized

    async def get_me(self):
        return SimpleNamespace(id=self.me_id)

    async def get_input_entity(self, chat_id):
        if chat_id in self.known:
            return ("peer", chat_id)
        raise ValueError("not cached")

    async def get_dialogs(self):
        self.dialogs_loaded += 1
        self.known |= self.dialog_known

    async def get_entity(self, peer):
        return SimpleNamespace(title="Backup")

    async def send_message(self, peer, text, **kw):
        if self.send_errors:
            raise self.send_errors.pop(0)
        if self.send_error:
            raise self.send_error
        self.sent.append((peer, text))

    async def forward_messages(self, peer, message):
        if self.forward_errors:
            raise self.forward_errors.pop(0)
        self.forwarded.append((peer, message))
        return SimpleNamespace(id=9000 + len(self.forwarded))

    async def log_out(self):
        self.logged_out = True
        self.connected = False
        return True

    async def qr_login(self):
        return self.qr

    async def sign_in(self, password=None):
        from telethon import errors
        self.passwords.append(password)
        if password != self.correct_password:
            raise errors.PasswordHashInvalidError()
        if self.qr is not None:
            self.qr.done.set()

    def add_event_handler(self, callback, event):
        self.handlers.append((callback, event))

    async def __call__(self, request):
        if self.status_error:
            raise self.status_error
        self.status_calls += 1


class FakeQR:
    def __init__(self, user_id=111, needs_password=False):
        import datetime
        self.token = b"tok"
        self.expires = datetime.datetime.now(tz=datetime.timezone.utc) + datetime.timedelta(seconds=30)
        self.done = asyncio.Event()
        self.needs_password = needs_password
        self.user_id = user_id

    async def wait(self):
        from telethon import errors
        if self.needs_password:
            raise errors.SessionPasswordNeededError()
        await self.done.wait()


if not _have("telethon"):
    class RPCError(Exception):
        pass

    class UnauthorizedError(RPCError):
        pass

    class AuthKeyError(RPCError):
        pass

    class FloodWaitError(RPCError):
        def __init__(self, seconds=0):
            super().__init__("flood")
            self.seconds = seconds

    errors = _module(
        "telethon.errors",
        RPCError=RPCError,
        UnauthorizedError=UnauthorizedError,
        AuthKeyError=AuthKeyError,
        FloodWaitError=FloodWaitError,
        ChatForwardsRestrictedError=type("ChatForwardsRestrictedError", (RPCError,), {}),
        MessageIdInvalidError=type("MessageIdInvalidError", (RPCError,), {}),
        SessionPasswordNeededError=type("SessionPasswordNeededError", (RPCError,), {}),
        PasswordHashInvalidError=type("PasswordHashInvalidError", (RPCError,), {}),
    )
    events = _module(
        "telethon.events",
        NewMessage=lambda **kw: ("NewMessage", kw),
        MessageEdited=lambda **kw: ("MessageEdited", kw),
    )
    utils = _module("telethon.utils", get_peer_id=lambda peer: peer.peer_id)
    sessions = _module("telethon.sessions", StringSession=lambda s="": SimpleNamespace(
        string=s, save=lambda: s or "SESSION-NEW"))
    account = _module("telethon.tl.functions.account", UpdateStatusRequest=lambda offline=True: ("status", offline))
    functions = _module("telethon.tl.functions", account=account)
    tl = _module("telethon.tl", functions=functions)
    _module("telethon", TelegramClient=FakeClient, errors=errors, events=events,
            utils=utils, sessions=sessions, tl=tl)


if not _have("aiohttp"):
    class HTTPException(Exception):
        pass

    class Resp:
        def __init__(self, data=None, status=200, text=None):
            self.data, self.status, self.text = data, status, text

    class Router:
        def __init__(self):
            self.routes = []

        def add_get(self, path, handler):
            self.routes.append(("GET", path, handler))

        def add_post(self, path, handler):
            self.routes.append(("POST", path, handler))

    class Application(dict):
        def __init__(self, middlewares=(), client_max_size=0):
            super().__init__()
            self.middlewares = list(middlewares)
            self.router = Router()

    _module(
        "aiohttp",
        web=_module(
            "aiohttp.web",
            middleware=lambda f: f,
            Application=Application,
            Request=object,
            Response=lambda text=None, status=200: Resp(text=text, status=status),
            json_response=lambda data, status=200: Resp(data=data, status=status),
            HTTPException=HTTPException,
        ),
    )
    sys.modules["aiohttp"].web = sys.modules["aiohttp.web"]


import config  # noqa: E402
import copy_store  # noqa: E402
import edit_store  # noqa: E402
import forwarder  # noqa: E402
import manager as manager_module  # noqa: E402
import qr_login  # noqa: E402
import session_store  # noqa: E402
import web  # noqa: E402


@pytest.fixture(autouse=True)
def env(tmp_path, monkeypatch):
    monkeypatch.setattr(config, "SESSIONS_FILE", str(tmp_path / "data" / "sessions.json"))
    monkeypatch.setattr(config, "COPIES_FILE", str(tmp_path / "data" / "copies.json"))
    monkeypatch.setattr(config, "EDITS_FILE", str(tmp_path / "data" / "edits.json"))
    monkeypatch.setattr(config, "STATUS_REFRESH_SECONDS", 0.01)
    monkeypatch.setattr(config, "QR_FLOW_TTL_SECONDS", 5)
    monkeypatch.setattr(config, "QR_COLLECT_GRACE_SECONDS", 0)
    monkeypatch.setattr(config, "ALLOWED_USER_IDS", frozenset())
    monkeypatch.setattr(config, "MAX_SEND_ATTEMPTS", 3)
    monkeypatch.setattr(config, "QR_START_PER_MINUTE", 1000)
    monkeypatch.setattr(qr_login, "_flows", {})
    FakeClient.instances.clear()
    # Qayta urinish kutishlari tezlashtiriladi.
    real_sleep = asyncio.sleep

    async def fast_sleep(delay, *a, **k):
        # Oqimning o'z muddati (TTL) haqiqiy; qolgan kutishlar tezlashtiriladi.
        if delay == config.QR_FLOW_TTL_SECONDS:
            await real_sleep(delay)
        else:
            await real_sleep(min(delay, 0.01))

    monkeypatch.setattr(forwarder.asyncio, "sleep", fast_sleep)
    monkeypatch.setattr(qr_login.asyncio, "sleep", fast_sleep)
    yield


@pytest.fixture
def clients(monkeypatch):
    """make_client() navbat bilan tayyorlab qo'yilgan mijozlarni beradi."""
    queue = []

    def factory(session_string=""):
        client = queue.pop(0) if queue else FakeClient()
        return client

    monkeypatch.setattr(forwarder, "make_client", factory)
    monkeypatch.setattr(qr_login, "make_client", factory)
    return queue


REAL_SLEEP = asyncio.sleep


def run(coro):
    return asyncio.run(coro)


async def settle(times=30):
    for _ in range(times):
        await asyncio.sleep(0)
    await asyncio.sleep(0.05)


def message(msg_id=1, text="salom", entities=None, media=None, action=None,
            noforwards=False, fwd_from=None):
    return SimpleNamespace(id=msg_id, message=text, entities=entities, media=media,
                           action=action, noforwards=noforwards, fwd_from=fwd_from)


def event(msg, chat_id=500, chat=None):
    async def get_chat():
        return chat if chat is not None else SimpleNamespace(title="Do'stlar", noforwards=False)
    return SimpleNamespace(message=msg, chat_id=chat_id, get_chat=get_chat)


class FakeRequest:
    remote = "10.0.0.1"

    def __init__(self, app, method, path, body=None, headers=None, query=None, match=None, raw=None):
        self.app, self.method, self.path = app, method, path
        self.headers = headers or {}
        self.query = query or {}
        self.match_info = match or {}
        self._body, self._raw = body, raw

    async def json(self):
        if self._raw is not None:
            return json.loads(self._raw)
        return self._body


async def call(app, method, path, body=None, token=None, query=None, raw=None, ip=None):
    """Marshrutni middleware bilan birga chaqiradi."""
    headers = {"Authorization": "Bearer " + token} if token else {}
    if ip:
        headers["X-Forwarded-For"] = ip
    for route_method, pattern, handler in app.router.routes:
        if route_method != method:
            continue
        parts, want = pattern.split("/"), path.split("/")
        if len(parts) != len(want):
            continue
        match = {}
        for p, w in zip(parts, want):
            if p.startswith("{"):
                match[p.strip("{}")] = w
            elif p != w:
                break
        else:
            request = FakeRequest(app, method, path, body, headers, query, match, raw)
            return await app.middlewares[0](request, handler)
    raise AssertionError("route yo'q: %s %s" % (method, path))


@pytest.fixture
def manager():
    return manager_module.SessionManager()


@pytest.fixture
def app(manager):
    return web.build_app(manager)
