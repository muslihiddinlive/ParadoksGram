"""ParadoksGram ilovasi shu API orqali media-backup'ni boshqaradi.

Ulanish: /sessions/qr/start -> ilova auth.acceptLoginToken bilan
tasdiqlaydi -> /sessions/qr/poll (kerak bo'lsa /sessions/qr/password) ->
/sessions/qr/confirm (Saqlangan xabarlarga kelgan kod).
poll "connected" bilan birga api_token qaytaradi.

/sessions/{user_key}/... manzillarining HAMMASI
"Authorization: Bearer <api_token>" talab qiladi. Ilovaning jonli
auth_key'i hech qachon serverga yuborilmaydi.
"""

import json
import logging
import re
import time
from collections import deque

from aiohttp import web

import config
import copy_store
import edit_store
import qr_login
import session_store
from forwarder import TargetUnavailable
from manager import SessionManager

log = logging.getLogger("web")

_USER_KEY = re.compile(r"[1-9][0-9]{0,19}")
MAX_BODY_BYTES = 16 * 1024


class _RateLimiter:
    """Bitta kalit (IP) uchun oxirgi daqiqadagi so'rovlar soni."""

    def __init__(self, per_minute: int):
        self.per_minute = per_minute
        self._hits = {}

    def allow(self, key: str) -> bool:
        now = time.monotonic()
        hits = self._hits.setdefault(key, deque())
        while hits and now - hits[0] > 60:
            hits.popleft()
        if len(hits) >= self.per_minute:
            return False
        hits.append(now)
        if len(self._hits) > 5000:
            self._hits = {k: v for k, v in self._hits.items() if v and now - v[-1] <= 60}
        return True


def _client_ip(request) -> str:
    # Render proxy haqiqiy IP'ni X-Forwarded-For oxiriga qo'shadi; boshidagi
    # qiymatlarni mijozning o'zi yozishi mumkin, shuning uchun oxirgisi olinadi.
    forwarded = request.headers.get("X-Forwarded-For", "")
    last = forwarded.split(",")[-1].strip()
    return last or str(getattr(request, "remote", "") or "unknown")


class _ApiError(Exception):
    def __init__(self, message: str, status: int):
        super().__init__(message)
        self.message = message
        self.status = status


def _error(message: str, status: int) -> web.Response:
    return web.json_response({"status": "error", "message": message}, status=status)


async def _read_json(request) -> dict:
    try:
        data = await request.json()
    except (json.JSONDecodeError, UnicodeDecodeError, ValueError):
        raise _ApiError("JSON kutilgan edi", 400)
    if not isinstance(data, dict):
        raise _ApiError("JSON obyekt kutilgan edi", 400)
    return data


def _user_key(value) -> str:
    text = str(value) if isinstance(value, (str, int)) else ""
    if not _USER_KEY.fullmatch(text):
        raise _ApiError("user_key noto'g'ri", 400)
    return text


def _chat_id(value) -> int:
    # Desktop (Qt) katta butun sonlarni "-1.001e+12" ko'rinishida yuborishi mumkin.
    if isinstance(value, float) and value.is_integer():
        value = int(value)
    if isinstance(value, bool) or not isinstance(value, int) or not 0 < abs(value) < 2 ** 63:
        raise _ApiError("target_chat_id noto'g'ri", 400)
    return value


def _secret(data: dict, name: str) -> str:
    value = data.get(name)
    if not isinstance(value, str) or not value:
        raise _ApiError(name + " kerak (ilovani yangilang)", 400)
    return value


def _owner(request) -> str:
    """Token tekshiruvi. Noma'lum foydalanuvchi va noto'g'ri token bir xil
    javob oladi."""
    user_key = request.match_info["user_key"]
    scheme, _, token = request.headers.get("Authorization", "").partition(" ")
    if (not _USER_KEY.fullmatch(user_key)
            or scheme.lower() != "bearer"
            or not session_store.check_token(user_key, token.strip())):
        raise _ApiError("Ruxsat yo'q. Qaytadan ulaning.", 401)
    return user_key


def _message_query(request):
    try:
        return int(request.query["chat_id"]), int(request.query["msg_id"])
    except (KeyError, ValueError):
        raise _ApiError("chat_id va msg_id (son) kerak", 400)


@web.middleware
async def _errors(request, handler):
    try:
        return await handler(request)
    except _ApiError as e:
        return _error(e.message, e.status)
    except web.HTTPException:
        raise
    except Exception:
        # Ichki xato matni tashqariga chiqmaydi.
        log.exception("request failed: %s %s", request.method, request.path)
        return _error("Server xatosi", 500)


