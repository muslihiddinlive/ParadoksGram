"""Media bazasi uchun ulanish - Telegramning rasmiy "QR orqali kirish"
oqimi (auth.exportLoginToken / auth.acceptLoginToken).

Foydalanuvchining ilovadagi JONLI sessiyasiga (auth_key) HECH QACHON
tegilmaydi va u hech qayerga yuborilmaydi. Backend o'zining mustaqil
seansini yaratadi; ilova uni auth.acceptLoginToken bilan tasdiqlaydi. Bu
seans Sozlamalar -> Qurilmalar ro'yxatida alohida ko'rinadi va istalgan
vaqt bekor qilinishi mumkin.

Egalik tekshiruvi:
- start() har bir oqim uchun tasodifiy flow_secret qaytaradi; holatni
  so'rash va parol yuborish faqat shu sir bilan mumkin;
- tasdiqlashdan keyin server akkauntning Saqlangan xabarlariga bir martalik
  kod yuboradi; ulanish faqat shu kod qaytarilgach ishga tushadi. Birovning
  QR'ini tasdiqlab yuborgan odamning kodini o'sha birov ko'ra olmaydi;
- tasdiqlagan akkaunt ID'si so'ralgan user_key bilan mos kelmasa, seans
  darhol bekor qilinadi;
- muvaffaqiyatli ulanishda api_token beriladi - keyingi barcha
  so'rovlar shu token bilan.

Hech bir HTTP so'rovi uzoq kutmaydi: tasdiqlash fon vazifasida kutiladi,
ilova qisqa polling qiladi.
"""

import asyncio
import base64
import datetime
import hmac
import logging
import secrets
from typing import Dict, Optional

from telethon import errors
from telethon.errors import SessionPasswordNeededError

import config
import session_store
from forwarder import TargetUnavailable, make_client

log = logging.getLogger("qr_login")

_EXPIRED = "Ulanish urinishi topilmadi yoki muddati tugagan. Qaytadan urinib ko'ring."


class TooManyFlows(Exception):
    pass


class _Flow:
    def __init__(self, user_key: str, target_chat_id: int, client, qr):
        self.user_key = user_key
        self.target_chat_id = target_chat_id
        self.client = client
        self.qr = qr
        # waiting | password_required | confirm_required | activating | connected | error
        self.status = "waiting"
        self.message: Optional[str] = None
        self.api_token: Optional[str] = None
        self.collected = False
        self.password_attempts = 0
        # Telegram seansi ochilgan, lekin hali forwarder'ga topshirilmagan.
        self.authorized = False
        self.confirm_code: Optional[str] = None
        self.confirm_attempts = 0
        self.checking_password = False
        self.task: Optional[asyncio.Task] = None
        self.expiry: Optional[asyncio.Task] = None


_flows: Dict[str, _Flow] = {}  # sha256(flow_secret) -> oqim
_starting = 0


def _find(user_key: str, flow_secret: str) -> Optional[_Flow]:
    flow = _flows.get(session_store.hash_token(flow_secret))
    if flow is None or flow.user_key != user_key:
        return None
    return flow


async def _discard_client(client) -> None:
    try:
        if client.is_connected():
            await client.disconnect()
    except Exception:
        log.exception("mijozni uzishda xatolik")


async def _revoke_client(client) -> None:
    try:
        await client.log_out()
    except Exception:
        log.exception("yangi seansni bekor qilib bo'lmadi")
    await _discard_client(client)


