"""Bitta foydalanuvchining Telegram sessiyasi: yangi xabarlarni backup
chatga avtomatik forward qiladi, tahrirlarni qayd etadi va akkauntning
"online"/"last seen" holatini yashirib turadi.

Himoyalangan kontent (forward taqiqlangan chatlar) va o'z-o'zini yo'q
qiladigan media hech qachon nusxalanmaydi - na forward, na matn sifatida.
"""

import asyncio
import logging
from collections import OrderedDict
from typing import Optional, Tuple

from telethon import TelegramClient, errors, events, utils
from telethon.sessions import StringSession
from telethon.tl.functions.account import UpdateStatusRequest

import config
import copy_store
import edit_store

log = logging.getLogger("forwarder")

MAX_TEXT_CACHE = 2000
# Telegram xabari 4096 belgidan oshmaydi - eski va yangi matn ikkalasi sig'sin.
MAX_NOTICE_PART = 1800
_CHANNEL_ID_BOUND = -1000000000000


def _error_classes(*names) -> tuple:
    return tuple(getattr(errors, name) for name in names if hasattr(errors, name))


# Sessiya endi yaroqsiz (Qurilmalar'dan uzilgan, akkaunt o'chirilgan va h.k.)
FATAL_ERRORS = _error_classes("UnauthorizedError", "AuthKeyError")
# Qayta urinish foydasiz
PERMANENT_ERRORS = _error_classes("ChatForwardsRestrictedError", "MessageIdInvalidError")


class SessionRevoked(Exception):
    """Sessiya haqiqiy emas yoki boshqa akkauntga tegishli."""


class TargetUnavailable(Exception):
    """Backup chatni topib bo'lmadi yoki unga yozib bo'lmaydi."""


def make_client(session_string: str = "") -> TelegramClient:
    client = TelegramClient(
        StringSession(session_string),
        config.API_ID,
        config.API_HASH,
        # Sozlamalar -> Qurilmalar ro'yxatida foydalanuvchi bu seansni
        # adashmasdan tanisin.
        device_model="ParadoksGram Media Backup (server)",
        system_version="Server",
        app_version="1.0",
    )
    # Xabarnomadagi begona matn markdown sifatida talqin qilinmasin.
    client.parse_mode = None
    return client


def _entities_sig(entities) -> tuple:
    # Faqat formatlash o'zgargan tahrirlar ham sezilishi uchun: har bir
    # entity'ning turi+joyi+uzunligi (va url/til) imzoga kiradi.
    if not entities:
        return ()
    return tuple(
        (
            type(e).__name__,
            getattr(e, "offset", None),
            getattr(e, "length", None),
            getattr(e, "url", None),
            getattr(e, "language", None),
        )
        for e in entities
    )


def _media_id(message) -> Optional[int]:
    # Faqat rasm/fayl: havola preview'i keyinroq paydo bo'lishi "tahrir" emas.
    media = getattr(message, "media", None)
    for attr in ("photo", "document"):
        item = getattr(media, attr, None)
        if item is not None:
            return getattr(item, "id", None)
    return None


def _clip(text: str) -> str:
    if len(text) <= MAX_NOTICE_PART:
        return text
    return text[:MAX_NOTICE_PART] + "…"