def build_app(manager: SessionManager) -> web.Application:
    app = web.Application(middlewares=[_errors], client_max_size=MAX_BODY_BYTES)
    app["manager"] = manager
    start_limiter = _RateLimiter(config.QR_START_PER_MINUTE)

    async def health(request: web.Request) -> web.Response:
        # UptimeRobot shu endpointga ping qiladi
        return web.Response(text="ok")

    async def qr_start(request: web.Request) -> web.Response:
        if not start_limiter.allow(_client_ip(request)):
            raise _ApiError("Juda ko'p urinish. Bir daqiqadan keyin urinib ko'ring.", 429)
        data = await _read_json(request)
        user_key = _user_key(data.get("user_key"))
        if config.ALLOWED_USER_IDS and user_key not in config.ALLOWED_USER_IDS:
            raise _ApiError("Bu server sizning akkauntingiz uchun yopiq.", 403)
        target_chat_id = _chat_id(data.get("target_chat_id"))
        try:
            result = await qr_login.start(user_key, target_chat_id, request.app["manager"])
        except qr_login.TooManyFlows:
            raise _ApiError("Server band. Birozdan keyin urinib ko'ring.", 429)
        return web.json_response(result)

    async def qr_poll(request: web.Request) -> web.Response:
        data = await _read_json(request)
        result = await qr_login.poll(
            _user_key(data.get("user_key")), _secret(data, "flow_secret"))
        status_code = 502 if result["status"] == "error" else 200
        return web.json_response(result, status=status_code)

    async def qr_password(request: web.Request) -> web.Response:
        data = await _read_json(request)
        result = await qr_login.submit_password(
            _user_key(data.get("user_key")),
            _secret(data, "flow_secret"),
            _secret(data, "password"),
            request.app["manager"],
        )
        status_code = 200 if result["status"] == "ok" else 502
        return web.json_response(result, status=status_code)

    async def qr_confirm(request: web.Request) -> web.Response:
        data = await _read_json(request)
        result = await qr_login.confirm(
            _user_key(data.get("user_key")),
            _secret(data, "flow_secret"),
            _secret(data, "code"),
            request.app["manager"],
        )
        status_code = 200 if result["status"] == "ok" else 502
        return web.json_response(result, status=status_code)

    async def set_target(request: web.Request) -> web.Response:
        user_key = _owner(request)
        data = await _read_json(request)
        target_chat_id = _chat_id(data.get("target_chat_id"))
        try:
            await request.app["manager"].set_target(user_key, target_chat_id)
        except KeyError:
            raise _ApiError("Ulanish faol emas. Qaytadan ulaning.", 409)
        except TargetUnavailable:
            raise _ApiError("Server bu chatni topa olmadi yoki unga yoza olmadi.", 422)
        return web.json_response({"status": "updated"})

    async def status(request: web.Request) -> web.Response:
        user_key = _owner(request)
        return web.json_response(request.app["manager"].status(user_key))

    async def disconnect(request: web.Request) -> web.Response:
        # Foydalanuvchi sozlamalardan toggle'ni o'chirganda shu chaqiriladi
        user_key = _owner(request)
        revoked = await request.app["manager"].disconnect(user_key)
        return web.json_response({"status": "disconnected", "revoked": bool(revoked)})

    async def lookup_copy(request: web.Request) -> web.Response:
        # O'chirilgan xabarning backup chatdagi nusxasi qayerda?
        user_key = _owner(request)
        chat_id, msg_id = _message_query(request)
        found = copy_store.get_copy(user_key, chat_id, msg_id)
        if found is None:
            return web.json_response({"found": False})
        target_chat_id, copy_msg_id = found
        return web.json_response(
            {"found": True, "target_chat_id": target_chat_id, "copy_msg_id": copy_msg_id}
        )

    async def lookup_edits(request: web.Request) -> web.Response:
        # Qurilma o'chiq paytda bo'lgan tahrirlar tarixi.
        user_key = _owner(request)
        chat_id, msg_id = _message_query(request)
        versions = edit_store.get_edits(user_key, chat_id, msg_id)
        if versions is None:
            return web.json_response({"found": False})
        return web.json_response({"found": True, "versions": versions})

    app.router.add_get("/", health)
    app.router.add_post("/sessions/qr/start", qr_start)
    app.router.add_post("/sessions/qr/poll", qr_poll)
    app.router.add_post("/sessions/qr/password", qr_password)
    app.router.add_post("/sessions/qr/confirm", qr_confirm)
    app.router.add_post("/sessions/{user_key}/target", set_target)
    app.router.add_get("/sessions/{user_key}/status", status)
    app.router.add_post("/sessions/{user_key}/disconnect", disconnect)
    app.router.add_get("/sessions/{user_key}/copy", lookup_copy)
    app.router.add_get("/sessions/{user_key}/edits", lookup_edits)
    return app