async def start(user_key: str, target_chat_id: int, manager) -> dict:
    """Yangi mustaqil mijoz yaratadi va QR-login tokenini qaytaradi."""
    global _starting
    open_flows = [f for f in _flows.values() if f.status not in ("connected", "error")]
    if len(open_flows) + _starting >= config.MAX_PENDING_FLOWS:
        raise TooManyFlows()
    if sum(1 for f in open_flows if f.user_key == user_key) >= config.MAX_FLOWS_PER_USER:
        raise TooManyFlows()
    _starting += 1
    try:
        client = make_client()
        try:
            await client.connect()
            qr = await client.qr_login()
        except BaseException:
            await _discard_client(client)
            raise
    finally:
        _starting -= 1

    flow_secret = secrets.token_urlsafe(32)
    key = session_store.hash_token(flow_secret)
    flow = _Flow(user_key, target_chat_id, client, qr)
    _flows[key] = flow
    flow.task = asyncio.create_task(_watch(flow, manager))
    flow.expiry = asyncio.create_task(_expire(key, manager))

    expires_in = (qr.expires - datetime.datetime.now(tz=datetime.timezone.utc)).total_seconds()
    return {
        "status": "ok",
        # standart (paddingli) base64url - Android tomonida Base64.URL_SAFE bilan o'qiladi
        "token": base64.urlsafe_b64encode(qr.token).decode("ascii"),
        "flow_secret": flow_secret,
        "expires_in": max(1, int(expires_in)),
    }


async def _dispose(flow: _Flow) -> None:
    """Forwarder'ga topshirilmagan mijozni yopadi; ochilgan seans bekor qilinadi."""
    if flow.authorized:
        flow.authorized = False
        await _revoke_client(flow.client)
    else:
        await _discard_client(flow.client)


async def _fail(flow: _Flow, message: str) -> None:
    flow.message = message
    flow.status = "error"
    await _dispose(flow)


async def _watch(flow: _Flow, manager) -> None:
    try:
        await asyncio.wait_for(flow.qr.wait(), timeout=config.QR_FLOW_TTL_SECONDS)
    except SessionPasswordNeededError:
        flow.status = "password_required"
        return
    except asyncio.TimeoutError:
        await _fail(flow, "Tasdiqlash vaqti tugadi. Qaytadan urinib ko'ring.")
        return
    except Exception:
        log.exception("qr watch failed for %s", flow.user_key)
        await _fail(flow, "Tasdiqlashda xatolik. Qaytadan urinib ko'ring.")
        return
    await _verify(flow)


async def _verify(flow: _Flow) -> None:
    """Login tugadi: egasini tekshiradi va unga tasdiqlash kodini yuboradi."""
    flow.status = "activating"
    flow.authorized = True
    try:
        me = await flow.client.get_me()
        if me is None or str(me.id) != flow.user_key:
            log.warning("approving account does not match requested user_key %s", flow.user_key)
            await _fail(flow, "Tasdiqlagan akkaunt so'ralgan akkauntga mos kelmadi.")
            return
        code = secrets.token_hex(4).upper()
        await flow.client.send_message(
            "me",
            "PG-CONFIRM:%s\n\nParadoksGram media bazasini ulash kodi. Uni HECH KIMGA "
            "yubormang. Ulanishni o'zingiz boshlamagan bo'lsangiz, Sozlamalar \u2192 "
            "Qurilmalar'dan \"ParadoksGram Media Backup\" seansini uzing." % code,
        )
    except Exception:
        log.exception("verification failed for %s", flow.user_key)
        await _fail(flow, "Serverda ulanishni ishga tushirib bo'lmadi. Qaytadan urinib ko'ring.")
        return
    flow.confirm_code = code
    flow.status = "confirm_required"


async def _activate(flow: _Flow, manager) -> None:
    """Kod to'g'ri: forwarder'ni ishga tushiradi. "connected" faqat hammasi
    ishlagandan keyin e'lon qilinadi."""
    try:
        session_string = flow.client.session.save()
        api_token = secrets.token_urlsafe(32)
        # Muvaffaqiyatsiz bo'lsa activate() seansni o'zi bekor qiladi.
        await manager.activate(
            flow.user_key,
            session_string,
            flow.target_chat_id,
            session_store.hash_token(api_token),
            client=flow.client,
        )
    except TargetUnavailable:
        flow.authorized = False  # activate() bekor qilib bo'lgan
        flow.message = (
            "Server backup chatni topa olmadi yoki unga yoza olmadi. "
            "Boshqa chat tanlab, qaytadan urinib ko'ring."
        )
        flow.status = "error"
        return
    except Exception:
        log.exception("activation failed for %s", flow.user_key)
        await _fail(flow, "Serverda ulanishni ishga tushirib bo'lmadi. Qaytadan urinib ko'ring.")
        return
    flow.authorized = False  # endi forwarder egalik qiladi
    flow.api_token = api_token
    flow.status = "connected"