# BUG FIX (#10): /sessions/{user_key}/edits ("backend/edit_store.py" orqali)
# ilgari faqat matn ("before"/"after") qaytarardi - formatlash (bold, link,
# va h.k.) butunlay yo'qolardi. Windows klienti buni mahalliy jurnalda
# (paradoks_store.cpp) saqlaganda ham, serverdan boshqa qurilma tahririni
# so'raganda ham bir xil "EntityType" kodlaridan foydalanadi (lib_ui/ui/text/
# text_entity.h, desktop-app/lib_ui@c3f7343). Shu lug'at Telethon'ning
# entity klasslarini aynan o'sha kodlarga moslaydi - faqat haqiqatda
# formatlashga tegishli, keng tarqalgan turlar bilan cheklangan: notanish
# tur uchun noto'g'ri kod yuborish, formatni umuman ko'rsatmaslikdan battar.
_ENTITY_TYPE_CODES = {
    "MessageEntityUrl": 1,
    "MessageEntityTextUrl": 2,       # data = url
    "MessageEntityEmail": 3,
    "MessageEntityHashtag": 4,
    "MessageEntityCashtag": 5,
    "MessageEntityMention": 6,
    "MessageEntityMentionName": 7,   # data = user_id
    "MessageEntityCustomEmoji": 8,   # data = document_id
    "MessageEntityBotCommand": 9,
    "MessageEntityPhone": 12,
    "MessageEntityBankCard": 13,
    "MessageEntityBold": 15,
    "MessageEntityItalic": 17,
    "MessageEntityUnderline": 18,
    "MessageEntityStrike": 19,
    "MessageEntityCode": 20,
    "MessageEntityPre": 21,          # data = language
    "MessageEntityBlockquote": 22,
    "MessageEntitySpoiler": 23,
}


def _serialize_entities(entities) -> list:
    if not entities:
        return []
    result = []
    for e in entities:
        code = _ENTITY_TYPE_CODES.get(type(e).__name__)
        if code is None:
            continue
        data = getattr(e, "url", None) or getattr(e, "language", None)
        if data is None and getattr(e, "user_id", None) is not None:
            data = str(e.user_id)
        if data is None and getattr(e, "document_id", None) is not None:
            data = str(e.document_id)
        item = {
            "type": code,
            "offset": e.offset,
            "length": e.length,
        }
        if data:
            item["data"] = data
        result.append(item)
    return result


