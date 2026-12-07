"""Bitta foydalanuvchining Telegram sessiyasi: yangi media xabarlarni
avtomatik forward qiladi va shu bilan birga akkauntning "online"/"last seen"
holatini yashirib turadi.
"""

import asyncio
import logging
from collections import OrderedDict
from typing import Optional, Tuple

from telethon import TelegramClient, events
from telethon.sessions import StringSession
from telethon.tl.functions.account import UpdateStatusRequest

import config
import copy_store
import edit_store

log = logging.getLogger("forwarder")

# PARADOKS: foydalanuvchi aytganidek - tahrirlangan xabarlar qurilma o'chiq
# bo'lsa ham sezilishi kerak. Qurilmadagi (Android/Windows) forward faqat
# ilova ochiq paytda ishlaydi; bu yerda esa akkauntning serverdagi sessiyasi
# 24/7 ulangan bo'lgani uchun, tahrirlashni qurilmadan mutlaqo mustaqil
# ravishda ushlab, backup chatga yuboradi.
MAX_TEXT_CACHE = 2000


def _entities_sig(entities) -> tuple:
    # BUG FIX (#4): ilgari tahrirlanganmi degan qaror FAQAT matn (before ==
    # after) bo'yicha chiqarilardi. Agar foydalanuvchi faqat formatlashni
    # o'zgartirsa (masalan bold/link qo'shsa-yechsa, matnning o'zi bir xil
    # qolsa), bu "o'zgarish yo'q" deb hisoblanib, tahrirlash HECH QAYERGA
    # yozilmas edi - hatto edit_store'ga ham. Windows (SameEntities) va
    # Android (entitiesKey) klientlari buni to'g'ri aniqlaydi, backend esa
    # ko'r edi. Shu funksiya har bir entity'ning turi+joyi+uzunligi (va
    # TextUrl uchun url'i)dan taqqoslanadigan imzo yasaydi.
    if not entities:
        return ()
    parts = []
    for e in entities:
        parts.append((
            type(e).__name__,
            getattr(e, "offset", None),
            getattr(e, "length", None),
            getattr(e, "url", None),
            getattr(e, "language", None),
        ))
    return tuple(parts)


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
    def __init__(self, user_key: str, session_string: str, target_chat_id: Optional[int]):
        self.user_key = user_key
        self.target_chat_id = target_chat_id
        self.client = TelegramClient(StringSession(session_string), config.API_ID, config.API_HASH)
        self._status_task: Optional[asyncio.Task] = None
        # (chat_id, msg_id) -> oxirgi ko'rilgan matn. Faqat shu sessiya ulangan
        # paytda ko'rilgan xabarlar uchun bo'ladi - shuning uchun "oldin"
        # matnni bilmasak (masalan server hozirgina ulangan bo'lsa), hech
        # qanday taxmin qilmasdan shunchaki tahrirlash haqida xabar bermaymiz.
        # qiymat: (matn, entities_imzosi) - tahrirlashni "nimadir ko'rinarli
        # o'zgardimi" deb aniqlash uchun ikkalasi ham kerak (#4-bug fix).
        self._text_cache: "OrderedDict[Tuple[int, int], Tuple[str, tuple]]" = OrderedDict()

    async def start(self) -> None:
        # client.start() interaktiv login oqimi uchun mo'ljallangan (kerak bo'lsa
        # telefon raqami/kod so'raydi) - serverda bu yoki osilib qoladi, yoki xato
        # beradi. Bizda sessiya allaqachon tayyor (dc_id+auth_key), shuning uchun
        # faqat ulanamiz va avtorizatsiyani tekshiramiz, hech qachon login so'ramaymiz.
        await self.client.connect()
        if not await self.client.is_user_authorized():
            await self.client.disconnect()
            raise RuntimeError("Sessiya haqiqiy emas yoki eskirgan (is_user_authorized=False)")
        self.client.add_event_handler(self._on_message, events.NewMessage(incoming=True))
        self.client.add_event_handler(self._on_edit, events.MessageEdited(incoming=True))
        self._status_task = asyncio.create_task(self._stay_invisible())
        log.info("forwarder started for %s", self.user_key)

    async def stop(self) -> None:
        if self._status_task:
            self._status_task.cancel()
        if self.client.is_connected():
            await self.client.disconnect()
        log.info("forwarder stopped for %s", self.user_key)

    def set_target(self, target_chat_id: int) -> None:
        self.target_chat_id = target_chat_id

    async def _stay_invisible(self) -> None:
        # MTProto ulanishi o'zi "online" belgisini qo'ymaydi, lekin ba'zi
        # chaqiriqlar statusni qayta tiklab qo'yishi mumkin - shuning uchun
        # offline holatni davriy ravishda majburlab turamiz.
        while True:
            try:
                await self.client(UpdateStatusRequest(offline=True))
            except Exception:
                log.exception("offline status refresh failed for %s", self.user_key)
            await asyncio.sleep(config.STATUS_REFRESH_SECONDS)

    async def _on_message(self, event) -> None:
        # PARADOKS: ilgari faqat mediali xabarlar forward qilinardi
        # ("if not event.message.media: return"). Endi - foydalanuvchi
        # so'ragani kabi - MATNLI xabarlar ham saqlanadi, chunki qurilma
        # o'chiq bo'lsa, ularni ham hech kim boshqa joyda ko'rmaydi va
        # asl chatdan o'chirilsa, butunlay yo'qoladi. Bo'sh xizmat
        # xabarlarini (masalan "X guruhga qo'shildi") forward qilishning
        # ma'nosi yo'q, shuning uchun shunday holatlarni tashlab o'tamiz.
        self._remember_text(
            event.chat_id,
            event.message.id,
            event.message.message,
            event.message.entities,
        )
        # BUG FIX: _on_edit'da bu tekshiruv bor edi, lekin shu yerda yo'q
        # edi - agar backup/nishon chat guruh bo'lsa va u yerga to'g'ridan
        # -to'g'ri xabar kelsa, backend uni o'sha chatning o'ziga forward
        # qilib, dublikat/sikl hosil qilardi.
        if not self.target_chat_id or event.chat_id == self.target_chat_id:
            return
        if event.message.action is not None:
            return
        try:
            result = await self.client.forward_messages(self.target_chat_id, event.message)
        except Exception:
            log.exception("forward failed for %s", self.user_key)
            return

        # Natija bitta Message yoki ro'yxat bo'lishi mumkin - moslashtirish
        # xaritasiga yozish uchun bitta xabarga keltiramiz.
        copy_message = result[0] if isinstance(result, list) else result
        if copy_message is None:
            return
        try:
            # BUG FIX (#9): record_copy() sinxron disk I/O - to'g'ridan-to'g'ri
            # chaqirilsa umumiy event loop'ni bloklaydi. Executor orqali
            # ishlaydigan async wrapper ishlatiladi.
            await copy_store.record_copy_async(
                self.user_key,
                source_chat_id=event.chat_id,
                source_msg_id=event.message.id,
                target_chat_id=self.target_chat_id,
                copy_msg_id=copy_message.id,
            )
        except Exception:
            log.exception(
                "copy_store.record_copy failed for %s (%s/%s)",
                self.user_key,
                event.chat_id,
                event.message.id,
            )

    def _remember_text(
        self,
        chat_id: int,
        msg_id: int,
        text: Optional[str],
        entities=None,
    ) -> None:
        key = (chat_id, msg_id)
        self._text_cache[key] = (text or "", _entities_sig(entities))
        self._text_cache.move_to_end(key)
        while len(self._text_cache) > MAX_TEXT_CACHE:
            self._text_cache.popitem(last=False)

    async def _on_edit(self, event) -> None:
        # Qurilma (Android/Windows) faqat o'zi ochiq paytdagi tahrirlashni
        # ko'radi. Bu yerda esa serverdagi sessiya doim ulangan bo'lgani
        # uchun - foydalanuvchining qurilmasi o'chiq bo'lsa ham - tahrirlash
        # aynan shu orqali ushlanib, backup chatga yuboriladi.
        key = (event.chat_id, event.message.id)
        cached = self._text_cache.get(key)
        before = cached[0] if cached is not None else None
        before_entities = cached[1] if cached is not None else None
        after = event.message.message or ""
        after_entities = _entities_sig(event.message.entities)
        self._remember_text(
            event.chat_id,
            event.message.id,
            after,
            event.message.entities,
        )
        # BUG FIX (#4): ilgari faqat "before == after" (matn) tekshirilardi -
        # faqat formatlash o'zgargan tahrirlashlar shu yerda butunlay
        # yo'qolib ketardi. Endi entities_sig ham solishtiriladi.
        if cached is None or (before == after and before_entities == after_entities):
            # Eski holatni bilmaymiz (server hali ulanmagan payt yozilgan
            # xabar bo'lishi mumkin) yoki ko'rinadigan o'zgarish yo'q.
            return
        if event.message.action is not None:
            return
        try:
            # BUG FIX (#9): record_edit() ham xuddi shunday - executor
            # orqali ishlaydigan async wrapper'ga o'tkazildi.
            # BUG FIX (#10): formatlash ham (entities) saqlanadi, aks holda
            # boshqa qurilmadan so'ralganda faqat yalang'och matn qaytadi.
            await edit_store.record_edit_async(
                self.user_key,
                chat_id=event.chat_id,
                msg_id=event.message.id,
                before=before,
                after=after,
                entities=_serialize_entities(event.message.entities),
            )
        except Exception:
            log.exception(
                "edit_store.record_edit failed for %s (%s/%s)",
                self.user_key,
                event.chat_id,
                event.message.id,
            )
        if not self.target_chat_id or event.chat_id == self.target_chat_id:
            return
        try:
            chat = await event.get_chat()
            chat_title = (
                getattr(chat, "title", None)
                or getattr(chat, "first_name", None)
                or str(event.chat_id)
            )
            text = (
                "✏️ Tahrirlangan xabar ({title})\n\n"
                "Eski matn:\n{before}\n\n"
                "Yangi matn:\n{after}"
            ).format(
                title=chat_title,
                before=before or "(matnsiz)",
                after=after or "(matnsiz)",
            )
            await self.client.send_message(self.target_chat_id, text, silent=True)
        except Exception:
            log.exception(
                "edit notice failed for %s (%s/%s)",
                self.user_key,
                event.chat_id,
                event.message.id,
            )