async def confirm(user_key: str, flow_secret: str, code: str, manager) -> dict:
    flow = _find(user_key, flow_secret)
    if flow is None:
        return {"status": "error", "message": _EXPIRED}
    if flow.status != "confirm_required":
        return {"status": "error", "message": "Hozir kod kutilmayapti."}
    flow.confirm_attempts += 1
    if not hmac.compare_digest(code.strip().upper().encode(), flow.confirm_code.encode()):
        if flow.confirm_attempts >= config.MAX_PASSWORD_ATTEMPTS:
            await _fail(flow, "Urinishlar tugadi. Ulanishni qaytadan boshlang.")
            return {"status": "error", "message": flow.message}
        return {"status": "error", "message": "Kod noto'g'ri.", "retry": True}
    flow.status = "activating"
    flow.task = asyncio.create_task(_activate(flow, manager))
    return {"status": "ok"}


async def _expire(key: str, manager) -> None:
    await asyncio.sleep(config.QR_FLOW_TTL_SECONDS)
    flow = _flows.get(key)
    if flow is None:
        return
    # Ishga tushirish o'rtasida uzib qo'ymaymiz.
    while flow.status == "activating" or flow.checking_password:
        await asyncio.sleep(1)
    if flow.status == "connected" and not flow.collected:
        await asyncio.sleep(config.QR_COLLECT_GRACE_SECONDS)
    _flows.pop(key, None)

    if flow.status == "connected":
        if not flow.collected:
            # Ilova ulanganini bilmay qoldi - egasi bilmagan seans ishlab
            # turmasligi kerak.
            await manager.disconnect_if_token(
                flow.user_key, session_store.hash_token(flow.api_token))
        return
    if flow.task is not None and not flow.task.done():
        flow.task.cancel()
    await _dispose(flow)


async def poll(user_key: str, flow_secret: str) -> dict:
    flow = _find(user_key, flow_secret)
    if flow is None:
        return {"status": "error", "message": _EXPIRED}
    if flow.status == "connected":
        # Javob yo'qolsa ilova qayta so'rashi mumkin - oqim muddati
        # tugaguncha shu token qaytariladi.
        flow.collected = True
        return {"status": "connected", "api_token": flow.api_token}
    if flow.status == "error":
        return {"status": "error", "message": flow.message or "Nomaʼlum xatolik"}
    if flow.status == "password_required":
        return {"status": "password_required"}
    if flow.status == "confirm_required":
        return {"status": "confirm_required"}
    return {"status": "waiting"}


async def submit_password(user_key: str, flow_secret: str, password: str, manager) -> dict:
    """2FA yoqilgan akkauntlar uchun. Natija poll() orqali kuzatiladi."""
    flow = _find(user_key, flow_secret)
    if flow is None:
        return {"status": "error", "message": _EXPIRED}
    if flow.status != "password_required" or flow.checking_password:
        return {"status": "error", "message": "Hozir parol kutilmayapti."}
    if flow.password_attempts >= config.MAX_PASSWORD_ATTEMPTS:
        return {"status": "error", "message": "Urinishlar tugadi. Ulanishni qaytadan boshlang."}
    flow.password_attempts += 1
    flow.checking_password = True
    try:
        await flow.client.sign_in(password=password)
    except errors.PasswordHashInvalidError:
        return {
            "status": "error",
            "message": "Parol noto'g'ri.",
            "retry": flow.password_attempts < config.MAX_PASSWORD_ATTEMPTS,
        }
    except errors.FloodWaitError as e:
        return {"status": "error", "message": "Juda ko'p urinish. %d soniya kuting." % e.seconds}
    except Exception:
        log.exception("qr password sign-in failed for %s", user_key)
        return {"status": "error", "message": "Parolni tekshirib bo'lmadi. Qaytadan urinib ko'ring."}
    else:
        flow.status = "activating"
        flow.task = asyncio.create_task(_verify(flow))
        return {"status": "ok"}
    finally:
        flow.checking_password = False