class UserForwarder:
    def __init__(self, user_key: str, session_string: str, target_chat_id: int, client=None):
        self.user_key = user_key
        self.target_chat_id = target_chat_id
        self.client = client if client is not None else make_client(session_string)
        # starting | connected | reconnecting | target_unavailable | revoked
        self.state = "starting"
        self.last_error: Optional[str] = None
        self.dropped = 0
        self._me_id: Optional[int] = None
        self._target_peer = None
        self._prepared = False
        self._handlers_added = False
        self._ready = asyncio.Event()
        self._queue: asyncio.Queue = asyncio.Queue(maxsize=config.MAX_QUEUE)
        self._tasks: list = []
        # (chat_id, msg_id) -> (matn, entities_imzosi, media_id). Faqat shu
        # sessiya ulangan paytda ko'rilgan xabarlar uchun bo'ladi - "oldingi"
        # holatni bilmasak, taxmin qilmaymiz.
        self._seen: "OrderedDict[Tuple[int, int], tuple]" = OrderedDict()

    # ---- hayot sikli ----

    async def start(self) -> None:
        """Ulanadi va hamma narsani tekshiradi; muammo bo'lsa istisno."""
        # client.start() interaktiv login uchun - bizda sessiya tayyor,
        # shuning uchun faqat ulanamiz va tekshiramiz.
        if not self.client.is_connected():
            await self.client.connect()
        await self._prepare()
        self.state = "connected"
        self._ready.set()
        self._spawn_tasks()
        log.info("forwarder started for %s", self.user_key)

    def start_in_background(self) -> None:
        """Server qayta ishga tushganda: tarmoq xatosi bo'lsa ham keyinroq
        qayta urinadi."""
        self._spawn_tasks()

    def _spawn_tasks(self) -> None:
        self._tasks = [
            asyncio.create_task(self._heartbeat()),
            asyncio.create_task(self._worker()),
        ]

    async def _prepare(self) -> None:
        if not await self.client.is_user_authorized():
            raise SessionRevoked("sessiya yaroqsiz")
        me = await self.client.get_me()
        if me is None or str(me.id) != self.user_key:
            raise SessionRevoked("sessiya boshqa akkauntga tegishli")
        self._me_id = me.id
        # Handler'lar chat topilishidan oldin ulanadi: backup chat vaqtincha
        # topilmasa ham xabarlar navbatda kutadi, yo'qolmaydi.
        if not self._handlers_added:
            self.client.add_event_handler(self._on_message, events.NewMessage(incoming=True))
            self.client.add_event_handler(self._on_edit, events.MessageEdited(incoming=True))
            self._handlers_added = True
        self._target_peer = await self._resolve(self.target_chat_id)
        self._prepared = True

    async def _resolve(self, chat_id: int):
        if chat_id == self._me_id:
            return "me"
        try:
            return await self.client.get_input_entity(chat_id)
        except ValueError:
            # StringSession qayta ishga tushgach chatlarni "unutadi" -
            # dialoglar ro'yxati keshni to'ldiradi.
            await self.client.get_dialogs()
        try:
            return await self.client.get_input_entity(chat_id)
        except ValueError:
            raise TargetUnavailable("backup chat topilmadi")

    async def stop(self, revoke: bool = False) -> bool:
        """Forwarder'ni to'xtatadi. revoke=True bo'lsa seansni Telegram'da
        ham bekor qiladi. Seans bekor bo'lganiga ishonch bo'lsa True."""
        current = asyncio.current_task()
        tasks = [t for t in self._tasks if t is not current]
        for task in tasks:
            task.cancel()
        if tasks:
            await asyncio.gather(*tasks, return_exceptions=True)
        self._tasks = []
        self._ready.clear()

        revoked = self.state == "revoked"
        if revoke and not revoked:
            try:
                if not self.client.is_connected():
                    await self.client.connect()
                revoked = bool(await self.client.log_out())
            except Exception:
                log.exception("log_out failed for %s", self.user_key)
        try:
            if self.client.is_connected():
                await self.client.disconnect()
        except Exception:
            log.exception("disconnect failed for %s", self.user_key)
        log.info("forwarder stopped for %s", self.user_key)
        return revoked

    async def _mark_revoked(self) -> None:
        self.state = "revoked"
        self.last_error = "Seans bekor qilingan - qaytadan ulang"
        self._ready.clear()
        try:
            await self.client.disconnect()
        except Exception:
            log.exception("disconnect failed for %s", self.user_key)

    async def _heartbeat(self) -> None:
        while self.state != "revoked":
            delay = config.STATUS_REFRESH_SECONDS
            try:
                if not self.client.is_connected():
                    self.state = "reconnecting"
                    await self.client.connect()
                if not self._prepared:
                    await self._prepare()
                # Offline holatni davriy majburlash; ayni paytda seans
                # tirikligini ham tekshiradi.
                await self.client(UpdateStatusRequest(offline=True))
                if self.state != "connected":
                    self.state = "connected"
                    self.last_error = None
                self._ready.set()
            except (SessionRevoked, *FATAL_ERRORS):
                log.warning("session revoked for %s", self.user_key)
                await self._mark_revoked()
                return
            except TargetUnavailable:
                self.state = "target_unavailable"
                self.last_error = "Backup chat topilmadi"
                # Qidiruv butun dialoglar ro'yxatini yuklaydi - kam takrorlaymiz.
                delay *= 10
            except errors.FloodWaitError as e:
                delay = max(delay, e.seconds + 1)
            except Exception:
                log.exception("heartbeat failed for %s", self.user_key)
                self.state = "reconnecting"
            await asyncio.sleep(delay)

    # ---- backup chat ----

    async def change_target(self, target_chat_id: int) -> None:
        peer = await self._resolve(target_chat_id)
        await self._announce(peer, target_chat_id)
        self.target_chat_id = target_chat_id
        self._target_peer = peer
        self._prepared = True
        self.state = "connected"
        self.last_error = None
        self._ready.set()

    async def announce(self) -> None:
        await self._announce(self._target_peer, self.target_chat_id)

    async def _announce(self, peer, chat_id: int) -> None:
        """Backup chatga yozib bo'lishini isbotlaydi va akkaunt egasini
        Saqlangan xabarlar orqali ogohlantiradi (begona odam o'z chatini
        ulab qo'ygan bo'lsa, egasi darhol biladi)."""
        try:
            await self.client.send_message(
                peer,
                "✅ ParadoksGram media bazasi ulandi. Yangi kiruvchi xabarlar "
                "nusxasi shu chatga yuboriladi.",
                silent=True,
            )
        except FATAL_ERRORS:
            raise
        except Exception as e:
            log.warning("cannot write to target for %s: %r", self.user_key, e)
            raise TargetUnavailable("backup chatga yozib bo'lmadi")
        if chat_id == self._me_id:
            return
        try:
            entity = await self.client.get_entity(peer)
            title = getattr(entity, "title", None) or getattr(entity, "first_name", None) or ""
            await self.client.send_message(
                "me",
                "ParadoksGram serveri akkauntingizdan kiruvchi xabarlarni quyidagi "
                "chatga nusxalaydi: {title} (ID {chat_id}).\n\nBuni siz qilmagan "
                "bo'lsangiz, darhol Sozlamalar → Qurilmalar'dan \"ParadoksGram Media "
                "Backup\" seansini uzing.".format(title=title, chat_id=chat_id),
            )
        except Exception:
            log.exception("owner notice failed for %s", self.user_key)

    # ---- navbat ----

    def _enqueue(self, job) -> None:
        try:
            self._queue.put_nowait(job)
        except asyncio.QueueFull:
            self.dropped += 1
            log.warning("queue full for %s, dropped=%d", self.user_key, self.dropped)

    async def _worker(self) -> None:
        while True:
            job = await self._queue.get()
            try:
                await self._run_job(job)
            finally:
                self._queue.task_done()

    async def _run_job(self, job) -> None:
        for attempt in range(1, config.MAX_SEND_ATTEMPTS + 1):
            await self._ready.wait()
            try:
                await job()
                return
            except errors.FloodWaitError as e:
                log.warning("flood wait %ss for %s", e.seconds, self.user_key)
                await asyncio.sleep(e.seconds + 1)
            except FATAL_ERRORS:
                await self._mark_revoked()
                break
            except PERMANENT_ERRORS:
                return
            except Exception as e:
                log.exception("send failed for %s (attempt %d)", self.user_key, attempt)
                self.last_error = "Backup chatga yuborib bo'lmadi: " + type(e).__name__
                await asyncio.sleep(2 ** attempt)
        self.dropped += 1

    # ---- hodisalar ----

    async def _is_protected(self, event) -> bool:
        message = event.message
        if getattr(message, "noforwards", False):
            return True
        if getattr(getattr(message, "media", None), "ttl_seconds", None):
            return True
        try:
            chat = await event.get_chat()
        except Exception:
            log.exception("get_chat failed for %s", self.user_key)
            return True  # aniqlay olmasak, nusxalamaymiz
        return bool(getattr(chat, "noforwards", False))

    def _is_own_copy(self, message) -> bool:
        # Backup kanalga bog'langan muhokama guruhi post'ni o'zimizga qaytaradi;
        # uni yana forward qilsak cheksiz sikl bo'ladi.
        if self.target_chat_id >= _CHANNEL_ID_BOUND:
            return False
        fwd = getattr(message, "fwd_from", None)
        for attr in ("from_id", "saved_from_peer"):
            peer = getattr(fwd, attr, None)
            if peer is None:
                continue
            try:
                if utils.get_peer_id(peer) == self.target_chat_id:
                    return True
            except Exception:
                log.exception("peer id failed for %s", self.user_key)
        return False

    def _remember(self, key: Tuple[int, int], snapshot: tuple) -> None:
        self._seen[key] = snapshot
        self._seen.move_to_end(key)
        while len(self._seen) > MAX_TEXT_CACHE:
            self._seen.popitem(last=False)

    @staticmethod
    def _snapshot(message) -> tuple:
        return (message.message or "", _entities_sig(message.entities), _media_id(message))

    async def _on_message(self, event) -> None:
        message = event.message
        # Xizmat xabarlari ("X guruhga qo'shildi") saqlanmaydi.
        if message.action is not None or await self._is_protected(event):
            return
        chat_id = event.chat_id
        self._remember((chat_id, message.id), self._snapshot(message))
        # Backup chatning o'zidan kelgan xabarni qayta forward qilmaymiz.
        if chat_id == self.target_chat_id or self._is_own_copy(message):
            return
        self._enqueue(lambda: self._forward(chat_id, message))

    async def _forward(self, chat_id: int, message) -> None:
        target_chat_id, peer = self.target_chat_id, self._target_peer
        result = await self.client.forward_messages(peer, message)
        copy_message = result[0] if isinstance(result, list) else result
        if copy_message is None:
            return
        try:
            # BUG FIX (#9): record_copy() sinxron disk I/O - to'g'ridan-to'g'ri
            # chaqirilsa umumiy event loop'ni bloklaydi. Executor orqali
            # ishlaydigan async wrapper ishlatiladi.
            await copy_store.record_copy_async(
                self.user_key,
                source_chat_id=chat_id,
                source_msg_id=message.id,
                target_chat_id=target_chat_id,
                copy_msg_id=copy_message.id,
            )
        except Exception:
            # Nusxa yuborilgan - xarita yozilmagani uchun qayta yubormaymiz.
            log.exception("record_copy failed for %s (%s/%s)", self.user_key, chat_id, message.id)

    async def _on_edit(self, event) -> None:
        message = event.message
        if message.action is not None or await self._is_protected(event):
            return
        chat_id = event.chat_id
        key = (chat_id, message.id)
        before = self._seen.get(key)
        after = self._snapshot(message)
        self._remember(key, after)
        # Eski holatni bilmasak yoki ko'rinadigan o'zgarish bo'lmasa (masalan
        # faqat reaksiya) - hech narsa qilmaymiz.
        if before is None or before == after:
            return
        old_text, new_text = before[0], after[0]
        media_changed = before[2] != after[2]
        try:
            # BUG FIX (#9): record_edit() ham xuddi shunday - executor
            # orqali ishlaydigan async wrapper'ga o'tkazildi.
            # BUG FIX (#10): formatlash ham (entities) saqlanadi, aks holda
            # boshqa qurilmadan so'ralganda faqat yalang'och matn qaytadi.
            await edit_store.record_edit_async(
                self.user_key,
                chat_id=chat_id,
                msg_id=message.id,
                before=old_text,
                after=new_text,
                entities=_serialize_entities(message.entities),
            )
        except Exception:
            log.exception("record_edit failed for %s (%s/%s)", self.user_key, chat_id, message.id)
        if chat_id == self.target_chat_id or self._is_own_copy(message):
            return

        try:
            chat = await event.get_chat()
        except Exception:
            chat = None
        title = getattr(chat, "title", None) or getattr(chat, "first_name", None) or str(chat_id)
        if old_text != new_text:
            header = "✏️ Tahrirlangan xabar"
        elif media_changed:
            header = "🖼 Media almashtirildi"
        else:
            header = "✏️ Formatlash o'zgartirildi"
        notice = "{header} ({title})\n\nEski matn:\n{before}\n\nYangi matn:\n{after}".format(
            header=header,
            title=title,
            before=_clip(old_text) or "(matnsiz)",
            after=_clip(new_text) or "(matnsiz)",
        )
        self._enqueue(lambda: self.client.send_message(self._target_peer, notice, silent=True))
        if media_changed and after[2] is not None:
            # Yangi media'ning o'zi ham saqlansin (asl nusxa xaritada qoladi).
            self._enqueue(lambda: self.client.forward_messages(self._target_peer, message))
